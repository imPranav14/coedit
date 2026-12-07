// presence.js (Phase 6): anchors (D-060), the merge rules, the sender, the mirror pane's segments.
// Run: node --test 'src/test/js/*.test.mjs'

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { LocalReplica } from '../../main/resources/static/js/rga.js';
import {
  anchorsFor, resolveAnchor, resolvePresence, PresenceView, PresenceSync, mirrorSegments, colorFor,
} from '../../main/resources/static/js/presence.js';

const id = (lamport, replica) => ({ lamport, replica });

/**
 * The worked example of docs/PRESENCE.md §2: Alice typed "Hello world" and selected "world";
 * concurrently Carol inserted "big " before "world" and Bob deleted "wor".
 */
function workedExample() {
  const alice = new LocalReplica('a');
  const aliceOps = alice.insertText(0, 'Hello world');
  const selection = anchorsFor(alice.document, 6, 11, 'forward');

  const carol = new LocalReplica('c');
  aliceOps.forEach((op) => carol.apply(op));
  const carolOps = carol.insertText(6, 'big ');

  const bob = new LocalReplica('b');
  aliceOps.forEach((op) => bob.apply(op));
  const bobOps = [bob.delete(6), bob.delete(6), bob.delete(6)];

  const viewer = new LocalReplica('v');
  [...aliceOps, ...carolOps, ...bobOps].forEach((op) => viewer.apply(op));
  return { selection, viewer };
}

test('anchorsFor: caret after the character on its left, selection anchored inward', () => {
  const r = new LocalReplica('a');
  r.insertText(0, 'Hello world');
  assert.deepEqual(anchorsFor(r.document, 0, 0, 'none'), { caret: { id: null, bias: 'after' }, selection: null });
  assert.deepEqual(anchorsFor(r.document, 5, 5, 'none').caret, { id: id(5, 'a'), bias: 'after' });
  assert.deepEqual(anchorsFor(r.document, 6, 11, 'forward'), {
    caret: { id: id(11, 'a'), bias: 'after' },
    selection: { start: { id: id(7, 'a'), bias: 'before' }, end: { id: id(11, 'a'), bias: 'after' } },
  });
  // Selected right to left: the caret is at the start.
  assert.deepEqual(anchorsFor(r.document, 6, 11, 'backward').caret, { id: id(6, 'a'), bias: 'after' });
});

test('worked example: the selection shrinks to "ld" and Carol\'s text stays outside (E2)', () => {
  const { selection, viewer } = workedExample();
  assert.equal(viewer.text(), 'Hello big ld');
  assert.deepEqual(resolvePresence(viewer.document, selection), { caret: 12, selection: { start: 10, end: 12 } });
  assert.equal(viewer.text().slice(10, 12), 'ld');
});

test('worked example, rejected alternative: anchoring the start after its left neighbour lets "big " in (E1)', () => {
  const { viewer } = workedExample();
  const e1Start = resolveAnchor(viewer.document, { id: id(6, 'a'), bias: 'after' });
  assert.equal(viewer.text().slice(e1Start, 12), 'big ld');
});

test('a caret stays before text another user types at its position (left affinity)', () => {
  const alice = new LocalReplica('a');
  const ops = alice.insertText(0, 'Hello');
  const bobsCaret = { caret: { id: id(5, 'a'), bias: 'after' }, selection: null };  // after "o"
  const viewer = new LocalReplica('v');
  ops.forEach((op) => viewer.apply(op));
  viewer.apply(alice.insert(5, ','.codePointAt(0)));
  assert.equal(viewer.text(), 'Hello,');
  assert.equal(resolvePresence(viewer.document, bobsCaret).caret, 5);
});

test('an anchor whose element has not arrived is unresolved, then resolves when it does', () => {
  const bob = new LocalReplica('b');
  const typed = bob.insertText(0, 'X');
  const bobsState = anchorsFor(bob.document, 1, 1, 'none');   // caret after his new "X"
  const alice = new LocalReplica('a');
  assert.equal(resolvePresence(alice.document, bobsState), null, 'presence overtook the op: not drawn');
  typed.forEach((op) => alice.apply(op));
  assert.deepEqual(resolvePresence(alice.document, bobsState), { caret: 1, selection: null });
});

test('deleting every selected character leaves a caret and no selection', () => {
  const r = new LocalReplica('a');
  r.insertText(0, 'abcdef');
  const state = anchorsFor(r.document, 2, 4, 'forward');          // "cd"
  r.delete(2);
  r.delete(2);
  assert.equal(r.text(), 'abef');
  assert.deepEqual(resolvePresence(r.document, state), { caret: 2, selection: null });
});

test('positionBefore agrees with positionAfter for every element, deleted or not', () => {
  const r = new LocalReplica('r');
  r.insertText(0, 'abcdefghij');
  r.delete(3);
  r.delete(0);
  r.insertText(4, 'XY');
  const doc = r.document;
  for (const element of doc.elements()) {
    const after = doc.positionAfter(element.id);
    const before = doc.positionBefore(element.id);
    assert.equal(before, after - (element.deleted ? 0 : 1), JSON.stringify(element));
  }
  assert.equal(doc.positionBefore(null), null, 'nothing is before the start');
  assert.equal(doc.positionBefore(id(99, 'nobody')), null);
});

test('PresenceView: higher version wins, own events ignored, stale and repeated dropped', () => {
  const view = new PresenceView('me');
  const update = (replicaId, version, name = replicaId) => ({ type: 'update', replicaId, version, name, caret: { id: null, bias: 'after' } });
  assert.equal(view.apply(update('me', 1)), false);
  assert.equal(view.apply(update('bob', 2)), true);
  assert.equal(view.apply(update('bob', 2)), false, 'repeat');
  assert.equal(view.apply(update('bob', 1, 'old')), false, 'stale');
  assert.equal(view.apply(update('bob', 3, 'Bobby')), true);
  assert.deepEqual(view.participants().map((p) => p.name), ['Bobby']);
});

test('PresenceView: a clean "left" blocks older updates; a lapsed "left" lets the same version back', () => {
  const view = new PresenceView('me');
  const update = (version) => ({ type: 'update', replicaId: 'bob', version, name: 'Bob', caret: { id: null, bias: 'after' } });
  view.apply(update(5));
  assert.equal(view.apply({ type: 'left', replicaId: 'bob', version: 5 }), true);
  assert.equal(view.apply(update(5)), false, 'a delayed update from before the clean leave');
  assert.equal(view.apply(update(6)), true, 'back with something newer');

  assert.equal(view.apply({ type: 'left', replicaId: 'bob' }), true, 'lease lapsed');
  assert.equal(view.apply(update(6)), true, 'the same version is accepted again after a lapse');
  assert.equal(view.apply({ type: 'left', replicaId: 'bob', version: 4 }), false, 'a "left" older than what we have');
  assert.equal(view.participants().length, 1);
});

/** A PresenceSync with a fake transport, snapshot, clock and timer. */
function presenceSync({ snapshot = { participants: [] }, failSnapshot = false } = {}) {
  const sent = [];
  const timers = [];
  let clock = 0;
  let changes = 0;
  const sync = new PresenceSync({
    replicaId: 'me',
    send: (update) => sent.push(update),
    fetchSnapshot: async () => {
      if (failSnapshot) {
        throw new Error('503');
      }
      return snapshot;
    },
    onChange: () => changes++,
    setTimer: (fn, ms) => timers.push({ fn, ms }),
    now: () => clock,
  });
  return { sync, sent, timers, advance: (ms) => { clock += ms; }, changes: () => changes };
}

const state = (name, caretId = null) => ({ name, caret: { id: caretId, bias: 'after' }, selection: null });

test('PresenceSync: events before connected() are buffered and applied over the snapshot', async () => {
  const bob = { type: 'update', replicaId: 'bob', version: 3, name: 'Bob', caret: { id: null, bias: 'after' } };
  const { sync } = presenceSync({ snapshot: { participants: [{ ...bob, version: 2, name: 'Bob (old)' }] } });
  sync.onEvent(bob);                                           // arrived while fetching
  assert.deepEqual(sync.participants(), [], 'nothing shown before connecting');
  await sync.connected();
  assert.deepEqual(sync.participants().map((p) => p.name), ['Bob'], 'version 3 beats the snapshot\'s 2');
});

test('PresenceSync: sends only changes, at most once per interval, always the latest, with rising versions', async () => {
  const { sync, sent, timers, advance } = presenceSync();
  sync.local(state('Al'));                                     // offline: nothing sent yet
  assert.equal(sent.length, 0);
  await sync.connected();
  assert.deepEqual(sent, [{ version: 1, ...state('Al') }], 'announced on connect');

  sync.local(state('Al'));                                     // unchanged
  assert.equal(sent.length, 1);
  sync.local(state('Al', id(1, 'me')));                        // changed, but within 100 ms
  sync.local(state('Al', id(2, 'me')));
  assert.equal(sent.length, 1);
  assert.equal(timers.length, 1, 'one timer for the burst');
  assert.equal(timers[0].ms, 100);
  advance(100);
  timers[0].fn();
  assert.deepEqual(sent.at(-1), { version: 2, ...state('Al', id(2, 'me')) }, 'only the latest');

  advance(500);
  sync.local(state('Alice', id(2, 'me')));                     // after the interval: sent at once
  assert.equal(sent.at(-1).version, 3);
  assert.equal(sent.at(-1).name, 'Alice');
});

test('PresenceSync: a reconnect re-announces the same state with a higher version; disconnect clears others', async () => {
  const bob = { type: 'update', replicaId: 'bob', version: 1, name: 'Bob', caret: { id: null, bias: 'after' } };
  const { sync, sent } = presenceSync({ snapshot: { participants: [bob] } });
  sync.local(state('Al'));
  await sync.connected();
  assert.equal(sync.participants().length, 1);
  sync.disconnected();
  assert.deepEqual(sync.participants(), []);
  await sync.connected();
  assert.deepEqual(sent.map((u) => u.version), [1, 2]);
  assert.equal(sync.version, 2);
});

test('PresenceSync: a failed snapshot means "unavailable", but live events still work', async () => {
  const { sync } = presenceSync({ failSnapshot: true });
  await sync.connected();
  assert.equal(sync.available, false);
  sync.onEvent({ type: 'update', replicaId: 'bob', version: 1, name: 'Bob', caret: { id: null, bias: 'after' } });
  assert.equal(sync.participants().length, 1);
});

test('mirrorSegments: carets between runs, selections as runs, emoji kept whole', () => {
  const segments = mirrorSegments('a😀cd', [
    { replicaId: 'x', caret: 2, selection: { start: 1, end: 3 } },
    { replicaId: 'y', caret: 0, selection: null },
  ]);
  assert.deepEqual(segments, [
    { type: 'caret', replicaId: 'y' },
    { type: 'text', text: 'a', selectedBy: [] },
    { type: 'text', text: '😀', selectedBy: ['x'] },
    { type: 'caret', replicaId: 'x' },
    { type: 'text', text: 'c', selectedBy: ['x'] },
    { type: 'text', text: 'd', selectedBy: [] },
  ]);
  assert.deepEqual(mirrorSegments('ab', [{ replicaId: 'z', caret: 2, selection: null }]).at(-1), { type: 'caret', replicaId: 'z' });
});

test('colorFor is stable per replica ID', () => {
  assert.equal(colorFor('abc'), colorFor('abc'));
  assert.match(colorFor('abc'), /^hsl\(\d+ 70% 45%\)$/);
  assert.notEqual(colorFor('abc'), colorFor('abd'));
});
