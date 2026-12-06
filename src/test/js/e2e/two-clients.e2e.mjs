// End to end: the real browser modules (rga.js, sync.js, vendored stompjs) running in Node against
// a running app, minus the textarea. Not part of the unit-test glob, because it needs a server.
//
//   docker compose up -d --wait && ./mvnw spring-boot:run      (in another terminal)
//   BASE_URL=http://localhost:8080 node --test 'src/test/js/e2e/*.e2e.mjs'
//
// Node 22+ provides a global WebSocket, which stompjs uses as a browser would.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { randomBytes } from 'node:crypto';
import { LocalReplica } from '../../../main/resources/static/js/rga.js';
import { DocSync } from '../../../main/resources/static/js/sync.js';

const require = createRequire(import.meta.url);
const StompJs = require('../../../main/resources/static/vendor/stompjs-7.5.0/stomp.umd.min.js');

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8080';
const WS_URL = BASE_URL.replace(/^http/, 'ws');

async function createDocument(title) {
  const response = await fetch(BASE_URL + '/api/documents', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title }),
  });
  assert.equal(response.status, 201);
  return (await response.json()).id;
}

async function serverLastSeq(documentId) {
  const response = await fetch(BASE_URL + '/api/documents/' + documentId + '/ops?afterSeq=' + Number.MAX_SAFE_INTEGER);
  return (await response.json()).lastSeq;
}

/** What app.js builds, minus the DOM: a replica, a DocSync and a STOMP client. */
function openClient(documentId) {
  const replicaId = randomBytes(16).toString('base64url');
  const replica = new LocalReplica(replicaId);
  const resyncs = [];
  let markLive;
  const firstLive = new Promise((resolve) => { markLive = resolve; });
  let status = {};
  const client = new StompJs.Client({
    brokerURL: WS_URL + '/ws?replicaId=' + replicaId,
    reconnectDelay: 200,
    debug: () => {},
  });
  const sync = new DocSync({
    replica,
    send: (ops) => client.publish({
      destination: '/app/docs/' + documentId + '/ops',
      body: JSON.stringify({ ops }),
      headers: { 'content-type': 'application/json' },
    }),
    fetchPage: async (afterSeq) => {
      const response = await fetch(BASE_URL + '/api/documents/' + documentId + '/ops?afterSeq=' + afterSeq);
      assert.equal(response.status, 200);
      return response.json();
    },
    view: { beforeChange() {}, afterChange() {} },
    onResync: (reason) => resyncs.push(reason),
    onStatus: (s) => {
      status = s;
      if (s.live) {
        markLive();
      }
    },
  });
  client.onConnect = () => {
    client.subscribe('/topic/docs/' + documentId, (m) => sync.onBroadcast(JSON.parse(m.body)));
    client.subscribe('/user/queue/acks', (m) => sync.onAck(JSON.parse(m.body)));
    sync.connected().catch(() => {});
  };
  client.onWebSocketClose = () => sync.disconnected();
  client.activate();
  return {
    replica, sync, client, resyncs, firstLive,
    get status() { return status; },
    /** Types `text` one character at a time at the end, each keystroke its own SEND (no waiting). */
    typeAtEnd(text) {
      for (const ch of text) {
        sync.localEdit(replica.insertText(replica.visibleLength, ch));
      }
    },
    typeAt(index, text) {
      for (const ch of text) {
        sync.localEdit(replica.insertText(index++, ch));
      }
    },
  };
}

/** Waits until every client is live, has nothing pending and has applied the server's lastSeq. */
async function settled(documentId, clients, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const lastSeq = await serverLastSeq(documentId);
    if (clients.every((c) => c.status.live && c.sync.pendingCount === 0 && c.sync.lastSeq === lastSeq)) {
      return lastSeq;
    }
    if (Date.now() > deadline) {
      throw new Error('not settled: server ' + lastSeq + ', clients ' + JSON.stringify(clients.map((c) => c.status)));
    }
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
}

test('two clients typing at the same spot at the same time end up identical, each word whole', async () => {
  const documentId = await createDocument('e2e concurrent');
  const alice = openClient(documentId);
  const bob = openClient(documentId);
  try {
    await Promise.all([alice.firstLive, bob.firstLive]);
    alice.typeAt(0, 'Hello');   // both start at position 0 of the empty document, without waiting
    bob.typeAt(0, 'World');
    const lastSeq = await settled(documentId, [alice, bob]);

    assert.equal(lastSeq, 10);
    assert.equal(alice.replica.text(), bob.replica.text());
    assert.ok(['HelloWorld', 'WorldHello'].includes(alice.replica.text()), alice.replica.text());
    assert.deepEqual(alice.resyncs.concat(bob.resyncs), []);
  } finally {
    await alice.client.deactivate();
    await bob.client.deactivate();
  }
});

test('a 1000-character paste (three SENDs of up to 400 ops) reaches the other client', async () => {
  const documentId = await createDocument('e2e paste');
  const alice = openClient(documentId);
  const bob = openClient(documentId);
  try {
    await Promise.all([alice.firstLive, bob.firstLive]);
    alice.sync.localEdit(alice.replica.insertText(0, 'p'.repeat(1000)));
    await settled(documentId, [alice, bob], 30000);
    assert.equal(bob.replica.text(), 'p'.repeat(1000));
  } finally {
    await alice.client.deactivate();
    await bob.client.deactivate();
  }
});

test('a client that goes offline, edits, and reconnects catches up and its edits arrive once', async () => {
  const documentId = await createDocument('e2e reconnect');
  const alice = openClient(documentId);
  const bob = openClient(documentId);
  try {
    await Promise.all([alice.firstLive, bob.firstLive]);
    alice.typeAtEnd('shared');
    await settled(documentId, [alice, bob]);

    await bob.client.deactivate();            // Bob's network drops
    alice.typeAtEnd(' text');                 // Alice keeps typing
    bob.typeAt(0, '>');                       // Bob types while offline: pending, not sent
    assert.equal(bob.sync.pendingCount, 1);

    bob.client.activate();                    // reconnect: barrier, catch up, resend pending
    const lastSeq = await settled(documentId, [alice, bob]);

    assert.equal(lastSeq, 6 + 5 + 1, 'every op committed exactly once');
    assert.equal(alice.replica.text(), '>shared text');
    assert.equal(bob.replica.text(), alice.replica.text());

    const late = openClient(documentId);      // a third client opening the document now
    try {
      await late.firstLive;
      await settled(documentId, [late]);
      assert.equal(late.replica.text(), '>shared text');
    } finally {
      await late.client.deactivate();
    }
  } finally {
    await alice.client.deactivate();
    await bob.client.deactivate();
  }
});
