// Wiring for index.html: document picker, STOMP connection (vendored stompjs, D-039), DocSync,
// TextareaEditor. The rules themselves live in sync.js and editor.js; this file only connects them.

import { LocalReplica } from './rga.js';
import { DocSync } from './sync.js';
import { TextareaEditor } from './editor.js';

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
  });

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
    view,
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
    sync.connected().catch((error) => console.warn('connect sequence interrupted:', error.message));
  };
  client.onWebSocketClose = () => sync.disconnected();
  client.onStompError = (frame) => console.warn('STOMP error:', frame.headers.message);
  client.activate();

  // For poking around in the browser console during demos; nothing depends on it.
  globalThis.collab = { replica, sync, client };
}

const documentId = new URLSearchParams(location.search).get('doc');
if (documentId) {
  openDocument(documentId);
} else {
  showPicker();
}
