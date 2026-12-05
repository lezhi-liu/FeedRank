# FeedRank status (resume here)

Last updated 2026-12-05. Plan: [design doc v0.2](FeedRank%20Short-Video%20Feed%20Recommender%20·%20Design%20Doc%20v0.2.md) §8.4.

## Done

| Slice | Item | Record |
|---|---|---|
| 0 | KuaiRand-Pure downloaded, MD5-checked, audited (raw files read-only) | [data_audit.md](data_audit.md) |
| 1 | `videos` table (Flyway V1), CSV import, `GET /v1/videos/{id}` | [slice1_video_api.md](slice1_video_api.md) |
| 1 | Offline popular list → `artifact_versions` / `popular_videos` (V2) → `GET /v1/feed` (non-personalized) | [slice1_popular_feed.md](slice1_popular_feed.md) |
| 1 | Redis session paging on `GET /v1/feed`: opaque cursor, seen-set dedup, committed pages (retry/concurrency-safe), 403/410, Redis-down degradation; demo-token identity (`users` V3, `offline/create_demo_users.py`) | [slice1_session_paging.md](slice1_session_paging.md) |
| 1 | feed-api Dockerfile + compose service (one-command stack, data volume kept); GitHub Actions CI (Java tests with no skips, pytest with `FEEDRANK_REQUIRE_DB=1`, compose smoke test) on a synthetic fixture, no raw data | [slice1_compose_ci.md](slice1_compose_ci.md) |

## Standing decisions to keep

- **T0 = 2022-04-22T00:00:00+08:00, status `dev-baseline`** ([offline/config/time_split.toml](../offline/config/time_split.toml)). All offline artifacts use only `time_ms < T0`. Not yet the final eval split.
- Standard logs only; the random log is reserved for evaluation. Compare times on `time_ms`, never on `date` or file names.
- Raw rows are never cleaned silently: duplicates are kept and their counts are reported.
- Offline artifacts are immutable, content-addressed directories under `data/artifacts/` (git-ignored). They are loaded inactive, then activated in one transaction.
- Flyway owns the schema; never edit an applied migration. The offline importers never write `videos.status`.
- `/v1/feed` requires `Authorization: Bearer <demo token>`; tokens come from `offline/create_demo_users.py` (only sha256 stored). `/v1/videos/{id}` is public.
- Feed sessions live only in Redis (`sess:{sid}` hash + `seen:{sid}` set, 30 min sliding TTL, no persistence). A page is committed once by Lua and re-served on retry; Redis down → new sessions degrade (`degraded_reason: SESSION_STORE_UNAVAILABLE`, no cursor), cursors get 410.
- Candidates are still the popular list only; nothing is personalized yet.
- `docker compose up -d --wait` starts postgres + redis + feed-api; offline jobs run on the host against :5434 after feed-api has migrated the schema. Only `down -v` deletes data.
- CI never reads `data/raw/`: it uses `offline/tests/fixtures/kuairand_mini/`. DB tests must fail (not skip) under `FEEDRANK_REQUIRE_DB=1`, and Java CI allows no skipped tests.

## Next

Repo: [github.com/lezhi-liu/FeedRank](https://github.com/lezhi-liu/FeedRank) (public, `main`); CI green since the first push (2026-12-05).

1. Slice 2 (design §8.4): `POST /v1/events`, outbox, Kafka, consumers, impression ids in committed pages.

## Open questions carried forward

- Final T0 and train/validation split (Slice 3).
- Dedupe policy for fully identical log rows (audit §9.3).
- Popular rule v2 (exposure-normalized rate?) once evaluation exists.
- Session TTL (30 min now) and seen-set cap (none now; ≤ 6,727 ids) to confirm with load tests (design §8.5).
- Page-1 idempotency (each no-cursor request starts a new session).
