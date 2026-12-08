// End to end across two running instances (Phase 7): the real browser modules (rga.js, sync.js,
// vendored stompjs) in Node, one client per instance. Skipped unless BASE_URL_2 is set.
//
//   docker compose up -d --wait
//   ./mvnw spring-boot:run                       # instance A on 8080
//   SERVER_PORT=8081 ./mvnw spring-boot:run      # instance B on 8081
//   BASE_URL=http://localhost:8080 BASE_URL_2=http://localhost:8081 \
//     REDIS_CONTAINER=collab-editor-v2-redis-1 node --test 'src/test/js/e2e/*.e2e.mjs'
//
// REDIS_CONTAINER (optional) lets the last test pause Redis with `docker pause`, so a broadcast
// between instances is lost and only the idle re-check (D-065) can recover it.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { randomBytes } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { LocalReplica } from '../../../main/resources/static/js/rga.js';
import { DocSync } from '../../../main/resources/static/js/sync.js';

const require = createRequire(import.meta.url);
const StompJs = require('../../../main/resources/static/vendor/stompjs-7.5.0/stomp.umd.min.js');

const A = process.env.BASE_URL ?? 'http://localhost:8080';
const B = process.env.BASE_URL_2;
const REDIS_CONTAINER = process.env.REDIS_CONTAINER;
const skip = B ? false : 'set BASE_URL_2 to a second running instance';

async function createDocument(title) {
  const response = await fetch(A + '/api/documents', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title }),
  });
  assert.equal(response.status, 201);
  return (await response.json()).id;
}

async function serverLastSeq(documentId) {
  const response = await fetch(A + '/api/documents/' + documentId + '/ops?afterSeq=' + Number.MAX_SAFE_INTEGER);
  return (await response.json()).lastSeq;
}

/** What app.js builds, minus the DOM, connected to the instance at `baseUrl`. */
function openClient(baseUrl, documentId, idleCheckMs) {
  const replicaId = randomBytes(16).toString('base64url');
  const replica = new LocalReplica(replicaId);
  let markLive;
  const firstLive = new Promise((resolve) => { markLive = resolve; });
  let status = {};
  const client = new StompJs.Client({ brokerURL: baseUrl.replace(/^http/, 'ws') + '/ws?replicaId=' + replicaId, reconnectDelay: 200, debug: () => {} });
  const sync = new DocSync({
    replica,
    send: (ops) => client.publish({ destination: '/app/docs/' + documentId + '/ops', body: JSON.stringify({ ops }), headers: { 'content-type': 'application/json' } }),
    fetchPage: async (afterSeq) => (await fetch(baseUrl + '/api/documents/' + documentId + '/ops?afterSeq=' + afterSeq)).json(),
    view: { beforeChange() {}, afterChange() {} },
    onResync: (reason) => { throw new Error('unexpected resync: ' + reason); },
    onStatus: (s) => {
      status = s;
      if (s.live) {
        markLive();
      }
    },
    idleCheckMs,
  });
  client.onConnect = () => {
    client.subscribe('/topic/docs/' + documentId, (m) => sync.onBroadcast(JSON.parse(m.body)));
    client.subscribe('/user/queue/acks', (m) => sync.onAck(JSON.parse(m.body)));
    sync.connected().catch(() => {});
  };
  client.onWebSocketClose = () => sync.disconnected();
  client.activate();
  return { replica, sync, client, firstLive, get status() { return status; } };
}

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

test('clients on two instances typing at the same spot converge', { skip }, async () => {
  const documentId = await createDocument('e2e two instances');
  const alice = openClient(A, documentId);
  const bob = openClient(B, documentId);
  try {
    await Promise.all([alice.firstLive, bob.firstLive]);
    // Both type a word at position 0 of the empty document, one keystroke per SEND, without waiting.
    [...'Hello'].forEach((ch, i) => alice.sync.localEdit(alice.replica.insertText(i, ch)));
    [...'World'].forEach((ch, i) => bob.sync.localEdit(bob.replica.insertText(i, ch)));
    const lastSeq = await settled(documentId, [alice, bob]);
    assert.equal(lastSeq, 10);
    assert.equal(alice.replica.text(), bob.replica.text());
    assert.ok(['HelloWorld', 'WorldHello'].includes(alice.replica.text()), alice.replica.text());
  } finally {
    await alice.client.deactivate();
    await bob.client.deactivate();
  }
});

test('a broadcast lost between instances (Redis paused) is recovered by the idle re-check',
  { skip: skip || (REDIS_CONTAINER ? false : 'set REDIS_CONTAINER to pause Redis') }, async () => {
    const documentId = await createDocument('e2e lost broadcast');
    const alice = openClient(A, documentId, 1000);
    const bob = openClient(B, documentId, 1000);
    try {
      await Promise.all([alice.firstLive, bob.firstLive]);
      execFileSync('docker', ['pause', REDIS_CONTAINER]);
      try {
        alice.sync.localEdit(alice.replica.insertText(0, 'x'));
        // Alice's instance commits and acks without Redis; Bob's instance never hears of it.
        const deadline = Date.now() + 10000;
        while (bob.replica.text() !== 'x') {
          assert.ok(Date.now() < deadline, 'Bob never caught up');
          await new Promise((resolve) => setTimeout(resolve, 50));
        }
      } finally {
        execFileSync('docker', ['unpause', REDIS_CONTAINER]);
      }
      assert.equal(alice.sync.pendingCount, 0, 'Alice\'s op was acknowledged during the outage');
      assert.equal(bob.sync.lastSeq, 1);
    } finally {
      await alice.client.deactivate();
      await bob.client.deactivate();
    }
  });
