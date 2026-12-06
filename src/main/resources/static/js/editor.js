// The textarea: turns what the user did into CRDT ops (D-051) and shows remote changes without
// moving the user's caret (D-052).
//
// Positions: a textarea counts UTF-16 code units, the CRDT counts code points ("😀" is 2 units,
// 1 element). Every position crosses that boundary through the two helpers below.

/** Code-point position of a UTF-16 offset in `text`. */
export function codePointIndex(text, utf16Offset) {
  return Array.from(text.slice(0, utf16Offset)).length;
}

/** UTF-16 offset of a code-point position in `text`. */
export function utf16Offset(text, codePointPosition) {
  let offset = 0;
  let seen = 0;
  for (const ch of text) {
    if (seen === codePointPosition) {
      break;
    }
    offset += ch.length;
    seen++;
  }
  return offset;
}

/**
 * What changed between two texts, in code points: delete `deleteCount` characters at `index`, then
 * insert `insert` there. Common prefix and suffix are kept. One rule covers typing, backspace,
 * paste over a selection, cut, and undo.
 */
export function diffCodePoints(oldText, newText) {
  const a = Array.from(oldText);
  const b = Array.from(newText);
  let prefix = 0;
  while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
    prefix++;
  }
  let suffix = 0;
  while (suffix < a.length - prefix && suffix < b.length - prefix
    && a[a.length - 1 - suffix] === b[b.length - 1 - suffix]) {
    suffix++;
  }
  return {
    index: prefix,
    deleteCount: a.length - prefix - suffix,
    insert: b.slice(prefix, b.length - suffix).join(''),
  };
}

/**
 * Binds a <textarea> to a LocalReplica and a DocSync. The textarea shows the replica's text; the
 * user's edits become ops (applied to the replica at once, then handed to sync); remote changes
 * re-render the text with the selection anchored to elements, not offsets.
 */
export class TextareaEditor {
  #textarea;
  #replica;
  #sync = null;
  #shown = '';               // the text the textarea showed after our last render or diff
  #composing = false;
  #anchors = null;           // selection anchors captured in beforeChange()

  constructor(textarea, replica) {
    this.#textarea = textarea;
    this.#replica = replica;
    textarea.value = '';
    textarea.addEventListener('input', (event) => {
      if (!event.isComposing && !this.#composing) {
        this.#onUserEdit();
      }
    });
    // IME: while composing, the textarea holds provisional text. Hold remote changes so the
    // composition is not overwritten, and diff once it is committed.
    textarea.addEventListener('compositionstart', () => {
      this.#composing = true;
      this.#sync?.pause();
    });
    textarea.addEventListener('compositionend', () => {
      this.#composing = false;
      this.#onUserEdit();
      this.#sync?.resume();
    });
  }

  /** Connects the DocSync that receives local ops (set after both exist). */
  attach(sync) {
    this.#sync = sync;
  }

  /** The user changed the textarea: diff against what it showed, make ops, send them. */
  #onUserEdit() {
    const newText = this.#textarea.value;
    const change = diffCodePoints(this.#shown, newText);
    const ops = [];
    for (let k = 0; k < change.deleteCount; k++) {
      ops.push(this.#replica.delete(change.index));
    }
    if (change.insert.length > 0) {
      ops.push(...this.#replica.insertText(change.index, change.insert));
    }
    this.#shown = newText;
    if (ops.length > 0) {
      this.#sync.localEdit(ops);
    }
  }

  /**
   * Before remote ops are applied: remember each selection end as the element to its left (HEAD
   * when at the start). Elements keep their identity whatever happens around them.
   */
  beforeChange() {
    const text = this.#shown;
    const doc = this.#replica.document;
    const anchorFor = (offset) => {
      const position = codePointIndex(text, offset);
      return position === 0 ? null : doc.visibleIdAt(position - 1);
    };
    this.#anchors = {
      start: anchorFor(this.#textarea.selectionStart),
      end: anchorFor(this.#textarea.selectionEnd),
      fallbackStart: this.#textarea.selectionStart,
      fallbackEnd: this.#textarea.selectionEnd,
    };
  }

  /** After remote ops: show the new text and put the selection back right after its anchors. */
  afterChange() {
    const text = this.#replica.text();
    if (text === this.#shown) {
      this.#anchors = null;
      return;                 // e.g. only our own ops came back
    }
    const doc = this.#replica.document;
    const place = (anchor, fallback) => {
      const position = doc.positionAfter(anchor);
      if (position === null) {
        return Math.min(fallback, text.length); // anchor unknown (cannot happen; defensive)
      }
      return utf16Offset(text, position);
    };
    const anchors = this.#anchors;
    this.#textarea.value = text;
    this.#shown = text;
    if (anchors !== null && document.activeElement === this.#textarea) {
      this.#textarea.setSelectionRange(place(anchors.start, anchors.fallbackStart), place(anchors.end, anchors.fallbackEnd));
    }
    this.#anchors = null;
  }
}
