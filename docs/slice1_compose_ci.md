# Slice 1 (part 4): feed-api in Docker Compose, GitHub Actions CI

Scope: the last Slice 1 items in design doc §8.4: a one-command local stack (PostgreSQL + Redis + feed-api) and CI that runs the existing Java and Python tests. **No API, schema or behaviour change.** Out of scope: image publishing, health/metrics endpoints (monitoring comes later), Kubernetes (Slice 4), anything from Slice 2. How to run everything is in the root [README](../README.md).

## 1. feed-api image (`feed-api/Dockerfile`)

- Multi-stage build. `eclipse-temurin:21.0.13.1_2-jdk-noble` builds with `./mvnw -DskipTests package`; the runtime is `eclipse-temurin:21.0.13.1_2-jre-noble`. Both images are pinned, like the Postgres and Redis images.
- The tests are not run in the image build: they need Docker (Testcontainers). They run in CI and with `./mvnw test`.
- Dependencies are resolved before the sources are copied, with a BuildKit cache mount for `~/.m2`. The jar is extracted into Spring Boot layers (`-Djarmode=tools extract --layers --launcher`), so a code change rebuilds only the application layer.
- The app runs as the non-root system user `feedrank`. `feed-api/.dockerignore` keeps `target/` out of the build context.

## 2. Compose (`docker-compose.yml`)

- New service `feed-api` (`container_name: feedrank-feed-api`, image `feedrank-feed-api:local`, built from `./feed-api`).
- Inside the compose network it uses `postgres:5432` and `redis:6379`; the host ports 5434 and 6380 are unchanged for the offline jobs and tests. The host port is `${FEEDRANK_API_PORT:-8080}`.
- `depends_on` both with `service_healthy`. PostgreSQL must be up because Flyway migrates on startup. Redis is not strictly needed (feed-api degrades without it), but waiting gives a clean start.
- Healthcheck: `GET /v1/feed` without a token must answer 401. This shows Tomcat, the filters and the auth interceptor are serving, without touching PostgreSQL or Redis. There is no health endpoint yet. `start_period` is 60 s.
- **The `postgres` and `redis` definitions and the `feedrank-pgdata` volume are unchanged.** The existing containers were not recreated by `up`, and the volume `feedrank_feedrank-pgdata` keeps its name and data.

Three situations, documented in the README:

| Situation | Command | What happens |
|---|---|---|
| First start (empty volume) | `docker compose up -d --wait` | Image built, Flyway V1–V3 applied. Before imports: `/v1/videos/{id}` 404, `/v1/feed` 503 `POPULAR_LIST_NOT_LOADED` |
| Import data | offline jobs on the host against :5434 | Idempotent; no feed-api restart needed (the next request reads the active list) |
| Daily start/stop | `docker compose up -d --wait` / `down` (`--build` after code changes) | Volume kept; Redis sessions lost (cursors 410), by design |

## 3. CI (`.github/workflows/ci.yml`)

Three jobs run on every push and pull request (`ubuntu-24.04`), and none of them needs `data/raw/`:

| Job | Steps | Why it cannot pass by skipping |
|---|---|---|
| `java` | `./mvnw -B -ntp test` (Testcontainers on the runner's Docker) | `ci/check_surefire.py` fails the job if the surefire reports show 0 tests or any skipped test |
| `python` | `docker compose up -d --wait postgres`, then `pytest offline/tests -rs` with `FEEDRANK_REQUIRE_DB=1` | an unreachable DB **fails** the DB tests instead of skipping them; a missing `psycopg` fails at startup |
| `compose-smoke` | `bash ci/compose_smoke.sh` | each check is an explicit assertion; a failure prints the feed-api logs |

**DB tests skip locally but fail in CI.** `offline/tests/conftest.py` adds `db_unreachable(dsn, error)`, which both DB test modules now call instead of `pytest.skip`. Without `FEEDRANK_REQUIRE_DB=1` it skips, as before; with it, it calls `pytest.fail`. It also imports `psycopg` at configure time, so `importorskip("psycopg")` cannot turn into skips. The one test that reads the real `user_features_pure.csv` still skips in CI. It reads raw data, not the DB, and `-rs` prints the reason.

## 4. Fixture: `offline/tests/fixtures/kuairand_mini/`

- A synthetic dataset with the KuaiRand-Pure file names, headers and value formats (pandas-style floats, a quoted multi-tag field, blank optional fields). No values are copied from the dataset.
- 12 videos, 3 users, 15 standard-log rows before T0 and 8 at or after it:
  - the first post-T0 row falls exactly at T0 and the last pre-T0 row one second before it;
  - one row is a fully identical duplicate;
  - video 11 has long views only after T0.
- With the repo T0, the expected popular list is `3, 7, 1, 5, 9`, with scores `4, 3, 2, 2, 1`. Its README lists every expectation.
- `offline/tests/test_mini_fixture.py` (3 tests, no DB) validates the video CSV (blanks kept), builds the popular list (leakage, duplicate count, last row at T0 − 1 s, inputs unchanged) and reads the user ids.

## 5. Compose smoke test (`ci/compose_smoke.sh`)

It runs an **isolated** copy of the stack: `docker compose -p feedrank-smoke -f docker-compose.yml -f ci/compose.isolated.yml`. The override gives its own container names and host ports 15434/16380/18080, using `!override` to replace the port lists, and the project name gives it its own volume. So it is safe to run on a developer machine: the main `feedrank-*` containers and data are never touched. It removes its stack and volume at the end (`KEEP=1` keeps them).

1. **First start** from an empty volume (`up --build --wait`): Flyway at V3, video 404, feed 401 without a token.
2. **Imports** of the fixture:
   - demo users 0 and 1, then feed 503 before the popular import;
   - `import_videos` twice (`inserted=12`, then `unchanged=12`);
   - `build_popular` into a temp dir, so `data/artifacts/` is not touched;
   - `import_popular` twice (`inserted`, then `unchanged`).
3. **Feed:**
   - video 4 has `duration_ms`/`music_type` null and `tags` `[]`;
   - pages of 2: `[3,7]`, `[1,5]`, then `[9]` with `next_cursor: null`, and video 11 (after T0) never appears;
   - a retry with another `limit` returns the same page;
   - the other user's cursor gets 403.
4. **Daily restart** (`down` without `-v`, then `up`):
   - 12 videos and the same active version are still there;
   - the old cursor gets 410, because Redis is not persisted;
   - the token still works and page 1 is the same.

## 6. Decisions not fixed by the design doc

| Decision | Choice | Reason |
|---|---|---|
| feed-api starts by default with `docker compose up` | yes (no profile) | design §1/§3 asks for one-command startup; `docker compose up -d --wait postgres redis` is the infra-only form for `./mvnw` |
| Healthcheck | 401 on unauthenticated `/v1/feed` | no health endpoint yet; adding Actuator now would pull monitoring forward |
| Offline jobs | run on the host, not in a container | they need `data/raw/` and the venv; the API image stays small. A job image can come with Kafka/consumers |
| Imports before or after API start | after: feed-api creates the schema | Flyway owns the schema; the importers already refuse to run without the tables |
| Smoke isolation | separate compose project + override file | `container_name`s are fixed in the main file (docs and habits rely on `feedrank-postgres`); renaming would recreate the user's containers |
| Base images | Temurin 21.0.13.1 noble, pinned | reproducible builds; same JDK major as the project |
| CI runner / actions | `ubuntu-24.04`; `actions/checkout@v5`, `actions/setup-java@v5`, `astral-sh/setup-uv@v7` | Docker is preinstalled (Testcontainers, compose); uv matches the README setup |
| Raw-data test in CI | skips with a reason | the raw data is not distributable in the repo; the fixture covers the same code paths |

## 7. Verification (2026-12-05, local macOS, Docker Compose v5.0.1)

- `./mvnw -B -ntp test`: **111 tests, 0 failures, 0 skipped**; `ci/check_surefire.py` passed.
- `FEEDRANK_REQUIRE_DB=1 pytest offline/tests -rs`: **53 passed** (repo with raw data).
- Clean copy without `data/`, `.venv` or `target/`, with a fresh uv venv: **52 passed, 1 skipped** (the raw `user_features_pure.csv` test), the same as the CI `python` job.
- With an unreachable DSN: `FEEDRANK_REQUIRE_DB=1` gave **14 errors** (exit ≠ 0); without it, 14 skipped.
- `bash ci/compose_smoke.sh`: passed, from the repo and from the clean copy. No `feedrank-smoke` containers or volumes remained.
- Real data on the main stack:
  - `docker compose up -d --wait` built the image and started feed-api in about 3 s. `postgres` and `redis` were not recreated.
  - With the existing volume (7,583 videos, 6,727 popular entries), page 1 was `3310, 2303, 6921, 1868, 4636`, the same as part 3's record, and the page 2 retry was identical.
  - After `docker compose down` and `up`, the counts and the active version were unchanged.
  - Demo user 2 was created for this check, and its token was later rotated.
- **GitHub Actions** ([lezhi-liu/FeedRank](https://github.com/lezhi-liu/FeedRank), first run [47503424514](https://github.com/lezhi-liu/FeedRank/actions/runs/47503424514), all 3 jobs green):
  - `java`: 111 tests, 0 skipped; the surefire check passed.
  - `python`: 52 passed, 1 skipped (the raw-data test, as expected).
  - `compose-smoke`: all four steps passed.
  - The run warned that `setup-uv@v6` targets Node.js 20, so it was bumped to `@v7` (Node.js 24).

## 8. Follow-ups

- Optional: publish the feed-api image from CI (e.g. GHCR) when there is a deploy target (Slice 4).
- A health endpoint (Actuator) with the monitoring work; then switch the compose healthcheck to it.
