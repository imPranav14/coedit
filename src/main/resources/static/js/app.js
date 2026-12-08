// Wiring for index.html: document picker, STOMP connection (vendored stompjs, D-039), DocSync,
// TextareaEditor, presence (Phase 6). The rules themselves live in sync.js, editor.js and
// presence.js; this file only connects them to the page.

import { LocalReplica } from './rga.js';
import { DocSync } from './sync.js';
import { TextareaEditor, codePointIndex } from './editor.js';
import { PresenceSync, anchorsFor, resolvePresence, mirrorSegments, colorFor } from './presence.js';

const NAME_KEY = 'collab.name';

const $ = (id) => document.getElementById(id);

/** 16 random bytes as base64url: 22 characters from [A-Za-z0-9_-] (D-041). One per page load. */
function randomReplicaId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

function showPicker() {
  $('picker').hidden = false;
  $('create').addEventListener('submit', async (event) => {
    event.preventDefault();
    const response = await fetch('/api/documents', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: $('title').value }),
    });
    if (!response.ok) {
      $('picker-error').textContent = 'Could not create the document (' + response.status + ').';
      return;
    }
    const created = await response.json();
    location.search = '?doc=' + encodeURIComponent(created.id);
  });
  $('open').addEventListener('submit', (event) => {
    event.preventDefault();
    location.search = '?doc=' + encodeURIComponent($('doc-id').value.trim());
  });
}

async function openDocument(documentId) {
  const meta = await fetch('/api/documents/' + encodeURIComponent(documentId));
  if (!meta.ok) {
    $('picker').hidden = false;
    $('picker-error').textContent = 'No such document: ' + documentId;
    showPicker();
    return;
  }
  const { title } = await meta.json();
  document.title = title + ' · collab-editor';
  $('doc-title').textContent = title;
  $('share').value = location.href;
  $('editor').hidden = false;

  const replicaId = randomReplicaId();
  const replica = new LocalReplica(replicaId);
  const textarea = $('text');
  const view = new TextareaEditor(textarea, replica);
  textarea.disabled = true; // until the first catch-up is done

  const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const client = new globalThis.StompJs.Client({
    brokerURL: scheme + '//' + location.host + '/ws?replicaId=' + replicaId,
    reconnectDelay: 1000,          // stompjs reconnects on its own; onConnect runs again each time
    // Heartbeats both ways every 10 s (the server's setting, D-061). The Worker ticker keeps our
    // outgoing pings on time in a background tab, where browsers slow down ordinary timers.
    heartbeatIncoming: 10000,
    heartbeatOutgoing: 10000,
    heartbeatStrategy: globalThis.StompJs.TickerStrategy.Worker,
  });

  // Presence (Phase 6): our name, caret and selection out; everyone else's in, drawn in the mirror pane.
  const nameInput = $('name');
  nameInput.value = localStorage.getItem(NAME_KEY) || 'Guest-' + replicaId.slice(0, 4);
  const presence = new PresenceSync({
    replicaId,
    send: (update) => client.publish({
      destination: '/app/docs/' + documentId + '/presence',
      body: JSON.stringify(update),
      headers: { 'content-type': 'application/json' },
    }),
    fetchSnapshot: async () => {
      const response = await fetch('/api/documents/' + documentId + '/presence');
      if (!response.ok) {
        throw new Error('presence snapshot: HTTP ' + response.status);
      }
      return response.json();
    },
    onChange: () => scheduleRender(),
  });

  /** Sends our state if it changed. Skipped while the textarea and the replica disagree (IME composition). */
  const reportLocal = () => {
    const text = replica.text();
    const name = nameInput.value.trim();
    if (textarea.value !== text || name.length === 0) {
      return;
    }
    const start = codePointIndex(text, textarea.selectionStart);
    const end = codePointIndex(text, textarea.selectionEnd);
    presence.local({ name, ...anchorsFor(replica.document, start, end, textarea.selectionDirection) });
  };
  document.addEventListener('selectionchange', reportLocal);
  textarea.addEventListener('input', () => {   // runs after TextareaEditor's own input listener
    reportLocal();
    scheduleRender();
  });
  nameInput.addEventListener('input', () => {
    localStorage.setItem(NAME_KEY, nameInput.value.trim());
    reportLocal();
  });

  let renderQueued = false;
  const scheduleRender = () => {
    if (!renderQueued) {
      renderQueued = true;
      requestAnimationFrame(() => {
        renderQueued = false;
        renderPresence(replica, presence);
      });
    }
  };

  // DocSync's view: the textarea, plus a redraw of the mirror pane after remote ops.
  const docView = {
    beforeChange: () => view.beforeChange(),
    afterChange: () => {
      view.afterChange();
      scheduleRender();
    },
  };

  const sync = new DocSync({
    replica,
    send: (ops) => client.publish({
      destination: '/app/docs/' + documentId + '/ops',
      body: JSON.stringify({ ops }),
      headers: { 'content-type': 'application/json' },
    }),
    fetchPage: async (afterSeq) => {
      const response = await fetch('/api/documents/' + documentId + '/ops?afterSeq=' + afterSeq);
      if (!response.ok) {
        throw new Error('catch-up failed: HTTP ' + response.status);
      }
      return response.json();
    },
    // Phase 7 (D-065): with several instances a broadcast can be lost; after 10 s of silence,
    // ask the log whether anything was missed.
    idleCheckMs: 10000,
    view: docView,
    onResync: (reason) => {
      $('status').textContent = 'Out of step with the server (' + reason + '); reloading…';
      setTimeout(() => location.reload(), 1500);
    },
    onStatus: ({ connected, live, pending, lastSeq }) => {
      $('status').textContent = (connected ? (live ? 'live' : 'catching up…') : 'offline, reconnecting…')
        + ' · seq ' + lastSeq + ' · ' + pending + ' unacknowledged · replica ' + replicaId;
      if (live) {
        textarea.disabled = false;
      }
    },
  });
  view.attach(sync);

  client.onConnect = () => {
    client.subscribe('/topic/docs/' + documentId, (message) => sync.onBroadcast(JSON.parse(message.body)));
    client.subscribe('/user/queue/acks', (message) => sync.onAck(JSON.parse(message.body)));
    client.subscribe('/topic/docs/' + documentId + '/presence', (message) => presence.onEvent(JSON.parse(message.body)));
    // Presence after the document has caught up, so our anchors and theirs refer to elements we have.
    sync.connected()
      .then(() => presence.connected())
      .then(() => reportLocal())
      .catch((error) => console.warn('connect sequence interrupted:', error.message));
  };
  client.onWebSocketClose = () => {
    sync.disconnected();
    presence.disconnected();
  };
  client.onStompError = (frame) => console.warn('STOMP error:', frame.headers.message);
  client.activate();

  // For poking around in the browser console during demos; nothing depends on it.
  globalThis.collab = { replica, sync, client, presence };
}

/** Draws the participant list and the mirror pane (D-059). Plain DOM, rebuilt on each change. */
function renderPresence(replica, presence) {
  const doc = replica.document;
  const people = presence.participants().map((state) => ({ state, at: resolvePresence(doc, state) }));

  const list = $('participants');
  list.replaceChildren(...people.map(({ state, at }) => {
    const item = document.createElement('li');
    const swatch = document.createElement('span');
    swatch.className = 'swatch';
    swatch.style.background = colorFor(state.replicaId);
    item.append(swatch, document.createTextNode(state.name + (at === null ? ' (catching up…)' : '')));
    return item;
  }));
  $('presence-status').textContent = presence.available ? '' : 'Presence is unavailable right now; editing still works.';

  const resolved = people
    .filter(({ at }) => at !== null)
    .map(({ state, at }) => ({ replicaId: state.replicaId, name: state.name, ...at }));
  const names = new Map(resolved.map((p) => [p.replicaId, p.name]));
  const mirror = $('mirror');
  mirror.replaceChildren(...mirrorSegments(replica.text(), resolved).map((segment) => {
    const span = document.createElement('span');
    if (segment.type === 'caret') {
      span.className = 'caret';
      span.style.borderColor = colorFor(segment.replicaId);
      span.title = names.get(segment.replicaId);
      return span;
    }
    span.textContent = segment.text;
    if (segment.selectedBy.length > 0) {
      span.style.background = 'color-mix(in srgb, ' + colorFor(segment.selectedBy[0]) + ' 30%, transparent)';
      span.title = segment.selectedBy.map((id) => names.get(id)).join(', ');
    }
    return span;
  }));
}

const documentId = new URLSearchParams(location.search).get('doc');
if (documentId) {
  openDocument(documentId);
} else {
  showPicker();
}
