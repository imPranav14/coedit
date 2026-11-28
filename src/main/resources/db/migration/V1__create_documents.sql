-- V1: document metadata (Phase 2). Content arrives with the operation log in Phase 4.
-- Never edit this file once it has run anywhere: Flyway stores its checksum, and a changed
-- file makes startup fail. Schema changes go in a new V2__... file.

CREATE TABLE documents (
    -- UUIDv7 (D-016): time-ordered, so new rows land at the end of the primary-key index,
    -- but not guessable like 1, 2, 3. uuidv7() is built into PostgreSQL 18.
    id          uuid        PRIMARY KEY DEFAULT uuidv7(),

    title       text        NOT NULL,

    -- Optimistic locking (D-017): every rename does version = version + 1.
    version     bigint      NOT NULL DEFAULT 0,

    -- timestamptz stores an absolute instant (UTC internally), not a wall-clock reading.
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),

    -- The last line of defense behind the DTO validation (D-020). Named, so an error mentions it.
    -- Mirrors @NotBlank + @Size(max = 200) on the *untrimmed* title: btrim(title) <> '' rejects
    -- all-space titles, char_length(title) <= 200 limits the stored length.
    CONSTRAINT documents_title_not_blank CHECK (btrim(title) <> ''),
    CONSTRAINT documents_title_max_len   CHECK (char_length(title) <= 200),
    CONSTRAINT documents_version_nonneg  CHECK (version >= 0)
);
