// Presence in the browser (Phase 6): who else is here, and where their caret and selection are.
//
// No DOM and no STOMP here, like sync.js: the transport, the snapshot fetch and the rendering are
// passed in, so the rules can be tested in Node. app.js wires them to the page.
//
// Positions are anchored to CRDT elements, not offsets (D-060):
//   caret            {id: element on its left (null = start of document), bias: "after"}
//   selection start  {id: first selected element, bias: "before"}
//   selection end    {id: last selected element,  bias: "after"}
// so other people's edits never move them to the wrong text, and a selection never grows from
// text inserted at its edges. A deleted element keeps its place (tombstone), so an anchor on it
// still resolves to where it was.

/** Send at most this often (ms), and only when something changed (D-061). */
export const SEND_INTERVAL_MS = 100;

/**
 * Anchors for this tab's selection, given in code points of `doc`'s visible text.
 * `direction` is the textarea's selectionDirection: the caret sits at the start only when "backward".
 */
export function anchorsFor(doc, start, end, direction) {
  const caretAt = start !== end && direction === 'backward' ? start : end;
  const caret = { id: caretAt === 0 ? null : doc.visibleIdAt(caretAt - 1), bias: 'after' };
  const selection = start === end ? null : {
    start: { id: doc.visibleIdAt(start), bias: 'before' },
    end: { id: doc.visibleIdAt(end - 1), bias: 'after' },
  };
  return { caret, selection };
}

/** Where an anchor is now in `doc` (a code-point position), or null if its element hasn't arrived. */
export function resolveAnchor(doc, anchor) {
  if (anchor.bias === 'after') {
    return doc.positionAfter(anchor.id);
  }
  return doc.positionBefore(anchor.id);
}

/**
 * A participant's caret and selection as positions in `doc`, or null if any anchor names an element
 * this tab doesn't have yet: presence travels without waiting for the database, so it can overtake
 * the op that created the element. Such a participant is not drawn until the element arrives
 * (never drawn at a guessed place).
 */
export function resolvePresence(doc, state) {
  const caret = resolveAnchor(doc, state.caret);
  if (caret === null) {
    return null;
  }
  if (!state.selection) {
    return { caret, selection: null };
  }
  const start = resolveAnchor(doc, state.selection.start);
  const end = resolveAnchor(doc, state.selection.end);
  if (start === null || end === null) {
    return null;
  }
  // Every selected character deleted: both ends meet where the text was. Nothing left to highlight.
  return { caret, selection: end > start ? { start, end } : null };
}

/**
 * What this tab knows about everyone else. Per participant the higher version wins, whatever the
 * order messages arrive in (live events, the snapshot, a reconnect).
 *
 * A clean "left" carries the participant's last version and is remembered, so a delayed older
 * update can't bring them back. A "left" without a version (their lease lapsed) just removes them:
 * they may return with the same version, which must be accepted.
 */
export class PresenceView {
  #me;
  #participants = new Map();   // replicaId -> {state} or {leftVersion}

  constructor(myReplicaId) {
    this.#me = myReplicaId;
  }

  /** Applies one event from /topic/docs/{id}/presence; true if what is shown changed. */
  apply(event) {
    if (event.replicaId === this.#me) {
      return false;                                  // our own update coming back
    }
    const known = this.#participants.get(event.replicaId);
    if (event.type === 'update') {
      if (known?.state && event.version <= known.state.version) {
        return false;                                // stale or repeated
      }
      if (known && 'leftVersion' in known && event.version <= known.leftVersion) {
        return false;                                // from before they left
      }
      this.#participants.set(event.replicaId, { state: event });
      return true;
    }
    if (event.type === 'left') {
      if (event.version === undefined || event.version === null) {
        return this.#participants.delete(event.replicaId) && Boolean(known?.state);
      }
      if (known?.state && known.state.version > event.version) {
        return false;                                // they are back with something newer
      }
      this.#participants.set(event.replicaId, { leftVersion: event.version });
      return Boolean(known?.state);
    }
    return false;
  }

  /** Replaces everything with a snapshot (on connect); events that arrive afterwards are applied on top. */
  reset(participants) {
    this.#participants.clear();
    for (const state of participants) {
      this.apply({ ...state, type: 'update' });
    }
  }

  clear() {
    this.#participants.clear();
  }

  /** Everyone currently present, by name. */
  participants() {
    return [...this.#participants.values()]
      .filter((p) => p.state)
      .map((p) => p.state)
      .sort((a, b) => a.name.localeCompare(b.name) || (a.replicaId < b.replicaId ? -1 : 1));
  }
}

/**
 * Presence over one connection: receives events and sends this tab's state.
 *
 * Receiving on (re)connect: subscribe first (events are buffered), then fetch the snapshot, replace
 * what we knew with it, then apply the buffered events; versions sort out any overlap. No barrier
 * as for ops: a missed update is replaced by that participant's next update or renewal.
 *
 * Sending: only when the state (name, caret, selection) differs from what was last sent, at most
 * every SEND_INTERVAL_MS, always the latest state. Each send has a new, higher version; after a
 * reconnect the current state is sent again with a new version, so it beats anything older.
 */
export class PresenceSync {
  #view;
  #send;
  #fetchSnapshot;
  #onChange;
  #setTimer;
  #now;
  #intervalMs;
  #connected = false;
  #live = false;
  #buffer = [];
  #available = true;
  #version = 0;
  #latest = null;            // this tab's latest state {name, caret, selection}
  #lastSentKey = null;
  #lastSentAt = -Infinity;
  #timerPending = false;

  /**
   * @param replicaId     this tab's replica ID (its own events are ignored)
   * @param send          (update) => void: SEND /app/docs/{id}/presence
   * @param fetchSnapshot async () => {participants: [...]}; throws if presence is unavailable
   * @param onChange      () => void: re-render (participants or availability changed)
   */
  constructor({ replicaId, send, fetchSnapshot, onChange = () => {}, intervalMs = SEND_INTERVAL_MS,
    setTimer = (fn, ms) => setTimeout(fn, ms), now = () => Date.now() }) {
    this.#view = new PresenceView(replicaId);
    this.#send = send;
    this.#fetchSnapshot = fetchSnapshot;
    this.#onChange = onChange;
    this.#intervalMs = intervalMs;
    this.#setTimer = setTimer;
    this.#now = now;
  }

  /** False after a failed snapshot (Redis unavailable): the list may be incomplete. */
  get available() {
    return this.#available;
  }

  get version() {
    return this.#version;
  }

  participants() {
    return this.#view.participants();
  }

  /** A message from /topic/docs/{id}/presence. */
  onEvent(event) {
    if (!this.#live) {
      this.#buffer.push(event);
      return;
    }
    if (this.#view.apply(event)) {
      this.#onChange();
    }
  }

  /** Call once the presence topic is subscribed (and the document is caught up, so anchors exist). */
  async connected() {
    this.#connected = true;
    this.#live = false;
    try {
      const snapshot = await this.#fetchSnapshot();
      this.#view.reset(snapshot.participants);
      this.#available = true;
    } catch {
      this.#view.clear();
      this.#available = false;   // live events still arrive; only people who were already here are missing
    }
    if (!this.#connected) {
      return;                     // dropped while fetching
    }
    const buffered = this.#buffer;
    this.#buffer = [];
    buffered.forEach((event) => this.#view.apply(event));
    this.#live = true;
    this.#onChange();
    this.#flush(true);            // announce ourselves again, with a new version
  }

  /** The connection dropped: what we knew about others can no longer be kept up to date. */
  disconnected() {
    this.#connected = false;
    this.#live = false;
    this.#buffer = [];
    this.#view.clear();
    this.#onChange();
  }

  /** This tab's caret, selection or name changed (or may have): send it if it differs. */
  local(state) {
    this.#latest = state;
    if (!this.#connected || this.#timerPending || JSON.stringify(state) === this.#lastSentKey) {
      return;                     // offline (sent on connect), already scheduled, or unchanged
    }
    const wait = this.#lastSentAt + this.#intervalMs - this.#now();
    if (wait <= 0) {
      this.#flush(false);
      return;
    }
    this.#timerPending = true;
    this.#setTimer(() => {
      this.#timerPending = false;
      this.#flush(false);
    }, wait);
  }

  #flush(force) {
    if (!this.#connected || this.#latest === null) {
      return;
    }
    const key = JSON.stringify(this.#latest);
    if (!force && key === this.#lastSentKey) {
      return;
    }
    this.#version++;
    this.#send({ version: this.#version, ...this.#latest });
    this.#lastSentKey = key;
    this.#lastSentAt = this.#now();
  }
}

/**
 * The mirror pane's content (D-059): the text cut into runs, each with who has it selected, and
 * carets between runs. `resolved` is [{replicaId, caret, selection}] from resolvePresence.
 * Returns [{type: 'text', text, selectedBy: [replicaId...]}, {type: 'caret', replicaId}, ...].
 */
export function mirrorSegments(text, resolved) {
  const chars = Array.from(text);
  const caretsAt = new Map();
  for (const p of resolved) {
    if (!caretsAt.has(p.caret)) {
      caretsAt.set(p.caret, []);
    }
    caretsAt.get(p.caret).push(p.replicaId);
  }
  const segments = [];
  let run = null;
  for (let i = 0; i <= chars.length; i++) {
    for (const replicaId of caretsAt.get(i) ?? []) {
      run = null;
      segments.push({ type: 'caret', replicaId });
    }
    if (i === chars.length) {
      break;
    }
    const selectedBy = resolved
      .filter((p) => p.selection && p.selection.start <= i && i < p.selection.end)
      .map((p) => p.replicaId);
    if (run && run.selectedBy.join() === selectedBy.join()) {
      run.text += chars[i];
    } else {
      run = { type: 'text', text: chars[i], selectedBy };
      segments.push(run);
    }
  }
  return segments;
}

/** A stable color per replica ID, so everyone sees the same person in the same color. */
export function colorFor(replicaId) {
  let hash = 0;
  for (const ch of replicaId) {
    hash = (hash * 31 + ch.codePointAt(0)) >>> 0;
  }
  return 'hsl(' + (hash % 360) + ' 70% 45%)';
}
