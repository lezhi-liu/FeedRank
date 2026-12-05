# Slice 1 (part 3): Session paging and dedup on `GET /v1/feed`

Scope: Redis feed sessions with an opaque cursor, no repeats within a session, retries and concurrent requests returning one committed page, session ownership via a minimal demo-token identity, expiry and Redis failure handling (design doc §4.1, §4.5, §5.1, §6). The candidates are still the offline popular list from [part 2](slice1_popular_feed.md). **Out of scope:** Kafka, `POST /v1/events`, impression ids, personalized recall (ItemCF/trending), ranking and model training. How to run everything is in the root [README](../README.md).

**Still not personalized.** The caller is now identified, but every user gets the same popular order, deduplicated per session. The response has no `impression_id` or `model_version`, because neither exists yet.

## 1. Identity: minimal demo tokens (user decision)

The design doc says the server resolves the caller from a demo token and checks that a session belongs to that caller. Until now there was no identity at all. The user chose to add a **minimal demo-token identity now** rather than anonymous sessions (decision 2026-12-02).

- Flyway **`V3__create_users.sql`**: `users(user_id PK ≥ 0, demo_token_sha256 UNIQUE hex, created_at, token_issued_at)`. This is the design's `users` table without attributes (they arrive with Slice 2 user state). Only the token's sha256 is stored. Tokens are 256-bit random values, so an unsalted hash is sufficient.
- **`offline/create_demo_users.py --user-id N [--user-id M] [--rotate]`**:
  - Every id must exist in `user_features_pure.csv`. The file is read-only, and its sha256 is checked before and after reading.
  - Malformed, repeated or unknown ids abort the run, and nothing is written.
  - The work runs in one transaction under an advisory lock.
  - Each token (`dt_` + 43 base64url chars) is printed once, as `user_id<TAB>token<TAB>status`.
  - Re-running for existing users changes nothing (`unchanged`). `--rotate` issues a new token. The script never writes `videos`.
- **API**: `/v1/feed` requires `Authorization: Bearer dt_…`.
  - `DemoAuthInterceptor` runs before parameter validation, so a request without a valid token gets 401 even if its parameters are bad.
  - Missing, malformed or unknown tokens and duplicate `Authorization` headers all return `401 UNAUTHENTICATED` with `WWW-Authenticate: Bearer`.
  - `GET /v1/videos/{id}` stays public, since it is not user-specific.
- A cross-language test pins the same token → sha256 vector in the Java and Python suites.

## 2. Redis model (design §4.5)

| Key | Type | Contents |
|---|---|---|
| `sess:{sid}` | Hash | `owner` (user id), `pages` (committed count), `page:<n>` = JSON `{"format":1,"popular_version","video_ids":[…],"has_more"}` |
| `seen:{sid}` | Set | every video id served in the session |

- `sid` is 128 random bits (32 hex digits). The `{sid}` braces are a Redis Cluster hash tag, so both keys always share a slot and one Lua script can touch both.
- **TTL: 30 min, sliding** (`FEEDRANK_SESSION_TTL`). Both keys are renewed together whenever the owner fetches or retries a page. A 403 attempt by another user does not renew them.
- Redis runs without persistence (`--save "" --appendonly no`). A restart ends open sessions with 410, which the design accepts (§2: "if session state is lost, the API returns 410").
- Lua scripts are in `feed-api/src/main/resources/redis/`: `session_create.lua`, `session_lookup.lua`, `session_commit.lua`.

## 3. Cursor

The cursor is the unpadded base64url encoding of `v1.<sid>.<page>`, where page ≥ 2 (page 1 is the request without a cursor). Parsing is strict:

- the alphabet is checked first (`[A-Za-z0-9_-]{1,100}`, which also rejects a repeated `cursor` parameter);
- the decoded text must match `v1\.[0-9a-f]{32}\.[1-9][0-9]{0,8}`;
- the input must re-encode to exactly the same string, which rejects non-canonical padding bits.

The cursor is **not signed**. A forged session id is unguessable, ownership is checked in Redis, and a page number past the next one is rejected (`OUT_OF_RANGE`).

## 4. Request flow

**No cursor (page 1):**
1. Read the first `limit + 1` displayable popular videos from PostgreSQL. The extra row tells whether more remain.
2. Run `session_create.lua`: in one script, write the owner, `pages=1`, `page:1` and the seen ids, and set both TTLs.
3. Return the page, with `next_cursor` = page 2, or `null` if nothing remains.

**Cursor for page k:**
1. Run `session_lookup.lua`:
   - missing session: `EXPIRED` (410);
   - another owner: `FORBIDDEN` (403);
   - `page:k` exists: `COMMITTED`. This is a retry: re-serve that page;
   - `k == pages + 1`: `NEXT` plus the seen set;
   - otherwise: `OUT_OF_RANGE` (400).
2. For `NEXT`, take the next `limit + 1` displayable videos of the *currently active* popular version that are not in the seen set. Seen ids are excluded in SQL before `LIMIT`, so pages stay full.
3. Run `session_commit.lua`. It writes `page:k` and the seen ids **only if `page:k` is absent** and k is still `pages + 1`. If a concurrent request committed first, the script returns that page (`EXISTS`), and this request returns it too. Every page has exactly one result.

**Re-serving a committed page:**
- The stored ids are read back in one `video_id = ANY(...) AND status = 'ACTIVE'` query and put back in their stored order.
- The retry gets the same ids, the same order and the same `next_cursor`. Metadata is current.
- A video hidden after the commit is **dropped**, because "only ACTIVE videos are served" outranks byte-identical retries.
- A retry does not need the popular list, so it still works when no version is active.

**Exhaustion:** `next_cursor: null` when no unseen displayable candidate remains after this page. A page that exactly empties the list also returns `null`, so there is no empty trailing page.

**Statements per request** (asserted with Hibernate statistics): first page = 3 (token, active version, page); new page via cursor = 3; retry = 2 (token, ids read).

## 5. API contract `GET /v1/feed?limit=&cursor=`

| Case | Status | Body / code |
|---|---|---|
| Valid token, no cursor | 200 | `{"request_id","popular_version","items":[VideoResponse…],"next_cursor","degraded":false,"degraded_reason":null}` |
| Valid cursor, page not yet committed | 200 | next page with no repeats; `next_cursor` = page k+1 or `null` |
| Same cursor again (retry), any `limit` | 200 | the committed page (minus videos hidden since); `limit` is ignored |
| Missing, malformed or unknown token | 401 | `UNAUTHENTICATED`, `WWW-Authenticate: Bearer` |
| Cursor of another user's session | 403 | `SESSION_FORBIDDEN` |
| Session expired or unknown, or Redis data lost | 410 | `SESSION_EXPIRED` → client starts again without a cursor |
| Undecodable cursor, wrong format, page < 2, page beyond the next one | 400 | `INVALID_CURSOR` |
| Cursor outside the base64url alphabet, empty `cursor=`, repeated `cursor` | 400 | `INVALID_ARGUMENT` |
| Bad `limit` | 400 | `INVALID_ARGUMENT` (unchanged from part 2) |
| No active popular list, new page needed | 503 | `POPULAR_LIST_NOT_LOADED` (nothing committed) |
| **Redis down**, no cursor | 200 | popular page from PostgreSQL, `next_cursor:null`, `degraded:true`, `degraded_reason:"SESSION_STORE_UNAVAILABLE"` |
| **Redis down**, with cursor | 410 | `SESSION_EXPIRED` (message says the store is unavailable) |

Redis timeouts: connect 500 ms, command 500 ms. Any Redis `DataAccessException` becomes `SessionStoreUnavailableException`.

## 6. Decisions not fixed by the design doc

| Decision | Choice | Reason |
|---|---|---|
| Identity | minimal demo tokens now (V3 `users`, hash only) | user decision; ownership needs a caller |
| Auth failures | 401 `UNAUTHENTICATED`, checked before parameters | standard bearer semantics; avoids leaking validation details to anonymous callers |
| Wrong owner | 403 `SESSION_FORBIDDEN` | session ids are unguessable, so hiding existence (404) buys nothing; 403 is clearer for clients |
| Redis down + cursor | 410 `SESSION_EXPIRED` | design §6 says old cursors get 410. Same client action (restart); the message names the cause. If Redis returns with data intact, the cursor works again (tested). |
| Redis down, new session | 200 degraded, `next_cursor:null`, `degraded_reason` | design §6 ("new sessions read the popular snapshot"). `degraded` now reflects something real; `degraded_reason` keeps it distinguishable from the future ranker fallback |
| Candidate version within a session | the active version at each page's generation; `popular_version` is per page | design §5 ("every page is generated fresh"); the seen set prevents repeats across a version switch (tested) |
| Committed page content | ids only, re-read on retry | the "only ACTIVE" rule wins over byte-identical retries; avoids storing metadata twice |
| `limit` on retry | ignored; the committed page is returned | design: "retrying a cursor returns the same page" |
| Session TTL | 30 min sliding, both keys renewed together | open question in design §8.5; long enough for a viewing session, short enough to bound memory |
| Seen-set cap | none; bounded by candidates (≤ 6,727 ids per session today) | design §8.5 open; a cap that evicts would cause repeats. Revisit when recall is unbounded. |
| Redis layout | one hash per session (`page:<n>` fields) instead of hash + list | per-page `HSETNX`-style commit is a single field check; same keys as the design |
| Hash tags `sess:{sid}` / `seen:{sid}` | yes | multi-key Lua stays valid on Redis Cluster |
| Cursor signing | none | ownership plus range checks make forgery pointless; nothing secret to manage |
| Retry of page 1 | not idempotent (each no-cursor request starts a session) | the client has no cursor yet; an `Idempotency-Key` could come later |
| Redis persistence | off in compose | sessions are disposable by design; restart = 410 |
| Redis image / port | `redis:7.4.10-alpine`, host port **6380** | pinned like Postgres; 6379 is left for other local instances |

## 7. Tests

Java tests (Testcontainers PostgreSQL **and** Redis, real HTTP):

- `FeedSessionIntegrationTest` (41):
  - **paging:** a full walk serves every candidate once in rank order; exact-multiple ending; exhaustion on page 1; limit changes between pages; a video hidden mid-session; a popular version switched mid-session never repeats; independent sessions;
  - **retries:** same page and cursor; a different `limit` is ignored; an earlier page is retried after moving on; a hidden video is dropped on retry; retry works with the list unloaded (and a new page gets 503 with nothing committed); statement counts 3 and 2;
  - **concurrency:** 16 simultaneous requests for one cursor give one page, with `pages` = 2 and the seen set = 10; 12 concurrent requests with *different limits* agree on one page; 8 sessions paging concurrently never repeat;
  - **ownership:** 403 for another user, with the TTL not renewed; separate seen sets per user;
  - **expiry:** sliding TTL on both keys; a real Redis expiry gives 410; FLUSHALL gives 410; an unknown session id gives 410;
  - **cursor validation:** 9 decoded-but-invalid forms, undecodable input, non-canonical base64, a page beyond the next one, empty or repeated cursor, and a bad limit with a valid cursor (session untouched).
- `FeedRedisFailureIntegrationTest` (6): the **Redis container is paused** (commands time out):
  - a new session degrades (< 3 s);
  - a cursor gets 410, then works again after unpause;
  - new sessions recover;
  - 503 still wins when no list is loaded;
  - a create that timed out on the client but ran after resume leaves only an unreachable orphan **with a TTL**.
- `FeedRedisUnreachableIntegrationTest` (2): Redis connection refused at startup. The app starts, page 1 is degraded and a cursor gets 410.
- `FeedApiIntegrationTest` (40): the part-2 tests adapted (token, new fields, 3 statements), plus auth (missing token, 7 bad forms, two headers, auth before parameters, cross-language hash vector, both users, `/v1/videos` public).
- `FlywayMigrationIntegrationTest`: V1–V3 applied; `users` columns and constraints.

Python: `offline/tests/test_create_demo_users.py`:
- id and CSV validation with line numbers;
- the real user file read unchanged (27,285 ids);
- **on a real PostgreSQL:** only the hash is stored; a re-run changes nothing; mixed new and existing ids; rotate touches only the listed users; an injected failure rolls everything back; the CLI rejects unknown ids and writes nothing; tab-separated output.

Real-data verification (2026-12-02, popular version `…025c32058a80`, users 0 and 1):
- Page 1 = 3310, 2303, 6921, 1868, 4636, then a different page 2. A retry returned identical items.
- 8 concurrent page-3 requests returned one page.
- Another user's cursor got 403, a deleted session got 410, and a missing token got 401.
- A full session at `limit=50` returned **135 pages, 6,727 items, 6,727 distinct**, matching the displayable count in the DB. Latency was p50 10 ms and p95 19 ms.
- With Redis stopped, a new request got a degraded 200 in 18 ms and a cursor got 410. After restart, the old cursor got 410 (no persistence) and new sessions worked.
- `EXPLAIN ANALYZE` with 6,000 seen ids: PK index scan plus a hashed SubPlan, 7.2 ms (0.5 ms with an empty seen set).

## 8. Follow-ups

- `impression_id` per item when `POST /v1/events` exists (Slice 2). Commit them with the page in the same script.
- User attributes and pre-T0 history in `users` / `user_recent_state` (Slice 2).
- Decide the seen-set cap and TTL from load tests (design §8.5).
- Metrics for degraded responses and 410s (Prometheus, Slice 2).
- Optional `Idempotency-Key` for page 1.
