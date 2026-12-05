-- V2: the operation log (Phase 4). Every accepted CRDT operation of a document, in commit order.
-- This log is the source of truth (D-002); a document's text is rebuilt by replaying it in seq order.
-- Never edit this file once it has run anywhere (Flyway checksums); changes go in V3__...

-- The per-document commit counter (D-029). Submitting an op runs, inside its transaction,
--   UPDATE documents SET last_seq = last_seq + 1 WHERE id = ? RETURNING last_seq
-- which locks this row until COMMIT. So a document's ops commit strictly in seq order, and a
-- rollback undoes the bump, so seqs are gapless: 1..last_seq always all exist.
-- Existing rows get 0 (no ops yet); PostgreSQL fills a constant default without rewriting the table.
ALTER TABLE documents
    ADD COLUMN last_seq bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT documents_last_seq_nonneg CHECK (last_seq >= 0);

CREATE TABLE document_ops (
    document_id    uuid        NOT NULL,

    -- Commit order within the document: 1, 2, 3, ... with no gaps (D-029). Replay and catch-up
    -- read in this order. Not a Lamport value and not arrival order.
    seq            bigint      NOT NULL,

    -- The op's ID (OpId): (lamport, replica_id). Lamport values stop at 2^53 - 1 so JavaScript
    -- numbers hold them exactly (D-026).
    lamport        bigint      NOT NULL,
    replica_id     text        NOT NULL,

    op_type        text        NOT NULL,

    -- The element the op refers to: an insert's "after", a delete's "target".
    -- NULL in both columns means HEAD (the start of the document); only inserts may use it.
    ref_lamport    bigint,
    ref_replica_id text,

    -- One Unicode scalar value per inserted element (D-023); NULL for deletes.
    code_point     integer,

    -- Server wall-clock time of the commit, for showing history to people. Never used for
    -- ordering: clocks drift, and seq already is the order.
    committed_at   timestamptz NOT NULL DEFAULT now(),

    -- Replay reads WHERE document_id = ? ORDER BY seq, and catch-up reads seq > N: both use this index.
    CONSTRAINT document_ops_pkey PRIMARY KEY (document_id, seq),

    -- An op ID exists at most once per document, for inserts and deletes alike (D-031, closes
    -- Q-019). A resent op is found through this key and answered as a duplicate.
    CONSTRAINT document_ops_op_id_unique UNIQUE (document_id, lamport, replica_id),

    CONSTRAINT document_ops_document_fk FOREIGN KEY (document_id) REFERENCES documents (id),

    -- An op's parent or target must already be a committed op of the same document (D-032), so
    -- replay in seq order never meets a missing dependency. Rows referring to HEAD have NULLs here,
    -- and PostgreSQL skips the check for them (MATCH SIMPLE). Limit: this cannot tell an insert
    -- from a delete; the engine rejects a delete whose target is not an inserted element.
    CONSTRAINT document_ops_ref_fk FOREIGN KEY (document_id, ref_lamport, ref_replica_id)
        REFERENCES document_ops (document_id, lamport, replica_id),

    -- The same rules the Java constructors enforce, as a last line of defense.
    CONSTRAINT document_ops_seq_positive      CHECK (seq >= 1),
    CONSTRAINT document_ops_lamport_range     CHECK (lamport BETWEEN 1 AND 9007199254740991),
    CONSTRAINT document_ops_replica_id_format CHECK (replica_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT document_ops_op_type_valid     CHECK (op_type IN ('insert', 'delete')),
    CONSTRAINT document_ops_ref_complete      CHECK ((ref_lamport IS NULL) = (ref_replica_id IS NULL)),
    -- I2 for inserts, and the matching rule for deletes: an op is newer than what it refers to.
    CONSTRAINT document_ops_newer_than_ref    CHECK (ref_lamport IS NULL OR lamport > ref_lamport),
    CONSTRAINT document_ops_delete_shape      CHECK (op_type <> 'delete'
                                                     OR (ref_lamport IS NOT NULL AND code_point IS NULL)),
    -- 55296..57343 (U+D800..U+DFFF) are UTF-16 surrogates, which are not characters.
    -- "IS NOT NULL" is required: a CHECK passes when its expression is NULL (unknown), and
    -- NULL BETWEEN 0 AND 1114111 is NULL, so without it an insert with no character would pass.
    CONSTRAINT document_ops_insert_shape      CHECK (op_type <> 'insert'
                                                     OR (code_point IS NOT NULL
                                                         AND code_point BETWEEN 0 AND 1114111
                                                         AND code_point NOT BETWEEN 55296 AND 57343))
);
