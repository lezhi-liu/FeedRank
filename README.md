# FeedRank

TikTok-style short-video feed recommender. Design: [`docs/FeedRank Short-Video Feed Recommender · Design Doc v0.2.md`](docs/). Data audit: [`docs/data_audit.md`](docs/data_audit.md). Slice 1 notes: [video API](docs/slice1_video_api.md), [popular feed](docs/slice1_popular_feed.md), [session paging](docs/slice1_session_paging.md), [compose and CI](docs/slice1_compose_ci.md). **Current status and next steps: [`docs/STATUS.md`](docs/STATUS.md).** Contributor/agent conventions: [`AGENTS.md`](AGENTS.md).

## Layout

| Path | What |
|---|---|
| `feed-api/` | Java 21 / Spring Boot backend (Maven, Flyway migrations, integration tests) |
| `offline/` | Python offline jobs: dataset download, data audit, video catalog import, popular-list build/import, demo users |
| `offline/config/time_split.toml` | T0 cutoff for all offline artifacts (dev baseline 2022-04-22 00:00 +08:00) |
| `data/raw/` | Raw KuaiRand-Pure files (git-ignored, read-only) |
| `data/artifacts/` | Generated, versioned offline artifacts (git-ignored; rebuildable) |
| `docker-compose.yml` | Local stack: PostgreSQL 17 on host port **5434**, Redis 7.4 (feed sessions) on **6380**, feed-api (built from `feed-api/Dockerfile`) on **8080** |
| `ci/` | CI helpers: compose smoke test (`compose_smoke.sh`, `compose.isolated.yml`), surefire skip check |
| `.github/workflows/ci.yml` | GitHub Actions: Java tests, Python tests, compose smoke test |
| `offline/tests/fixtures/kuairand_mini/` | Synthetic KuaiRand-shaped fixture used by CI instead of the raw data |

## Prerequisites

Docker (running) and [uv](https://docs.astral.sh/uv/). Java 21 only to run the Java tests or feed-api from source; Maven is not required (`feed-api/mvnw`).

```bash
# Python env for offline jobs (once)
uv venv .venv --python 3.12 && uv pip install --python .venv/bin/python -r requirements.lock.txt
# Raw data (once; skipped if already present and MD5 matches)
./offline/download_kuairand.sh
```

## Run

There are three situations. The PostgreSQL data lives in the Docker volume `feedrank_feedrank-pgdata`. It survives `docker compose down`, container restarts and image rebuilds; only `docker compose down -v` deletes it (see "Reset local data"). Redis is never persisted, so open feed sessions end on every Redis restart (cursors get 410).

### First start (empty volume)

`docker compose up` builds the feed-api image (a few minutes the first time). feed-api then applies the Flyway migrations on its first start, so the tables exist before any import. Before "Import data", `/v1/videos/{id}` returns 404 (until step 1) and a new `/v1/feed` page returns 503 `POPULAR_LIST_NOT_LOADED` (until step 3).

```bash
docker compose up -d --wait      # postgres (5434) + redis (6380) + feed-api (8080); --wait blocks until all are healthy
```

### Import data (once per volume, or when the data or the popular rule changes)

The offline jobs run on the host, in the Python venv, against PostgreSQL on port 5434. feed-api must have started once (above) so the schema exists. Every step is idempotent: re-running it with the same input changes nothing.

```bash
# 1. Video metadata (--dry-run to validate only)
.venv/bin/python -I offline/import_videos.py

# 2. Build the popular list from standard logs before T0 (deterministic; re-running reports "unchanged")
.venv/bin/python -I offline/build_popular.py   # prints the artifact dir; --cutoff <ISO+offset> to override T0

# 3. Import it and make it the active list (all-or-nothing; needs step 1 first)
.venv/bin/python -I offline/import_popular.py \
    data/artifacts/popular/popular-lvcount1-t0_20220422T0000p0800-025c32058a80

# 4. Create demo users (real KuaiRand user ids) and keep a token. The token is printed only when issued;
#    --rotate issues a new one for an existing user. Output: user_id<TAB>token<TAB>status
TOKEN=$(.venv/bin/python -I offline/create_demo_users.py --user-id 0 --rotate | cut -f2)
OTHER=$(.venv/bin/python -I offline/create_demo_users.py --user-id 1 --rotate | cut -f2)
```

The version name in step 3 is what the default T0 produces from the official dataset. If yours differs, use the directory `build_popular.py` printed. No feed-api restart is needed after an import: the next request reads the newly active list.

### Daily start and stop (data already imported)

```bash
docker compose up -d --wait                 # start; the imported data and demo tokens are still there
docker compose up -d --wait --build         # after changing feed-api code: rebuild the image, data is kept
docker compose down                         # stop and remove the containers; the data volume is kept
docker compose logs -f feed-api             # API logs
```

To run feed-api from source instead (e.g. with a debugger), start only the infrastructure and use Maven. The compose feed-api would otherwise hold port 8080:

```bash
docker compose stop feed-api                # if it is running
docker compose up -d --wait postgres redis
cd feed-api && ./mvnw spring-boot:run       # or: ./mvnw -DskipTests package && java -jar target/feed-api-0.1.0-SNAPSHOT.jar
```

If something else already listens on 8080, set `FEEDRANK_API_PORT=8081` for either way of running feed-api and use that port in the commands.

### Query

```bash
curl -s localhost:8080/v1/videos/5             # 200, video metadata (public, no token)
curl -s localhost:8080/v1/videos/999999        # 404 VIDEO_NOT_FOUND
curl -s localhost:8080/v1/feed                 # 401 UNAUTHENTICATED (token required)

curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=5'
#   200: first page of a new session: request_id, popular_version, items, next_cursor, degraded:false
CURSOR=$(curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=5' \
         | python3 -c 'import json,sys; print(json.load(sys.stdin)["next_cursor"])')
curl -s -H "Authorization: Bearer $TOKEN" "localhost:8080/v1/feed?limit=5&cursor=$CURSOR"   # page 2, no repeats
curl -s -H "Authorization: Bearer $TOKEN" "localhost:8080/v1/feed?limit=5&cursor=$CURSOR"   # retry: the same page 2
curl -s -H "Authorization: Bearer $OTHER" "localhost:8080/v1/feed?cursor=$CURSOR"           # 403 SESSION_FORBIDDEN
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?cursor=abc'                # 400 INVALID_CURSOR
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=51'                  # 400 INVALID_ARGUMENT

# Failure drill: stop Redis -> new sessions are served degraded (no cursor), cursors get 410
docker compose stop redis
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=3'                   # 200, degraded:true, next_cursor:null
curl -s -H "Authorization: Bearer $TOKEN" "localhost:8080/v1/feed?cursor=$CURSOR"            # 410 SESSION_EXPIRED
docker compose up -d --wait redis                                                           # Redis is not persisted: old sessions stay 410
# Before the popular import, a new page returns 503 POPULAR_LIST_NOT_LOADED.
```

The feed is the active popular list, deduplicated per session (30 min sliding TTL). It is not personalized yet (see `docs/STATUS.md`).

Config via env vars (in compose, feed-api gets the in-network DB/Redis addresses from `docker-compose.yml`; `FEEDRANK_API_PORT` and `FEEDRANK_SESSION_TTL` are passed through): `FEEDRANK_DB_URL` (JDBC URL, default `jdbc:postgresql://localhost:5434/feedrank`), `FEEDRANK_DB_USER`, `FEEDRANK_DB_PASSWORD`, `FEEDRANK_API_PORT` (default 8080), `FEEDRANK_REDIS_HOST` (default `localhost`), `FEEDRANK_REDIS_PORT` (default 6380), `FEEDRANK_SESSION_TTL` (default `30m`); offline scripts `FEEDRANK_PG_DSN` or `--dsn`.

## Test

```bash
cd feed-api && ./mvnw test                     # integration tests; Testcontainers starts its own PostgreSQL and Redis (needs Docker)
.venv/bin/python -I -m pytest offline/tests    # offline unit tests + popular-import tests on a throwaway DB in the compose PostgreSQL
```

The Java tests do not use the compose PostgreSQL or Redis; they need only a running Docker daemon. The Redis failure tests pause their own Redis container. `offline/tests/test_import_popular_db.py` and the DB tests in `test_create_demo_users.py` create and drop their own temporary database on the compose server (`docker compose up -d --wait postgres` is enough; `FEEDRANK_TEST_PG_DSN` to point elsewhere). Locally they are skipped if that server is not running; with `FEEDRANK_REQUIRE_DB=1` they fail instead.

```bash
bash ci/compose_smoke.sh                       # compose stack end to end on the fixture (isolated: project feedrank-smoke,
                                               # ports 15434/16380/18080, own volume, removed afterwards; KEEP=1 keeps it)
```

### CI

`.github/workflows/ci.yml` runs on every push and pull request, without the KuaiRand raw data:

| Job | What | Guard against silent skips |
|---|---|---|
| `java` | `./mvnw test` with Testcontainers on the runner's Docker | `ci/check_surefire.py` fails if no tests ran or any was skipped |
| `python` | compose PostgreSQL, then `pytest offline/tests -rs` | `FEEDRANK_REQUIRE_DB=1`: an unreachable DB fails the DB tests. The one test that reads the real `user_features_pure.csv` skips (shown by `-rs`) |
| `compose-smoke` | builds the image, runs `ci/compose_smoke.sh` on `offline/tests/fixtures/kuairand_mini` | every check is an explicit assertion |

## Reset local data

```bash
docker compose down -v    # deletes the feedrank-pgdata volume: all imported data and demo users (Redis keeps nothing)
docker compose up -d --wait   # then follow "First start" and "Import data" again
```
