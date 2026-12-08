// DocSync (static/js/sync.js) against a fake server: the client rules of docs/MESSAGING.md §5.
// Everything is driven by hand (broadcasts, acks, page answers), so order is deterministic.
// Run: node --test 'src/test/js/*.test.mjs'

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { LocalReplica, idKey } from '../../main/resources/static/js/rga.js';
import { DocSync, MAX_BATCH } from '../../main/resources/static/js/sync.js';

/** A fake server: a committed log of {seq, op}, a page endpoint, and a record of everything sent. */
function fakeServer({ pageLimit = 1000 } = {}) {
  const log = [];
  const sent = [];
  let fetches = 0;
  return {
    log,
    sent,
    get fetches() { return fetches; },
    commit(op) {
      const entry = { seq: log.length + 1, op };
      log.push(entry);
      return entry;
    },
    async fetchPage(afterSeq) {
      fetches++;
      return { ops: log.filter((e) => e.seq > afterSeq).slice(0, pageLimit), lastSeq: log.length };
    },
  };
}

function setup({ pageLimit, replicaId = 'me' } = {}) {
  const server = fakeServer({ pageLimit });
  const replica = new LocalReplica(replicaId);
  const view = { renders: 0, beforeChange() {}, afterChange() { this.renders++; } };
  const resyncs = [];
  const timers = [];
  const sync = new DocSync({
    replica,
    send: (ops) => server.sent.push(ops),
    fetchPage: (afterSeq) => server.fetchPage(afterSeq),
    view,
    onResync: (reason) => resyncs.push(reason),
    setTimer: (fn) => timers.push(fn),
  });
  return { server, replica, view, resyncs, timers, sync };
}

/** Another user's typing, committed on the fake server. */
function othersType(server, writer, text) {
  return writer.insertText(writer.visibleLength, text).map((op) => server.commit(op));
}

/** connected(), answering the barrier as the server would; resolves when live. */
async function connect(sync, server) {
  const done = sync.connected();
  assert.deepEqual(server.sent.at(-1), [], 'the barrier (an empty batch) is sent first');
  sync.onAck({ documentId: 'd', results: [] });
  await done;
}

const flush = () => new Promise((resolve) => setImmediate(resolve));

test('opening: no fetch before the barrier is acknowledged, then catch-up from 0', async () => {
  const { server, replica, sync } = setup();
  othersType(server, new LocalReplica('w'), 'Hello');

  const done = sync.connected();
  await flush();
  assert.equal(server.fetches, 0, 'the fetch must wait for the barrier ack');
  sync.onAck({ documentId: 'd', results: [] });
  await done;

  assert.equal(server.fetches, 1);
  assert.equal(replica.text(), 'Hello');
  assert.equal(sync.lastSeq, 5);
});

test('broadcasts that arrive during catch-up are buffered, then applied once', async () => {
  const { server, replica, sync } = setup();
  const writer = new LocalReplica('w');
  othersType(server, writer, 'ab');
  const done = sync.connected();
  // Committed after we subscribed and before we fetched: reaches us live AND in the page.
  const [c] = othersType(server, writer, 'c');
  sync.onBroadcast(c);
  sync.onAck({ documentId: 'd', results: [] });
  await done;
  // Committed after the fetch: live only.
  sync.onBroadcast(othersType(server, writer, 'd')[0]);

  assert.equal(replica.text(), 'abcd');
  assert.equal(sync.lastSeq, 4);
});

test('a gap holds later ops and triggers one catch-up', async () => {
  const { server, replica, sync } = setup();
  const writer = new LocalReplica('w');
  await connect(sync, server);
  const entries = othersType(server, writer, 'wxyz'); // seq 1..4
  const fetchesBefore = server.fetches;

  sync.onBroadcast(entries[2]);   // seq 3: 1 and 2 are missing
  sync.onBroadcast(entries[3]);   // seq 4: still behind the gap
  assert.equal(replica.text(), '', 'nothing applied out of order');
  await flush();

  assert.equal(server.fetches, fetchesBefore + 1, 'exactly one catch-up');
  assert.equal(replica.text(), 'wxyz');
  assert.equal(sync.lastSeq, 4);
});

test('own edits are sent at once, in batches of at most MAX_BATCH, and leave pending when acknowledged', async () => {
  const { server, replica, sync } = setup();
  await connect(sync, server);
  server.sent.length = 0;

  const ops = replica.insertText(0, 'x'.repeat(1000));
  sync.localEdit(ops);
  assert.deepEqual(server.sent.map((batch) => batch.length), [MAX_BATCH, MAX_BATCH, 1000 - 2 * MAX_BATCH]);
  assert.equal(sync.pendingCount, 1000);

  // The server commits them; acks come back in batches; our own ops come back as broadcasts.
  ops.forEach((op) => server.commit(op));
  sync.onAck({ documentId: 'd', results: ops.slice(0, 400).map((op, i) => ({ opId: op.id, status: 'committed', seq: i + 1 })) });
  sync.onAck({ documentId: 'd', results: ops.slice(400).map((op, i) => ({ opId: op.id, status: 'duplicate', seq: i + 401 })) });
  assert.equal(sync.pendingCount, 0);
  server.log.forEach((entry) => sync.onBroadcast(entry));
  assert.equal(sync.lastSeq, 1000, 'own ops apply as duplicates and still advance lastSeq');
  assert.equal(replica.text(), 'x'.repeat(1000));
});

test('reconnect: catch up from lastSeq, then resend every pending op unchanged, in order', async () => {
  const { server, replica, sync } = setup();
  const writer = new LocalReplica('w');
  await connect(sync, server);
  othersType(server, writer, 'ab').forEach((e) => sync.onBroadcast(e));

  sync.disconnected();
  const offline = replica.insertText(0, 'hi');          // typed while offline
  sync.localEdit(offline);
  othersType(server, writer, 'cd');                      // missed while offline
  server.sent.length = 0;

  await connect(sync, server);

  assert.equal(sync.lastSeq, 4, 'caught up on what was missed');
  assert.deepEqual(server.sent, [[], offline], 'barrier, then the pending ops exactly as created');
  assert.equal(replica.text(), 'hiabcd');
});

test('an error result is resent later; a rejection triggers exactly one resync', async () => {
  const { server, replica, resyncs, timers, sync } = setup();
  await connect(sync, server);
  const [op] = replica.insertText(0, 'q');
  sync.localEdit([op]);
  server.sent.length = 0;

  sync.onAck({ documentId: 'd', results: [{ opId: op.id, status: 'error', detail: 'db down' }] });
  assert.equal(sync.pendingCount, 1);
  assert.equal(timers.length, 1);
  timers[0]();
  assert.deepEqual(server.sent, [[op]], 'resent unchanged');

  sync.onAck({ documentId: 'd', results: [{ opId: op.id, status: 'rejected', reason: 'invalid', detail: 'x' }] });
  sync.onAck({ documentId: 'd', results: [{ opId: op.id, status: 'rejected', reason: 'invalid', detail: 'x' }] });
  assert.equal(resyncs.length, 1);
  assert.match(resyncs[0], /rejected: invalid/);
});

test('a committed op that does not apply means resync, and nothing more is applied', async () => {
  const { server, replica, resyncs, sync } = setup();
  await connect(sync, server);
  const ghost = { type: 'insert', id: { lamport: 5, replica: 'x' }, after: { lamport: 4, replica: 'nobody' }, codePoint: 97 };
  sync.onBroadcast({ seq: 1, op: ghost });
  sync.onBroadcast(server.commit({ type: 'insert', id: { lamport: 1, replica: 'w' }, after: null, codePoint: 98 }));
  assert.equal(resyncs.length, 1);
  assert.match(resyncs[0], /missing-dependency/);
  assert.equal(replica.text(), '');
});

test('an old seq arriving late is ignored and never moves lastSeq backwards', async () => {
  // Added after mutation J7 (removing the "seq <= lastSeq: ignore" rule) went unnoticed: re-applying
  // an old op is harmless to the text (duplicate), but lastSeq fell back, so the next new op looked
  // like a gap and every later catch-up started from the wrong place.
  const { server, replica, sync } = setup();
  const writer = new LocalReplica('w');
  await connect(sync, server);
  const entries = othersType(server, writer, 'abcde');
  entries.forEach((e) => sync.onBroadcast(e));
  const fetchesBefore = server.fetches;

  sync.onBroadcast(entries[1]);                       // seq 2 again, late
  assert.equal(sync.lastSeq, 5);
  sync.onBroadcast(othersType(server, writer, 'f')[0]); // seq 6: the next op, not a gap
  await flush();
  assert.equal(sync.lastSeq, 6);
  assert.equal(server.fetches, fetchesBefore, 'no needless catch-up');
  assert.equal(replica.text(), 'abcdef');
});

test('pause holds remote changes; resume applies them', async () => {
  const { server, replica, sync } = setup();
  const writer = new LocalReplica('w');
  await connect(sync, server);
  sync.pause();
  othersType(server, writer, 'zz').forEach((e) => sync.onBroadcast(e));
  assert.equal(replica.text(), '');
  sync.resume();
  assert.equal(replica.text(), 'zz');
});

test('a connection that drops before the barrier is acknowledged rejects connected()', async () => {
  const { sync } = setup();
  const done = sync.connected();
  sync.disconnected();
  await assert.rejects(done, /disconnected/);
});

test('acks remove exactly the acknowledged ops from pending', async () => {
  const { server, replica, sync } = setup();
  await connect(sync, server);
  const ops = replica.insertText(0, 'abc');
  sync.localEdit(ops);
  sync.onAck({ documentId: 'd', results: [{ opId: ops[1].id, status: 'committed', seq: 2 }] });
  assert.equal(sync.pendingCount, 2);
  server.sent.length = 0;
  sync.disconnected();
  await connect(sync, server);
  assert.deepEqual(server.sent[1].map((op) => idKey(op.id)), [ops[0], ops[2]].map((op) => idKey(op.id)));
});

// --- Phase 7: the idle re-check (D-065) ---------------------------------------------------------

/** A DocSync with the idle re-check on, a fake clock, and every timer kept for the test to run. */
function idleSetup() {
  const server = fakeServer();
  const replica = new LocalReplica('me');
  const timers = [];
  let clock = 0;
  const sync = new DocSync({
    replica,
    send: (ops) => server.sent.push(ops),
    fetchPage: (afterSeq) => server.fetchPage(afterSeq),
    view: { beforeChange() {}, afterChange() {} },
    onResync: () => {},
    setTimer: (fn, ms) => timers.push({ fn, ms }),
    idleCheckMs: 1000,
    now: () => clock,
  });
  return { server, replica, sync, timers, advance: (ms) => { clock += ms; } };
}

test('idle re-check: an op whose broadcast was lost is found after a quiet interval', async () => {
  const { server, replica, sync, timers, advance } = idleSetup();
  await connect(sync, server);
  assert.equal(timers.length, 1, 'one idle timer per connection');
  assert.equal(timers[0].ms, 1000);

  othersType(server, new LocalReplica('w'), 'x');      // committed, but the broadcast never arrives
  const fetchesBefore = server.fetches;
  advance(1000);
  timers[0].fn();
  await flush();

  assert.equal(server.fetches, fetchesBefore + 1);
  assert.equal(replica.text(), 'x');
  assert.equal(sync.lastSeq, 1);
  assert.equal(timers.length, 2, 'and the next check is scheduled');
});

test('idle re-check: nothing is fetched while broadcasts keep arriving', async () => {
  const { server, sync, timers, advance } = idleSetup();
  const writer = new LocalReplica('w');
  await connect(sync, server);
  const fetchesBefore = server.fetches;
  advance(900);
  othersType(server, writer, 'a').forEach((e) => sync.onBroadcast(e));
  advance(100);                                         // 1000 since connecting, only 100 since the broadcast
  timers[0].fn();
  await flush();
  assert.equal(server.fetches, fetchesBefore);
});

test('idle re-check: an old connection\'s timer does nothing after a reconnect', async () => {
  const { server, sync, timers, advance } = idleSetup();
  await connect(sync, server);
  sync.disconnected();
  await connect(sync, server);
  const fetchesBefore = server.fetches;
  const timersBefore = timers.length;
  advance(5000);
  timers[0].fn();                                       // the first connection's chain
  await flush();
  assert.equal(server.fetches, fetchesBefore, 'no fetch');
  assert.equal(timers.length, timersBefore, 'and it does not reschedule itself');
});
