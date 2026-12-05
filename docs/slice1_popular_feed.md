# Slice 1 (part 2): Popular feed `GET /v1/feed`

Scope: offline popular list → versioned persistence → non-personalized `GET /v1/feed`. This is the "global popular, offline snapshot" recall channel from design doc §5.1 step 3.3, served on its own. Out of scope here: sessions, cursor, paging dedup, Redis, Kafka, ItemCF, gRPC, MMoE. How to run everything is in the root [README](../README.md).

**Not personalized.** Every caller gets the same list. The response has no `model_version`, `next_cursor`, `impression_id` or `degraded`, because none of those exist yet.

## 1. Data scope and cutoff (T0)

| Item | Value |
|---|---|
| Source | `log_standard_4_08_to_4_21_pure.csv`, `log_standard_4_22_to_5_08_pure.csv` (standard exposure). The random log is **never read**; the build aborts if any row has `is_rand != 0`. |
| Cutoff | **T0 = 2022-04-22T00:00:00+08:00** (`time_ms` 1650556800000), set in [`offline/config/time_split.toml`](../offline/config/time_split.toml) and written into the artifact's `metadata.json` and `artifact_versions.data_cutoff` |
| Comparison | `time_ms < T0`, strict. `date` and file names are not used (audit §9.1). 188 rows of the `4_22_to_5_08` file fall before T0 and are counted. |
| Rows (real data) | read 1,436,609 → used 1,141,300 → excluded at/after T0: 295,309 |

**T0 status: development baseline, not the final evaluation split.** It was chosen for two reasons. All 13 days of pre-T0 history are standard-only. The whole random log (from 2022-04-22 10:42) lies after T0, so it stays usable as an unbiased eval set. Revisit it when Slice 3 designs train/validation/test. A new T0 produces new artifact versions and never rewrites old ones. `--cutoff` overrides the config for experiments, and the metadata records `manual-override`.

## 2. Popularity rule `popular.long_view_count.v1` (baseline)

The design doc does not define offline popularity. This rule is a **baseline choice**:

- `score(video)` = number of standard-log rows before T0 with `long_view = 1`. The provided label is used as-is (audit §9.4).
- Order: score desc, then `video_id` asc, fixed into `rank` offline. Videos with score 0 are not listed (811 exposed videos). On real data: 384,189 positives, **6,727 videos ranked**. Top 5: 3310 (4,646), 2303, 6921, 1868, 4636.
- **Duplicates: kept and reported, not removed.** Each row counts as one exposure record, including repeated (user, video) rows (45,139 pairs seen more than once) and rows identical in every column (15,611 extra copies, which contribute 1,448 of the 384,189 positives, 0.38%). The counts are in `metadata.json → stats.duplicates`. Whether to dedupe stays an open question from audit §9.3.
- Not normalized by exposure count. This favours videos the logging policy showed more often, which is a known bias of this baseline.

Verified: an independent recomputation (separate pandas script) matches `popular.csv` exactly. Including post-T0 rows would change the top 20, so the cutoff has a real effect.

## 3. Artifact and persistence

`offline/build_popular.py` writes `data/artifacts/popular/<version>/` (git-ignored):

- `popular.csv`: `rank,video_id,score`
- `metadata.json`: rule, cutoff (local / UTC / ms), cutoff source and status, source file sha256s, counts, duplicate stats, `entries_sha256`

The version name is content-addressed: `popular-lvcount1-t0_20220422T0000p0800-025c32058a80` (rule, T0 with `p`/`m` for the offset sign, and the first 12 hex digits of the sha256 of `popular.csv`). The same inputs always give the same version. An existing directory is never rewritten. Directories are written to a temp dir and then renamed.

Flyway `V2__create_popular_list.sql` (V1 untouched):

| Table | Columns | Notes |
|---|---|---|
| `artifact_versions` | `version` PK, `kind` (`popular`/`itemcf`/`features`/`model`), `path`, `checksum`, `data_cutoff`, `generator`, `metadata` JSONB, `active`, `created_at`, `activated_at` | The design doc §4.4 table, plus `data_cutoff`, `generator`, `metadata`. Partial unique index: at most one active version per kind. |
| `popular_videos` | (`version`, `rank`) PK, `video_id` FK → `videos`, `score`, UNIQUE (`version`, `video_id`) | Rank is authoritative; score is for inspection. |

`offline/import_popular.py <artifact dir>`:

1. Validate the artifact first: checksum, header, ranks exactly 1..N, unique videos, order consistent with the rule.
2. One transaction, under an advisory lock: insert the version (inactive), `COPY` entries, check counts, confirm every `video_id` exists in `videos`, deactivate the old version, activate the new one, then `ANALYZE popular_videos`. **Any failure rolls back everything**, and the previous list keeps serving.
3. Idempotent: an existing version with the same checksum writes nothing (`unchanged`). If it exists but is inactive, it is re-activated (`reactivated`), which is the rollback path. Old versions are kept.
4. Writes only these two tables. `videos.status` (platform-owned) is never touched.

## 4. API `GET /v1/feed?limit=`

| Case | Status | Body |
|---|---|---|
| Active list exists | 200 | `{"request_id", "popular_version", "items": [<same object as GET /v1/videos/{id}>...]}` in rank order |
| Active list, no displayable entries | 200 | `items: []` |
| No active popular version | 503 | `POPULAR_LIST_NOT_LOADED` (unified error). No substitute videos. |
| `limit` not one of `1`…`50` in plain decimal (`0`, `51`, `abc`, `1.5`, `0x10`, `+5`, `05`, empty `limit=`, repeated `limit`) | 400 | `INVALID_ARGUMENT` |
| `limit` absent | — | defaults to 20 |

- Only `status = 'ACTIVE'` videos are returned. Filtering happens in SQL **before** `LIMIT`, so hidden videos never shorten a page while enough candidates remain. If fewer candidates exist, fewer items come back. A video hidden after import disappears immediately; no re-import is needed.
- **Request path, compared with `/v1/videos/{id}`:** `RequestIdFilter` (new; for every request it sets the `X-Request-Id` header, the request attribute and the log MDC) → `FeedController` (limit validation) → `FeedService` (read-only, REPEATABLE READ: look up the active `popular` version, then fetch the page) → `PopularFeedRepository` (one native `popular_videos JOIN videos … ORDER BY rank LIMIT n`) → reused `VideoResponse.from`. **Two SQL statements per request, whatever `limit` is** (asserted with Hibernate statistics in the test). EXPLAIN on real data uses an index scan on the `popular_videos` PK, a nested loop on `videos_pkey`, and stops after `limit` rows: 0.17 ms.
- `request_id` is server-generated (`req_` + 32 hex). A client-sent id is ignored.

## 5. Decisions not fixed by the design doc

| Decision | Choice | Reason |
|---|---|---|
| Popularity | long-view count before T0 | user-specified fallback; the doc only defines real-time trending (Slice 2) |
| T0 | 2022-04-22 00:00 +08:00, `dev-baseline` | see §1 |
| Duplicates | count every row; report counts | no evidence yet that the copies are logging errors (audit §9.3) |
| Score-0 videos | not listed | a "popular" entry should have at least one positive |
| Persistence | the design's `artifact_versions` + a per-kind entries table | same load-then-flip pattern as design §5.3, reusable for ItemCF / features |
| FK `popular_videos.video_id → videos` | yes | the import fails loudly if the catalog is missing. Side effect: `TRUNCATE videos` needs `CASCADE` (updated in `VideoApiIntegrationTest`). |
| Not-loaded status | 503 `POPULAR_LIST_NOT_LOADED` | a server-side readiness problem, not a client error |
| `limit` binding | String + regex `[1-9]\|[1-4][0-9]\|50` | `int` binding accepts `0x10`/`+5`, and Spring maps an empty value to the default |
| Response version field | `popular_version` | names what it is; `model_version` is reserved for the ranker |
| Active-version caching | none; read per request | cheap (PK lookup). The design's "refresh cached active version" can come with Redis. |
| Error body | unchanged (no `request_id` field); the id is in the `X-Request-Id` header | keeps the existing error contract |

## 6. Tests

- `feed-api`, `FeedApiIntegrationTest` (Testcontainers PostgreSQL, real HTTP): default/explicit limits; 12 invalid limits plus a repeated parameter; rank order and ties; hidden filtered before the limit; a video hidden after import; fewer candidates; empty lists (all hidden / no entries); 503 with no active or no artifact; inactive versions not served; response fields (no fake fields); request id in body and header; 2 statements per page.
- `FlywayMigrationIntegrationTest`: V1+V2 applied; V2 columns; constraints (one active per kind, kind set, FK, unique video per version, rank ≥ 1).
- `offline/tests/test_build_popular.py`: rows at/after T0 excluded (including exactly T0); `time_ms` used, not `date`; ordering and ties; score-0 omitted; duplicates counted and reported; random rows abort; bad labels abort; offset required; repo config T0; deterministic build that never rewrites and leaves raw inputs unchanged; catalog check.
- `offline/tests/test_import_popular_db.py` (real PostgreSQL: a throwaway DB on the compose server; skipped if unreachable): import and metadata; **re-import changes nothing**; `videos` untouched; version switch and re-activation; unknown video aborts; **failure after entries are written rolls back everything**; tampered file rejected.

## 7. Follow-ups

- Decide the real train/validation/test split in Slice 3 and replace the `dev-baseline` T0 (then rebuild and re-import).
- Dedupe policy for identical rows (audit §9.3); a rule `v2` could normalize by exposures (e.g. a smoothed long-view rate).
- Next Slice 1 work: session + cursor paging with seen-set dedup (Redis), feed-api in `docker-compose.yml`, GitHub Actions CI.
- Pruning old `artifact_versions` (none today; they are kept for rollback).
