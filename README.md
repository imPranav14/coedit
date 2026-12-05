# collab-editor

A real-time collaborative plain-text editor built with Spring Boot: a sequence CRDT, an event-sourced operation log in PostgreSQL, and Redis for presence and syncing between instances.

**Status: Phase 4 of 10 (event-sourced persistence).**
- You can create, fetch, list and rename documents through a REST API backed by PostgreSQL.
- A document's edits are CRDT operations (an RGA sequence CRDT; spec in `docs/CRDT.md`). The server stores each accepted operation in an append-only log in PostgreSQL, with a gapless per-document sequence number, and rebuilds the document by replaying that log, for example after a restart (`docs/PERSISTENCE.md`).
- Not yet: editing over the network (operations are submitted through a Java service, used by the tests), real-time sync, presence, or more than one server instance.

## Prerequisites

| Tool | Version | Check |
|---|---|---|
| JDK | 25 | `java -version` |
| Docker Desktop, with Compose v2 | Docker 27+, Compose 2.31+ | `docker compose version` |

Docker must be **running** both to run the app (its PostgreSQL runs in Compose) and to run the tests (they start their own PostgreSQL).

You don't need Maven installed. `./mvnw` downloads the pinned Maven version (3.10.2) on first use.

## Build and test

```sh
./mvnw verify
```

This compiles the code, runs the tests and packages `target/collab-editor-0.0.1-SNAPSHOT.jar`.

The tests use [Testcontainers](https://testcontainers.com/) to start a throwaway `postgres:18.7-alpine` container. They don't touch the Compose database. The first run downloads the image.

The CRDT engine's tests are plain JUnit and don't need Docker. To run only them:

```sh
./mvnw test -Dtest='io.github.impranav14.collab.crdt.**'
```

One test measures how long it takes to rebuild a document from 10k and 100k logged operations. It is skipped in normal builds; run it with:

```sh
./mvnw test -Dtest=ReplayMeasurementTests -Dreplay.measure=true
```

Every build prints two `HTTP Status: 401` warnings from third-party Maven repositories listed in Flyway's own POM. They are harmless: all dependencies come from Maven Central.

## Run the app

Start PostgreSQL first. The app refuses to start without it.

```sh
docker compose up -d --wait
./mvnw spring-boot:run          # or: java -jar target/collab-editor-0.0.1-SNAPSHOT.jar
curl http://localhost:8080/actuator/health
# {"groups":["liveness","readiness"],"status":"UP"}
```

On startup, Flyway applies any new migrations from `src/main/resources/db/migration` (see [Database](#database)).

To run on another port, for example a second instance:

```sh
SERVER_PORT=8081 ./mvnw spring-boot:run
```

Only the `health` Actuator endpoint is exposed over HTTP. Other endpoints, such as `/actuator/env`, return 404 on purpose.

## API

All bodies are JSON. Timestamps are ISO-8601 in UTC.

| Method and path | Body | Success | Errors |
|---|---|---|---|
| `POST /api/documents` | `{"title": "..."}` | `201` with a `Location` header and the document | `400` |
| `GET /api/documents/{id}` | | `200`, the document | `404` unknown id, `400` malformed id |
| `GET /api/documents?limit=N` | | `200`, newest first; `limit` 1–100, default 20 | `400` |
| `PATCH /api/documents/{id}` | `{"title": "...", "version": N}` | `200`, the renamed document | `404`, `409` stale version, `400` |

**Titles:** 1 to 200 characters, not blank, no control characters (such as tab, newline or NUL). The length is counted in UTF-16 code units, so an emoji such as 😀 counts as 2.

### Examples

These are real responses from a local run. Your ids and timestamps will differ.

```sh
curl -s -X POST localhost:8080/api/documents -H 'Content-Type: application/json' -d '{"title":"Design notes"}'
# {"id":"01a22192-6601-76eb-a68a-a98e78a254f2","title":"Design notes","version":0,"createdAt":"2026-11-28T09:52:52.224097Z","updatedAt":"2026-11-28T09:52:52.224097Z"}
```

In the commands below, replace `<id>` with the `id` from your response.

```sh
curl -s localhost:8080/api/documents/<id>
curl -s 'localhost:8080/api/documents?limit=5'
```

**Renaming uses optimistic locking.** Send the `version` you last saw. The rename succeeds only if the document still has that version, and the response carries the new version:

```sh
curl -s -X PATCH localhost:8080/api/documents/<id> -H 'Content-Type: application/json' -d '{"title":"Design notes v2","version":0}'
# {"id":"01a22192-...","title":"Design notes v2","version":1,"createdAt":"2026-11-28T09:52:52.224097Z","updatedAt":"2026-11-28T09:52:52.404587Z"}
```

If someone else renamed the document since you read it, you get `409 Conflict` with the current version. Re-read the document, then decide whether to retry:

```sh
curl -s -X PATCH localhost:8080/api/documents/<id> -H 'Content-Type: application/json' -d '{"title":"Draft","version":0}'
# {"detail":"Document 01a22192-... is at version 1, not 0","instance":"/api/documents/01a22192-...","status":409,"title":"Stale document version","expectedVersion":0,"currentVersion":1}
```

### Errors

Errors use the standard [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) "problem details" format, with content type `application/problem+json`. A `400` caused by invalid input lists each failing field:

```json
{"detail":"The request has invalid fields.","instance":"/api/documents","status":400,"title":"Bad Request","errors":[{"field":"limit","message":"must be less than or equal to 100"}]}
```

A `500` says only "An unexpected error occurred." The details are written to the server log, never to the response.

## Database

- **Schema:** managed by [Flyway](https://documentation.red-gate.com/flyway). Migrations live in `src/main/resources/db/migration` and are named `V<n>__<description>.sql`. At startup Flyway runs the ones it hasn't recorded yet, in order. It records each one in the `flyway_schema_history` table.
- **Never edit a migration that has already run.** Flyway stores each file's checksum, and an edited file makes startup fail with `Migration checksum mismatch`. Change the schema with a new `V<n+1>__...` file instead.
- **Current schema:**
  - `documents` (V1, plus `last_seq` from V2). Ids are UUIDv7, generated by PostgreSQL 18's `uuidv7()`. Constraints enforce the title rules even if a bug bypasses the API's validation.
  - `document_ops` (V2): the append-only operation log, one row per accepted edit, numbered by `seq`. Constraints reject malformed, duplicate or dangling operations. Details in `docs/PERSISTENCE.md`.
- **Don't `DELETE FROM document_ops` on a large log.** Its self-referencing foreign key makes deletes quadratic (no index on the referencing columns). The app never deletes operations; to clear a local database, use `TRUNCATE document_ops, documents`.

To look inside:

```sh
docker compose exec postgres psql -h localhost -U collab -d collab -c '\d documents'
docker compose exec postgres psql -h localhost -U collab -d collab -c '\d document_ops'
```

## Local infrastructure (Postgres and Redis)

```sh
docker compose up -d --wait     # start both services; returns once both are healthy
docker compose ps               # status
docker compose stop             # stop the containers, keep the data
docker compose down             # remove the containers, keep the data
```

⚠️ `docker compose down -v` also **deletes the Postgres data volume**. Use it only when you want a clean database.

The app doesn't use Redis yet; Redis arrives in Phase 6. To inspect the services:

```sh
docker compose exec postgres psql -h localhost -U collab -d collab
docker compose exec redis redis-cli
```

Redis runs with persistence turned off on purpose. It holds only temporary data, so a restart starts empty.

## Ports

| Service | Address | Override with |
|---|---|---|
| App | `localhost:8080` | `SERVER_PORT` |
| Postgres | `127.0.0.1:5434` (5432 inside the container) | `POSTGRES_HOST_PORT` |
| Redis | `127.0.0.1:6379` | — |

Postgres and Redis are bound to `127.0.0.1`, so other machines on your network can't reach them.

## Configuration

- **App:** defaults are in `src/main/resources/application.properties`. Environment variables override them; for example, `SERVER_PORT` overrides `server.port`.
- **Database connection:** the app reads the same variables as Compose: `POSTGRES_HOST_PORT`, `POSTGRES_DB`, `POSTGRES_USER` and `POSTGRES_PASSWORD`. The defaults match `compose.yaml`.
- **Containers:** `compose.yaml` reads an optional `.env` file (git-ignored) with the same four variables.
- **Secrets:** the built-in defaults are **for local development only**. Don't put real secrets in this repository.

Compose reads `.env` automatically, but the app doesn't. If you change a value there, also export it in the shell that starts the app.

## Troubleshooting

- **`Connection to localhost:5434 refused` at startup**: Postgres isn't running. Run `docker compose up -d --wait`.
- **`Could not find a valid Docker environment` in tests**: Docker Desktop isn't running, or is still starting. Wait until `docker info` succeeds.
- **`Migration checksum mismatch`**: a migration that already ran was edited. Restore the original file and put the change in a new migration.
- **`Port 8080 was already in use`**: start the app with another port, e.g. `SERVER_PORT=8081`.
- **`bind: address already in use` for Postgres**: another Postgres probably holds the port. Set `POSTGRES_HOST_PORT` in `.env`, and export it for the app too. To see what holds a port, use `netstat -anv -p tcp | grep '\.5434 '`. Plain `lsof` without `sudo` misses processes owned by other users.
- **Containers from another project get "Recreated"**: two Compose projects share a name. This project's name is set in `compose.yaml` (`name: collab-editor-v2`) and must be unique on the machine.
