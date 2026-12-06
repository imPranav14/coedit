// The JS CRDT port against the Java engine's golden cases (D-053, R-002), plus JS-only checks.
// Run: node --test 'src/test/js/*.test.mjs'

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { RgaDocument, LocalReplica, compareIds, MAX_LAMPORT } from '../../main/resources/static/js/rga.js';

const fixtures = JSON.parse(readFileSync(new URL('../resources/crdt-fixtures.json', import.meta.url), 'utf8'));

test('the fixture file holds every outcome', () => {
  const statuses = new Set(fixtures.cases.flatMap((c) => c.steps.map((s) => s.result.status)));
  assert.deepEqual([...statuses].sort(), ['already-deleted', 'applied', 'duplicate', 'invalid', 'missing-dependency']);
});

for (const testCase of fixtures.cases) {
  test('same as Java: ' + testCase.name, () => {
    const doc = new RgaDocument();
    testCase.steps.forEach((step, i) => {
      assert.deepEqual(doc.apply(step.op), step.result, 'step ' + i + ': ' + JSON.stringify(step.op));
    });
    assert.deepEqual(doc.elements(), testCase.final.elements);
    assert.equal(doc.text(), testCase.final.text);
    assert.equal(doc.visibleLength, testCase.final.visibleLength);
    assert.equal(doc.clock, testCase.final.clock);
  });
}

test('the ID order matches Java: Lamport first, then replica ID by UTF-16 code units', () => {
  assert.equal(compareIds({ lamport: 3, replica: 'bob' }, { lamport: 3, replica: 'alice' }), 1);
  assert.equal(compareIds({ lamport: 1, replica: 'Bob' }, { lamport: 1, replica: 'alice' }), -1);
  assert.equal(compareIds({ lamport: 2, replica: 'a' }, { lamport: 10, replica: 'a' }), -1); // numbers, not strings
  assert.equal(compareIds({ lamport: 5, replica: 'x' }, { lamport: 5, replica: 'x' }), 0);
  assert.equal(MAX_LAMPORT, 2 ** 53 - 1);
});

test('typing builds a chain, and an emoji is one element', () => {
  const r = new LocalReplica('alice');
  const ops = r.insertText(0, 'H😀y');
  assert.equal(r.text(), 'H😀y');
  assert.equal(r.visibleLength, 3);
  assert.deepEqual(ops.map((op) => op.id.lamport), [1, 2, 3]);
  assert.deepEqual(ops[1].after, ops[0].id);
  assert.deepEqual(ops[2].after, ops[1].id);
  r.delete(1);
  assert.equal(r.text(), 'Hy');
});

test('insertText is all or nothing: a lone surrogate inserts nothing', () => {
  const r = new LocalReplica('alice');
  r.insertText(0, 'x');
  assert.throws(() => r.insertText(1, 'ab\uD800'), /lone surrogate/);
  assert.equal(r.text(), 'x');
  assert.equal(r.clock, 1);
});

test('an exhausted clock stops local edits cleanly', () => {
  const r = new LocalReplica('alice');
  r.apply({ type: 'insert', id: { lamport: MAX_LAMPORT, replica: 'bob' }, after: null, codePoint: 122 });
  assert.throws(() => r.insert(0, 97), /exhausted/);
  assert.throws(() => r.insertText(0, 'ab'), /Lamport values/);
  assert.equal(r.text(), 'z');
});

test('positionAfter: where a caret anchored to an element belongs', () => {
  const r = new LocalReplica('a');
  const [h, , y] = r.insertText(0, 'Hey');
  assert.equal(r.document.positionAfter(null), 0);
  assert.equal(r.document.positionAfter(h.id), 1);
  assert.equal(r.document.positionAfter(y.id), 3);
  r.delete(0); // H deleted: a caret after it now sits at 0
  assert.equal(r.document.positionAfter(h.id), 0);
  assert.equal(r.document.positionAfter({ lamport: 99, replica: 'nobody' }), null);
});

test('random local edits behave like a plain list of code points', () => {
  const alphabet = ['a', 'b', ' ', '\n', '😀', 'é'];
  for (let seed = 1; seed <= 100; seed++) {
    const random = mulberry32(seed);
    const r = new LocalReplica('r');
    const model = [];
    for (let step = 0; step < 200; step++) {
      if (model.length === 0 || random() < 0.67) {
        const index = Math.floor(random() * (model.length + 1));
        const ch = alphabet[Math.floor(random() * alphabet.length)];
        r.insert(index, ch.codePointAt(0));
        model.splice(index, 0, ch);
      } else {
        const index = Math.floor(random() * model.length);
        r.delete(index);
        model.splice(index, 1);
      }
      assert.equal(r.text(), model.join(''), 'seed ' + seed + ' step ' + step);
    }
  }
});

/** A small seeded PRNG, so failures can be replayed. */
function mulberry32(seed) {
  return function () {
    seed |= 0;
    seed = (seed + 0x6d2b79f5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
