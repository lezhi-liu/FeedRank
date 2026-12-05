# AGENTS.md: working on FeedRank

FeedRank is the backend for a TikTok-style short-video feed recommender. It is a solo project; the focus is SDE engineering, with MMoE as a swappable ranking component. Work proceeds in **vertical slices** (design doc §8.4). Each slice ends with something that runs, real tests and a written record.

## Start here (every session)

1. `docs/STATUS.md`: what is done, standing decisions, the next item. **Resume from here.**
2. `docs/FeedRank Short-Video Feed Recommender · Design Doc v0.2.md`: architecture, APIs, tables, slice plan. It is the source of truth for direction.
3. The slice records for the area you touch: `docs/data_audit.md` (generated; do not hand-edit §1–7), `docs/slice1_video_api.md`, `docs/slice1_popular_feed.md`, `docs/slice1_session_paging.md`, `docs/slice1_compose_ci.md`.
4. `README.md` (quick start, tests) and `docs/operations.md` (full setup, real-data import, queries, config, reset): the exact commands.

If the code and a doc disagree, trust the code, then fix the doc. If a request conflicts with the design doc's direction (stack, scope, data rules), ask before acting. Decide routine details yourself and record them (see "Recording work").

## Layout

| Path | What |
|---|---|
| `feed-api/` | Java 21, Spring Boot 4.1.x, Maven wrapper (`./mvnw`, Maven not required). Package-by-feature under `com.feedrank.feedapi`: `video/`, `feed/` (+ `feed/session/`: cursor, Redis store), `user/` (demo-token auth), `artifact/`, `common/error/`, `common/web/` |
| `feed-api/src/main/resources/db/migration/` | Flyway migrations `V<n>__<desc>.sql` (V1 videos, V2 artifact_versions + popular_videos, V3 users); Redis Lua scripts in `resources/redis/` |
| `offline/` | Python 3.12 offline jobs (download, audit, imports, artifact builds); `offline/tests/` pytest |
| `offline/config/time_split.toml` | T0 cutoff shared by all offline artifacts |
| `data/raw/` | Raw KuaiRand-Pure (read-only, git-ignored) |
| `data/artifacts/<kind>/<version>/` | Generated immutable artifacts (git-ignored, rebuildable) |
| `docker-compose.yml` | PostgreSQL 17.6 on host port **5434** (5432/5433 are taken on this machine); Redis 7.4.10 on host port **6380** (sessions only, not persisted); feed-api (`feed-api/Dockerfile`) on **8080** |
| `ci/`, `.github/workflows/ci.yml` | CI: Java tests (no skips allowed), pytest with `FEEDRANK_REQUIRE_DB=1`, compose smoke test on an isolated stack |
| `offline/tests/fixtures/kuairand_mini/` | Synthetic KuaiRand-shaped fixture for CI (no raw data in CI) |

## Commands

```bash
docker compose up -d --wait                          # local PostgreSQL + Redis + feed-api (image built on first run)
docker compose up -d --wait postgres redis           # infra only (when running feed-api with ./mvnw)
cd feed-api && ./mvnw test                           # all Java tests (Testcontainers PostgreSQL + Redis; needs Docker only)
cd feed-api && ./mvnw spring-boot:run                # API on :8080, applies Flyway migrations
.venv/bin/python -I -m pytest offline/tests          # Python tests (DB tests use a throwaway DB on :5434)
bash ci/compose_smoke.sh                             # compose stack end to end on the fixture (isolated project/ports/volume)
.venv/bin/python -I offline/<script>.py --help       # always run Python with the venv and -I
```

Python deps: add to `requirements.txt` and pin in `requirements.lock.txt` (install with `uv pip install --python .venv/bin/python -r requirements.lock.txt`).

## Non-negotiable data rules

- **Raw data is read-only.** Never modify, move or "clean" files in `data/raw/`. Scripts verify checksums before and after reading.
- **Time split:** offline artifacts use only standard-exposure rows with `time_ms < T0`. T0 comes from `offline/config/time_split.toml` (currently `dev-baseline`, 2022-04-22T00:00:00+08:00, **not** the final eval split). Compare on `time_ms`; never on `date` or on log file names. Record the cutoff in the artifact metadata.
- **The random-exposure log** (`is_rand = 1`) is not used for training or popularity; it is reserved for evaluation.
- **No silent cleaning.** Invalid input aborts with line-level errors; it is never skipped. Duplicates and blanks are kept, and their counts are reported.
- **Labels:** use the provided `long_view` / `is_like` as-is; do not recompute them. Current-impression outcomes are labels, never features.

## Engineering conventions

- **Schema:** Flyway owns it; Hibernate uses `ddl-auto=validate`. **Never edit an applied migration**; add a new `V<n+1>__…sql` with column comments. Entities must match the migration exactly.
- **Ownership:** offline importers write catalog/artifact tables but **never** `videos.status` (platform-owned display state). The API is read-only on the catalog.
- **Imports:** validate everything first; then write in one transaction (COPY into a staging/new version, check, commit). They are idempotent: re-running with the same input changes nothing. A failure must leave no half-applied state.
- **Artifacts:** immutable, content-addressed version dirs; register in `artifact_versions` as inactive, then flip `active` in the same transaction (one active per kind). Never overwrite a version; keep old versions for rollback.
- **API:**
  - JSON is snake_case.
  - Every error goes through `GlobalExceptionHandler` as `{code, message, status, path, timestamp}`. Add codes to the `ErrorCode` enum.
  - Every response carries `X-Request-Id` (`RequestIdFilter`).
  - Validate inputs strictly: bind numeric params as `String` + `@Pattern`, because `Long`/`Integer` binding accepts hex/octal/`+`.
  - Only `ACTIVE` videos are ever served; hidden = not found.
  - `/v1/feed` needs `Authorization: Bearer <demo token>` (`DemoAuthInterceptor`); get tokens with `offline/create_demo_users.py`.
  - Reuse `VideoResponse` for video items.
- **Honest responses:** never return placeholder `model_version`, cursors, session or impression ids, or `degraded` flags for features that don't exist yet. Don't claim personalization before it exists. If required data is missing, return an explicit error, never a silent substitute.
- **Queries:** no N+1. A page is a fixed number of statements; tests assert it with Hibernate statistics where relevant. Check hot queries with `EXPLAIN ANALYZE` on real data.
- **Style:** match the surrounding code: constructor injection, records for DTOs, short Javadoc explaining *why*, Python with type hints, argparse, and a module docstring with usage.
- **Scope:** do only the requested slice. Kafka/outbox, events, ItemCF, gRPC ranker and MMoE are planned for later slices; don't add them early. Redis holds only disposable state (sessions now); PostgreSQL stays the source of truth.

## Testing and verification

- Integration tests run against **real PostgreSQL and Redis**: Testcontainers (`TestcontainersConfiguration` `postgres:17.6`, `RedisContainerConfiguration` `redis:7.4.10-alpine`) in Java; a throwaway database on the compose server for Python DB tests. Do not mock the database.
- Java API tests use real HTTP (JDK `HttpClient`, random port) and check the unified error shape.
- New behaviour needs tests for: validation edges, ordering/determinism, filtering, empty/not-ready states, idempotent re-runs, rollback on failure, and leakage (no data at or after T0).
- CI must not depend on `data/raw/`: use `offline/tests/fixtures/kuairand_mini/` (or tmp-path fixtures). DB tests skip locally when PostgreSQL is down but fail under `FEEDRANK_REQUIRE_DB=1` (CI); keep new DB tests on the `conftest.db_unreachable` helper.
- Before finishing, run **both** full suites (existing tests must still pass). Then start the service and exercise the endpoint with real data via `curl`.
- Report only what actually ran. Give the real counts and say what was skipped.

## Recording work

- Each increment gets a short `docs/slice<N>_<topic>.md` covering data scope, rules, tables, API contract, decisions not fixed by the design doc (with reasons), tests and follow-ups.
- Update `docs/STATUS.md` (done / standing decisions / next / open questions) and `README.md` (commands, curl examples) in the same change.
- Do not edit the design doc unless asked; record deviations and proposals in the slice doc and STATUS.

## Environment notes

- Git repo, public on GitHub at `lezhi-liu/FeedRank` (`main`); CI runs on every push. Never commit raw data, `data/artifacts/`, `.venv/`, `feed-api/target/` or credentials (see `.gitignore`). The local DB credentials `feedrank/feedrank` are dev-only defaults.
- The shell is zsh: an unquoted `$VAR` holding a command is **not** word-split. Use a shell function instead.
- A feed-api may be running on :8080, either the compose container `feedrank-feed-api` (rebuild with `docker compose up -d --wait --build`) or an older `./mvnw` process. Check with `lsof -iTCP:8080 -sTCP:LISTEN` / `docker compose ps` before assuming the code there is current. Don't kill processes you didn't start; use another port (`FEEDRANK_API_PORT=8081`) for verification.
- Other unrelated Docker containers run on this machine (one has its own Redis); only touch `feedrank-postgres`, `feedrank-redis`, `feedrank-feed-api` and the `feedrank-smoke-*` containers of `ci/compose_smoke.sh`. Never run `docker compose down -v` on the main project without being asked: it deletes the imported data.
