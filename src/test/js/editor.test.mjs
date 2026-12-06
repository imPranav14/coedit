// The pure parts of static/js/editor.js: textarea diffing (D-051) and UTF-16 <-> code-point offsets.
// The TextareaEditor class itself needs a browser DOM and is checked by hand (see journal).
// Run: node --test 'src/test/js/*.test.mjs'

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { diffCodePoints, codePointIndex, utf16Offset } from '../../main/resources/static/js/editor.js';
import { LocalReplica } from '../../main/resources/static/js/rga.js';

test('typing, deleting and replacing a selection', () => {
  assert.deepEqual(diffCodePoints('Hllo', 'Hello'), { index: 1, deleteCount: 0, insert: 'e' });
  assert.deepEqual(diffCodePoints('Hello', 'Helo'), { index: 3, deleteCount: 1, insert: '' });
  assert.deepEqual(diffCodePoints('Hello world', 'Hello there'), { index: 6, deleteCount: 5, insert: 'there' });
  assert.deepEqual(diffCodePoints('', 'pasted text'), { index: 0, deleteCount: 0, insert: 'pasted text' });
  assert.deepEqual(diffCodePoints('same', 'same'), { index: 4, deleteCount: 0, insert: '' });
});

test('an emoji is one code point, never split', () => {
  assert.deepEqual(diffCodePoints('a😀b', 'ab'), { index: 1, deleteCount: 1, insert: '' });
  // Two emoji sharing their first UTF-16 unit (both start with \uD83D) differ as whole code points.
  assert.deepEqual(diffCodePoints('x😀', 'x😁'), { index: 1, deleteCount: 1, insert: '😁' });
});

test('repeated characters: prefix and suffix never overlap', () => {
  assert.deepEqual(diffCodePoints('aaa', 'aaaa'), { index: 3, deleteCount: 0, insert: 'a' });
  assert.deepEqual(diffCodePoints('aaaa', 'aa'), { index: 2, deleteCount: 2, insert: '' });
});

test('offsets: code points vs UTF-16 units', () => {
  const text = 'a😀b';
  assert.equal(text.length, 4);
  assert.equal(codePointIndex(text, 3), 2);  // after the emoji
  assert.equal(utf16Offset(text, 2), 3);
  assert.equal(utf16Offset(text, 3), 4);
  assert.equal(utf16Offset(text, 0), 0);
});

test('applying the diff to the old text always gives the new text (random strings, with emoji)', () => {
  const alphabet = ['a', 'b', ' ', '😀', '😁', 'é'];
  let seed = 7;
  const random = () => {
    seed = (seed * 1103515245 + 12345) % 2147483648;
    return seed / 2147483648;
  };
  const randomText = () => Array.from({ length: Math.floor(random() * 12) }, () => alphabet[Math.floor(random() * alphabet.length)]).join('');
  for (let i = 0; i < 2000; i++) {
    const before = randomText();
    const after = randomText();
    const change = diffCodePoints(before, after);
    // Do what TextareaEditor does: deletes at index, then insertText at index, on a replica.
    const replica = new LocalReplica('r');
    replica.insertText(0, before);
    for (let k = 0; k < change.deleteCount; k++) {
      replica.delete(change.index);
    }
    replica.insertText(change.index, change.insert);
    assert.equal(replica.text(), after, JSON.stringify({ before, after, change }));
  }
});
