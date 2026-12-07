// End to end: presence.js and the vendored stompjs in Node against a running app (Phase 6).
// Not part of the unit-test glob, because it needs a server (and Redis for the snapshot).
//
//   docker compose up -d --wait && ./mvnw spring-boot:run      (in another terminal)
//   BASE_URL=http://localhost:8080 node --test 'src/test/js/e2e/*.e2e.mjs'

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { randomBytes, randomUUID } from 'node:crypto';
import { PresenceSync } from '../../../main/resources/static/js/presence.js';

const require = createRequire(import.meta.url);
const StompJs = require('../../../main/resources/static/vendor/stompjs-7.5.0/stomp.umd.min.js');

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8080';
const WS_URL = BASE_URL.replace(/^http/, 'ws');

/** What app.js builds for presence, minus the DOM and the document sync. */
function openPresence(documentId, name) {
  const replicaId = randomBytes(16).toString('base64url');
  const changes = [];
  const client = new StompJs.Client({ brokerURL: WS_URL + '/ws?replicaId=' + replicaId, reconnectDelay: 0, debug: () => {} });
  const presence = new PresenceSync({
    replicaId,
    send: (update) => client.publish({
      destination: '/app/docs/' + documentId + '/presence',
      body: JSON.stringify(update),
      headers: { 'content-type': 'application/json' },
    }),
    fetchSnapshot: async () => {
      const response = await fetch(BASE_URL + '/api/documents/' + documentId + '/presence');
      if (!response.ok) {
        throw new Error('HTTP ' + response.status);
      }
      return response.json();
    },
    onChange: () => changes.push(presence.participants().map((p) => p.name).join(',')),
  });
  const ready = new Promise((resolve) => {
    client.onConnect = () => {
      client.subscribe('/topic/docs/' + documentId + '/presence', (message) => presence.onEvent(JSON.parse(message.body)));
      presence.local({ name, caret: { id: null, bias: 'after' }, selection: null });
      presence.connected().then(resolve);
    };
  });
  client.onWebSocketClose = () => presence.disconnected();
  client.activate();
  return { replicaId, client, presence, ready, changes };
}

async function until(condition, what, ms = 5000) {
  const deadline = Date.now() + ms;
  while (!condition()) {
    if (Date.now() > deadline) {
      throw new Error('timed out waiting until ' + what);
    }
    await new Promise((resolve) => setTimeout(resolve, 20));
  }
}

test('two tabs see each other, a late joiner gets the snapshot, and leaving is announced', async () => {
  const documentId = randomUUID();   // presence doesn't check that the document exists
  const alice = openPresence(documentId, 'Alice');
  const bob = openPresence(documentId, 'Bob');
  await Promise.all([alice.ready, bob.ready]);

  await until(() => bob.presence.participants().some((p) => p.name === 'Alice'), 'Bob sees Alice');
  await until(() => alice.presence.participants().some((p) => p.name === 'Bob'), 'Alice sees Bob');

  // A name change is a new version and reaches the other tab.
  alice.presence.local({ name: 'Alice B.', caret: { id: null, bias: 'after' }, selection: null });
  await until(() => bob.presence.participants().some((p) => p.name === 'Alice B.'), 'Bob sees the new name');

  // A third tab that joins later learns about both from the snapshot (Redis), not from live events.
  const carol = openPresence(documentId, 'Carol');
  await carol.ready;
  await until(() => carol.presence.participants().length === 2, 'Carol sees both');
  assert.deepEqual(carol.presence.participants().map((p) => p.name), ['Alice B.', 'Bob']);
  assert.equal(carol.presence.available, true);

  await alice.client.deactivate();
  await until(() => bob.presence.participants().every((p) => p.name !== 'Alice B.'), 'Bob sees Alice leave');
  await until(() => carol.presence.participants().length === 1, 'Carol sees Alice leave');

  await bob.client.deactivate();
  await carol.client.deactivate();
});
