// Keeping one browser replica in step with the server: the client rules of docs/MESSAGING.md §5.
//
// No DOM and no STOMP here: the transport, the HTTP fetch and the view are passed in, so the
// logic can be tested in Node with fakes (D-050). app.js wires it to the real things.
//
// Two kinds of state:
//   - the replica: every op this tab has seen, committed or still pending;
//   - lastSeq: the highest seq applied with no gap. Ops arrive as {seq, op}, live or fetched.

import { idKey } from './rga.js';

/** Most ops per SEND: Spring's default STOMP message limit is 64 KiB and an op is ~110 bytes (D-054). */
export const MAX_BATCH = 400;

export class DocSync {
  #replica;
  #send;
  #fetchPage;
  #view;
  #onResync;
  #onStatus;
  #retryDelayMs;
  #setTimer;

  #lastSeq = 0;
  #held = new Map();          // seq -> entry, waiting for a gap to be filled
  #pending = new Map();       // idKey -> op: sent (or to send) and not yet acknowledged; insertion order = send order
  #buffer = [];               // broadcasts received while not live
  #live = false;              // true once caught up on the current connection
  #connected = false;
  #paused = false;            // the view asked to hold remote changes (e.g. during IME composition)
  #catchUp = null;            // the catch-up in progress, if any
  #barrierWaiters = [];       // resolvers waiting for the ack of an empty batch
  #resynced = false;
  #idleCheckMs;
  #now;
  #lastHeard = 0;             // when a broadcast or a catch-up last reached us (ms)
  #idleGeneration = 0;        // bumps on every (re)connect, so an old connection's timer chain stops

  /**
   * @param replica   a LocalReplica (rga.js) with this tab's replica ID
   * @param send      (ops) => void: SEND /app/docs/{id}/ops with {ops}
   * @param fetchPage async (afterSeq) => {ops: [{seq, op}], lastSeq}
   * @param view      {beforeChange(), afterChange()}: called around every group of remote changes
   * @param onResync  (reason) => void: the replica can no longer be trusted; the app reloads
   * @param onStatus  ({connected, live, pending, lastSeq}) => void, optional
   * @param idleCheckMs if set: after this long with nothing heard, check the log for missed ops
   *                  (Phase 7, D-065). Broadcasts can be lost (Pub/Sub drops messages; an instance can
   *                  crash between COMMIT and publishing), and a lost op is only noticed when a later
   *                  one exposes the gap. If nobody edits again, only this check finds it.
   */
  constructor({ replica, send, fetchPage, view, onResync, onStatus = () => {}, retryDelayMs = 2000,
    setTimer = (fn, ms) => setTimeout(fn, ms), idleCheckMs = null, now = () => Date.now() }) {
    this.#replica = replica;
    this.#send = send;
    this.#fetchPage = fetchPage;
    this.#view = view;
    this.#onResync = onResync;
    this.#onStatus = onStatus;
    this.#retryDelayMs = retryDelayMs;
    this.#setTimer = setTimer;
    this.#idleCheckMs = idleCheckMs;
    this.#now = now;
  }

  get lastSeq() {
    return this.#lastSeq;
  }

  get pendingCount() {
    return this.#pending.size;
  }

  /**
   * Call when the STOMP connection is (re)established and both subscriptions (the document's topic
   * and /user/queue/acks) have been sent. The steps, in this order:
   *  1. barrier: an empty batch and its ack. The server handles one session's frames in order, so
   *     the ack proves our SUBSCRIBE is in place. Without it, the HTTP fetch below could read the log
   *     before the subscription exists, and an op committed in between would reach us by neither path.
   *  2. catch up over HTTP from lastSeq (0 on first open);
   *  3. go live: apply what was buffered meanwhile;
   *  4. resend everything still pending, unchanged (the server deduplicates by op ID).
   */
  async connected() {
    this.#connected = true;
    this.#live = false;
    this.#status();
    await this.#barrier();
    await this.#catchUpNow();
    this.#goLive();
    this.#sendOps([...this.#pending.values()]);
    this.#heard();
    this.#scheduleIdleCheck(++this.#idleGeneration);
    this.#status();
  }

  /** Call when the connection drops. Broadcasts stop; pending ops wait for the next connection. */
  disconnected() {
    this.#connected = false;
    this.#live = false;
    this.#buffer = [];          // anything missed is fetched on reconnect
    const waiters = this.#barrierWaiters;
    this.#barrierWaiters = [];
    waiters.forEach((w) => w.reject(new Error('disconnected')));
    this.#status();
  }

  /** A message from /topic/docs/{id}: {seq, op}. */
  onBroadcast(entry) {
    this.#heard();
    if (!this.#live || this.#paused) {
      this.#buffer.push(entry);
      return;
    }
    this.#applyGroup([entry]);
  }

  /** A message from /user/queue/acks: {documentId, results: [...]}. */
  onAck(ack) {
    if (ack.results.length === 0) {
      const waiter = this.#barrierWaiters.shift();
      if (waiter) {
        waiter.resolve();
      }
      return;
    }
    let retry = false;
    for (const result of ack.results) {
      if (result.status === 'committed' || result.status === 'duplicate') {
        this.#pending.delete(idKey(result.opId));
      } else if (result.status === 'error') {
        retry = true;           // nothing was committed for it: send it again later
      } else {
        // rejected: an honest client never gets here (it only refers to elements it has), so this
        // replica no longer matches the server. Start over from the log (D-054).
        this.#resync('op ' + JSON.stringify(result.opId) + ' rejected: ' + result.reason
          + (result.detail ? ' (' + result.detail + ')' : ''));
        return;
      }
    }
    if (retry) {
      this.#setTimer(() => {
        if (this.#connected) {
          this.#sendOps([...this.#pending.values()]);
        }
      }, this.#retryDelayMs);
    }
    this.#status();
  }

  /** Ops the user just made (already applied to the replica by LocalReplica): remember and send them. */
  localEdit(ops) {
    for (const op of ops) {
      this.#pending.set(idKey(op.id), op);
    }
    if (this.#connected) {
      this.#sendOps(ops);
    }
    this.#status();
  }

  /** Hold remote changes (they are buffered), e.g. while the user composes text with an IME. */
  pause() {
    this.#paused = true;
  }

  /** Apply what was held during the pause. */
  resume() {
    this.#paused = false;
    if (this.#live) {
      this.#drainBuffer();
    }
  }

  // --- internals -------------------------------------------------------------------------------

  #heard() {
    this.#lastHeard = this.#now();
  }

  /** One timer chain per connection: every idleCheckMs, catch up if nothing was heard meanwhile. */
  #scheduleIdleCheck(generation) {
    if (this.#idleCheckMs === null) {
      return;
    }
    this.#setTimer(() => {
      if (generation !== this.#idleGeneration || !this.#connected || this.#resynced) {
        return;                                     // this connection is gone; a newer chain runs
      }
      if (this.#live && this.#now() - this.#lastHeard >= this.#idleCheckMs) {
        this.#live = false;                         // buffer live ops while we fetch, as for a gap
        this.#catchUpNow().then(() => {
          this.#heard();
          this.#goLive();
        }, (e) => this.#resync('catch-up failed: ' + e.message));
      }
      this.#scheduleIdleCheck(generation);
    }, this.#idleCheckMs);
  }

  #barrier() {
    return new Promise((resolve, reject) => {
      this.#barrierWaiters.push({ resolve, reject });
      this.#send([]);
    });
  }

  #goLive() {
    this.#live = true;
    if (!this.#paused) {
      this.#drainBuffer();
    }
  }

  #drainBuffer() {
    const buffered = this.#buffer;
    this.#buffer = [];
    if (buffered.length > 0) {
      this.#applyGroup(buffered);
    }
  }

  /** Applies entries under one view refresh; starts a catch-up if a gap shows up. */
  #applyGroup(entries) {
    if (this.#resynced) {
      return;
    }
    this.#view.beforeChange();
    let gap = false;
    try {
      for (const entry of entries) {
        if (entry.seq <= this.#lastSeq) {
          continue;                                 // already have it (seen live and fetched)
        }
        if (entry.seq > this.#lastSeq + 1) {
          this.#held.set(entry.seq, entry);         // something is missing: hold until filled
          gap = true;
          continue;
        }
        if (!this.#applyCommitted(entry)) {
          return;                                   // resyncing: stop applying anything
        }
        while (this.#held.has(this.#lastSeq + 1)) {
          const next = this.#held.get(this.#lastSeq + 1);
          this.#held.delete(this.#lastSeq + 1);
          if (!this.#applyCommitted(next)) {
            return;
          }
        }
      }
    } finally {
      this.#view.afterChange();
    }
    if (gap && this.#held.size > 0 && this.#live) {
      this.#live = false;                           // buffer while we fetch the gap
      this.#catchUpNow().then(() => this.#goLive(), (e) => this.#resync('catch-up failed: ' + e.message));
    }
    this.#status();
  }

  /** Applies one committed op in seq order; false (and a resync) if it cannot be applied. */
  #applyCommitted(entry) {
    const result = this.#replica.apply(entry.op);
    // applied: someone else's op. duplicate: our own op coming back. already-deleted: a second delete.
    if (result.status !== 'applied' && result.status !== 'duplicate' && result.status !== 'already-deleted') {
      this.#resync('committed seq ' + entry.seq + ' did not apply here: ' + result.status);
      return false;
    }
    this.#lastSeq = entry.seq;
    return true;
  }

  /** Pages through the log after lastSeq until the server's lastSeq; one catch-up at a time. */
  #catchUpNow() {
    if (this.#catchUp === null) {
      this.#catchUp = (async () => {
        try {
          for (;;) {
            const page = await this.#fetchPage(this.#lastSeq);
            if (page.ops.length > 0) {
              this.#applyFetched(page.ops);
            }
            if (page.ops.length === 0 || this.#lastSeq >= page.lastSeq) {
              return;
            }
          }
        } finally {
          this.#catchUp = null;
        }
      })();
    }
    return this.#catchUp;
  }

  #applyFetched(entries) {
    // Same rules as live entries, but never re-triggers a catch-up from inside one.
    const wasLive = this.#live;
    this.#live = false;
    try {
      this.#applyGroup(entries);
    } finally {
      this.#live = wasLive;
    }
  }

  #sendOps(ops) {
    for (let i = 0; i < ops.length; i += MAX_BATCH) {
      this.#send(ops.slice(i, i + MAX_BATCH));
    }
  }

  #resync(reason) {
    if (this.#resynced) {
      return;
    }
    this.#resynced = true;
    this.#onResync(reason);
  }

  #status() {
    this.#onStatus({ connected: this.#connected, live: this.#live, pending: this.#pending.size, lastSeq: this.#lastSeq });
  }
}
