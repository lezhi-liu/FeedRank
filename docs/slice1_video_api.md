# Slice 1 (part 1): Video metadata API

Scope: `videos` table, CSV import, `GET /v1/videos/{id}`, integration tests. Out of scope for this part: the feed endpoint, paging, Redis, Kafka, and models. How to run everything is in the root [README](../README.md).

## 1. CSV → `videos` column mapping

Source: `data/raw/extracted/KuaiRand-Pure/data/video_features_basic_pure.csv` (7,583 rows, `video_id` unique, 0–7582). Profiled on 2026-11-26.

| CSV column | DB column | Type | Observed in CSV | Rule |
|---|---|---|---|---|
| `video_id` | `video_id` | BIGINT PK, ≥ 0 | includes 0 | as-is |
| `author_id` | `author_id` | BIGINT NOT NULL | 6,510 distinct | as-is |
| `video_type` | `video_type` | TEXT NOT NULL | NORMAL 7,506 / AD 76 / UNKNOWN 1 | as-is; `UNKNOWN` is kept as a literal value |
| `upload_dt` | `upload_date` | DATE NOT NULL | 2022-04-09 ~ 04-11 | ISO date |
| `upload_type` | `upload_type` | TEXT NOT NULL | 14 values incl. UNKNOWN (80) | as-is |
| `visible_status` | `visible_status` | SMALLINT NOT NULL | `0.0` for all rows | float-formatted int → int |
| `video_duration` | `duration_ms` | INTEGER NULL, > 0 | **239 blank**; 5,000 – 1,177,720 | blank → NULL |
| `server_width` / `server_height` | `server_width` / `server_height` | INTEGER NOT NULL, > 0 | float-formatted | → int |
| `music_id` | `music_id` | BIGINT NOT NULL | up to 9.17e9; `0` in 204 rows | as-is (0 kept; meaning undocumented) |
| `music_type` | `music_type` | SMALLINT NULL | **203 blank**; 4/7/8/9/11 | blank → NULL |
| `tag` | `tags` | INTEGER[] NOT NULL | **96 blank**; comma lists like `"39,68"` | split on `,`; blank → `{}` |
| — | `status` | TEXT NOT NULL, `ACTIVE`/`HIDDEN` | not from CSV | platform-owned; defaults to `ACTIVE`; never overwritten by the importer |
| — | `created_at`, `updated_at` | TIMESTAMPTZ | — | `updated_at` bumped only when an import actually changes the row |

Column comments in `V1__create_videos.sql` record the same mapping.

## 2. Importer behaviour (`offline/import_videos.py`)

- **Validate everything, then write in one transaction.** Any invalid row aborts the import, prints each offending line number and writes nothing. Invalid rows include a non-integer value, a value out of range, a blank required field, a bad date, a duplicate `video_id`, a wrong field count, or an unexpected header. Rows are never skipped.
- **Blanks** in optional fields are kept (NULL or `{}`) and counted in the output.
- **Idempotent by `video_id`:** `COPY` into a temp table, then `INSERT … ON CONFLICT (video_id) DO UPDATE … WHERE (…) IS DISTINCT FROM (…)`. The output reports inserted, updated and unchanged counts.
- **DB rows not in the CSV** are counted and left untouched (no deletes).
- **CSV is read-only:** its sha256 is checked before and after the import.
- **Requires the schema:** the importer fails with a clear message if `videos` does not exist. Flyway in feed-api owns the schema.

Verified 2026-11-26 against the compose DB:

| Run | Result |
|---|---|
| 1st run | inserted=7583 |
| 2nd run | unchanged=7583 |
| After manually changing one row's `author_id`/`tags` | updated=1 (row restored) |
| After setting a row HIDDEN | importer left `status` as HIDDEN |

## 3. API contract: `GET /v1/videos/{id}`

| Case | Status | Body |
|---|---|---|
| Exists and `status = ACTIVE` | 200 | `{"video_id", "author_id", "duration_ms", "tags", "video_type", "upload_type", "upload_date", "width", "height", "music_id", "music_type"}` |
| Does not exist, **or `status = HIDDEN`** | 404 | error, `code = VIDEO_NOT_FOUND` |
| `id` is not 1–18 decimal digits | 400 | error, `code = INVALID_ARGUMENT` |
| Unknown route / wrong method / unexpected failure | 404 / 405 / 500 | error, `NOT_FOUND` / `METHOD_NOT_ALLOWED` / `INTERNAL_ERROR` |

Unified error body (all errors):

```json
{"code": "VIDEO_NOT_FOUND", "message": "Video 999999 not found", "status": 404, "path": "/v1/videos/999999", "timestamp": "2026-11-26T06:01:05.995151Z"}
```

## 4. Implementation decisions not fixed by the design doc

| Decision | Choice | Reason |
|---|---|---|
| Spring Boot version | 4.1.3 (latest patch of the 4.1 line; 4.2.0 was a week old) | mature patch release; the BOM manages Testcontainers 2.x, Flyway and Hibernate 7 |
| Package layout | by feature: `video/` (controller → service → repository → entity), `common/error/` | keeps each slice's code together |
| Import tool | Python (`offline/`), not a Spring runner | design doc §2.1: offline jobs are Python; the API stays read-only on the catalog |
| Schema ownership | Flyway in feed-api; Hibernate `ddl-auto=validate` | the entity must match the migration, or the app refuses to start |
| JSON naming | snake_case globally (`spring.jackson.property-naming-strategy`) | matches the design doc's examples (`video_id`, `duration_ms`) |
| `tags` type | integer IDs, e.g. `[20, 43]` | the dataset has tag IDs, not names (the design doc example shows names) |
| Hidden videos | 404, same as missing | design doc: "Returns displayable content only"; avoids leaking existence. All 7,583 are currently ACTIVE. |
| Internal fields | `status`, `visible_status`, timestamps not exposed | same; `visible_status` semantics are undocumented |
| ID validation | `@Pattern("\d{1,18}")` on a String path variable, then `Long.parseLong` | binding straight to `long` uses `Long.decode`, which would accept `0x10` (hex), `010` (octal = 8) and `-1`. 18 digits can't overflow. Leading zeros (`007`) are accepted as decimal 7. |
| Error shape | flat `{code, message, status, path, timestamp}` from one `@RestControllerAdvice` | the design doc names codes like `SESSION_EXPIRED`; codes are an enum (`ErrorCode`) |
| DB host port | 5434 | 5432/5433 are already used by other local projects on this machine |
| Test HTTP client | JDK `HttpClient` against a random port | real HTTP and Tomcat, so routing and error handling are tested end to end |
| Testcontainers image | `postgres:17.6`, same as compose | tests and local run use the same server version |

## 5. Open items

- **Missing durations:** 239 videos have no `video_duration`, so the API returns `"duration_ms": null`. Interaction logs carry a per-row `duration_ms` that could fill these. That would be a data-cleaning decision, so it's deferred to the feature-snapshot work.
- **Undocumented values:** semantics of `visible_status` (all 0) and `music_id = 0` are undocumented. They're stored raw.
- **feed-api container:** feed-api is not yet in `docker-compose.yml`; the full one-command startup comes later in Slice 1. CI (GitHub Actions) is also not set up yet.
