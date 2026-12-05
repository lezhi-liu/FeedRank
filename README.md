# FeedRank

The backend for a short-video feed, built on the public [KuaiRand-Pure](https://zenodo.org/records/10439422) interaction logs. A Java/Spring Boot service serves paged feeds from PostgreSQL and Redis; Python offline jobs turn the raw logs into versioned, time-split artifacts that the service loads atomically.

The feed is not personalized yet: every user currently gets the same offline popularity list, deduplicated per session. Personalized recall and a learned ranker are on the roadmap below.

## Engineering highlights

- **Retry-safe session paging.** Each feed session lives in Redis as a hash of committed pages plus a set of served video ids. A Lua script commits page *k* only if no one else has, so a client retry, or two concurrent requests for the same cursor, always get the same page. Seen ids are excluded in SQL before `LIMIT`, so pages stay full and nothing repeats within a session. Cursors are opaque and owned: another user's cursor gets 403, an expired session gets 410.
- **Defined behavior when Redis fails.** Redis calls time out after 500 ms. Without Redis, a new request still gets a page from the PostgreSQL popular list, marked `degraded: true` with no cursor; an existing cursor gets 410 and the client starts over. The limit is explicit: degraded mode has no paging or dedup, and sessions are never persisted, so a Redis restart ends them all.
- **Reproducible offline artifacts.** Offline jobs read only standard-exposure rows with `time_ms` before a fixed cutoff (T0); the random-exposure log is held out for evaluation. Each popular list is written to an immutable, content-addressed directory. The importer validates it first, then loads it inactive and switches the active version in one transaction. Re-running changes nothing, any failure leaves the previous list serving, and re-activating an old version is the rollback.
- **A stack that is tested the way it runs.** Flyway owns the schema and the service validates its entities against it on startup. Java integration tests run against real PostgreSQL and Redis containers over real HTTP, and simulate Redis failures by pausing the container. GitHub Actions runs the Java and Python suites plus an end-to-end smoke test of the Docker Compose stack on a synthetic fixture. A run with zero or skipped tests fails, and database tests fail instead of skipping when PostgreSQL is missing.

## Architecture

What exists today. Event ingestion, Kafka and the ranker are not drawn because they are not built yet.

```mermaid
flowchart LR
    client["Client"] -->|"GET /v1/feed<br/>GET /v1/videos/{id}"| api["feed-api<br/>Java 21 · Spring Boot"]
    api <-->|"sessions, seen sets<br/>(Lua, not persisted)"| redis[("Redis")]
    api <-->|"catalog, artifact versions,<br/>active popular list, users"| pg[("PostgreSQL<br/>schema owned by Flyway")]

    subgraph offline["Offline jobs (Python)"]
        raw["KuaiRand-Pure CSVs<br/>(read-only)"] --> build["build_popular.py<br/>rows before T0 only"]
        build --> artifact["data/artifacts/popular/&lt;version&gt;<br/>immutable, content-addressed"]
        raw --> importVideos["import_videos.py"]
        artifact --> importPopular["import_popular.py<br/>validate, load inactive, activate"]
    end
    importVideos --> pg
    importPopular --> pg
```

## Current capabilities and roadmap

**Implemented**

- `GET /v1/videos/{id}`: public video metadata; only `ACTIVE` videos are served.
- `GET /v1/feed`: demo-token auth, Redis session paging with per-session dedup, retry and concurrency safety, 403/410 handling, Redis-down degradation.
- Offline: dataset download with checksum checks, a data audit, catalog import, popular-list build and import, demo-user creation.
- Docker Compose stack, Flyway migrations V1–V3, GitHub Actions CI and an end-to-end compose smoke test.

**Planned** (design doc §8.4; not started unless noted)

- Event pipeline: `POST /v1/events` with signed impression ids and idempotent ingestion, events and outbox rows written in one transaction, an outbox publisher to Kafka, consumers for per-user recent state and real-time trending, and a measured propagation delay.
- Personalization: ItemCF recall, a multi-task ranker (ShareBottom/MMoE) behind a gRPC service with a fallback, and offline evaluation on the held-out random-exposure log.
- Load tests and Prometheus/Grafana metrics.

## Quick start

Needs Docker and [uv](https://docs.astral.sh/uv/). This path uses the small synthetic fixture in `offline/tests/fixtures/kuairand_mini/` (12 videos), so there is nothing to download. For the real dataset, see [docs/operations.md](docs/operations.md).

```bash
uv venv .venv --python 3.12 && uv pip install --python .venv/bin/python -r requirements.lock.txt
docker compose up -d --wait      # PostgreSQL :5434, Redis :6380, feed-api :8080; Flyway creates the schema

MINI=offline/tests/fixtures/kuairand_mini
.venv/bin/python -I offline/import_videos.py --csv $MINI/video_features_basic_pure.csv
ARTIFACT=$(.venv/bin/python -I offline/build_popular.py --data-dir $MINI | tail -1 | awk '{print $NF}')
.venv/bin/python -I offline/import_popular.py "$ARTIFACT"
TOKEN=$(.venv/bin/python -I offline/create_demo_users.py --csv $MINI/user_features_pure.csv --user-id 0 --rotate | cut -f2)
```

Every import step is idempotent. The data lives in the Docker volume `feedrank_feedrank-pgdata` and survives `docker compose down`. **`docker compose down -v` deletes it**, including demo users. Run that before importing the real dataset, so fixture rows and real rows don't mix in one database.

## Example: paging, retry and a Redis outage

```bash
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=2'
```

```json
{"request_id": "req_…", "popular_version": "popular-lvcount1-t0_20220422T0000p0800-…",
 "items": [{"video_id": 3, "author_id": …, "duration_ms": …, "tags": […], …},
           {"video_id": 7, …}],
 "next_cursor": "djEu…", "degraded": false, "degraded_reason": null}
```

With the fixture, pages of two return `[3, 7]`, then `[1, 5]`, then `[9]` with `next_cursor: null`. Sending the page-2 cursor again, even with a different `limit`, returns `[1, 5]` again. Video 11 is never served, because its only long views happen after T0.

```bash
docker compose stop redis
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/v1/feed?limit=2'                # 200, "degraded": true, "next_cursor": null
curl -s -H "Authorization: Bearer $TOKEN" "localhost:8080/v1/feed?cursor=<a saved cursor>" # 410 SESSION_EXPIRED
docker compose up -d --wait redis                                                          # old sessions stay 410
```

More requests (401/403/400 cases, the real-data walkthrough) are in [docs/operations.md](docs/operations.md#query).

## Engineering decisions

| Decision | Trade-off |
|---|---|
| Sessions live only in Redis, and each page is committed once by a Lua script | Retries and races resolve in one atomic script, and Redis holds only disposable state. The cost: a Redis restart ends every open session (410), which the design accepts. |
| On a retry, a committed page's ids are re-read from PostgreSQL | A video hidden after the page was served is dropped. "Only `ACTIVE` videos are served" wins over byte-identical retries. |
| Redis down: new sessions degrade, cursors get 410 | Users still get a feed, and the response says it is degraded. Clients restart paging rather than receive repeats. |
| Artifacts are content-addressed and loaded inactive, then switched in one transaction | The same inputs always give the same version, and old versions stay for rollback, at the cost of keeping every version. |
| T0 = 2022-04-22 00:00 +08:00, compared on `time_ms` | Keeps post-cutoff behavior out of every artifact. It is a development baseline, not yet the final evaluation split. |

Details, with each decision's reasoning and real-data checks:

- [Design doc v0.2](docs/FeedRank%20Short-Video%20Feed%20Recommender%20·%20Design%20Doc%20v0.2.md): architecture, API contracts, tables, slice plan
- [Data audit](docs/data_audit.md) · [Video API](docs/slice1_video_api.md) · [Popular feed](docs/slice1_popular_feed.md) · [Session paging](docs/slice1_session_paging.md) · [Compose and CI](docs/slice1_compose_ci.md)
- [Status and next steps](docs/STATUS.md) · [Operations reference](docs/operations.md) · [Contributor conventions](AGENTS.md)

## Testing

```bash
cd feed-api && ./mvnw test && cd ..               # Java: Testcontainers starts its own PostgreSQL and Redis (needs Docker only)
docker compose up -d --wait postgres              # Python DB tests use a throwaway database on this server
.venv/bin/python -I -m pytest offline/tests       # set FEEDRANK_REQUIRE_DB=1 to fail, not skip, when it is down
bash ci/compose_smoke.sh                          # whole stack on the fixture, isolated (own project, ports, volume)
```

What the suites check:

- **Java integration tests** run against real PostgreSQL and Redis containers over real HTTP. They cover paging walks, retries, concurrent requests for one cursor, ownership, sliding TTL and expiry, and Redis failures simulated by pausing or refusing the container. They also cover input validation, the unified error shape, Flyway migrations and constraints, and the number of SQL statements per request.
- **Python tests** cover the time cutoff (including rows exactly at T0), deterministic artifact builds, all-or-nothing imports with rollback on injected failures, idempotent re-runs, and token handling for demo users.
- **The compose smoke test** builds the image, migrates an empty volume, imports the fixture twice (the second import must change nothing), pages the feed (order, retry, exhaustion, ownership), then restarts the stack. After the restart, the data must still be there and old cursors must get 410.

CI (`.github/workflows/ci.yml`) runs all three on every push and pull request, without the raw dataset. A Java run with zero tests or any skipped test fails (`ci/check_surefire.py`), and the Python job sets `FEEDRANK_REQUIRE_DB=1`.
