# FeedRank: Short-Video Feed Recommender · Design Doc v0.2

Nov 26, 2026 · @Lezhi

## 1. Overview

FeedRank is the backend for a TikTok-style short-video feed. Java / Spring Boot owns feed orchestration and the behavior-event pipeline; a Python service provides multi-task MMoE ranking. It is a solo project focused on SDE engineering, with MMoE as a swappable ranking component.

Resume one-liner: *A TikTok-style short-video feed recommender built with Spring Boot, PostgreSQL, Redis, Kafka and gRPC, with a multi-task MMoE ranker predicting long-view and like.*

### 1.1 User goals

- Open the feed and get personalized videos, with no repeats within a session while paging.
- Views and likes influence the next page within seconds, without reshuffling pages already returned.
- When the ranker or cache fails, still get a trending fallback, with the response marked as degraded.

### 1.2 Engineering goals

- Build a layered Spring Boot backend: request validation, unified error handling, transactions and schema migrations.
- Build a reliable event pipeline with a transactional outbox and Kafka: at-least-once delivery, idempotent consumers.
- Fan one event stream out to two independent consumer groups to show what Kafka adds.
- Batch-score candidates from Java to Python over gRPC, with deadlines, timeout fallback and model versioning.
- Ship integration tests, a load-test report, monitoring dashboards, CI and a one-command local environment.

### 1.3 Scope

| Tier | Contents |
| --- | --- |
| MVP (Slices 0–3 + baseline load test) | Trending + ItemCF recall, MMoE ranking, session paging with dedup, outbox + Kafka with two consumer groups, Redis projections, timeout fallback, Testcontainers, Prometheus + Grafana, Docker Compose, GitHub Actions |
| Stretch (Slice 4) | OpenTelemetry distributed tracing, Kubernetes (kind) rolling update and rollback, writing impressions straight to Kafka, archiving events to Parquet for retraining |
| Out of scope | Video playback and transcoding, search, uploads, accounts, ads, online training, multi-region deployment |

## 2. Architecture

The system is three long-running services plus a set of offline jobs. PostgreSQL is the only durable source of truth. Business projections in Redis (recent behavior, trending) can be rebuilt from PostgreSQL; if session state is lost, the API returns 410. Kafka delivers each behavior event to two independent consumer groups.

&#91;embedded content: FeedRank architecture · 3 services + offline jobs\]

Feed requests go synchronously through feed-api and the ranker. Behavior events are written to PostgreSQL first, published to Kafka via the outbox, then applied asynchronously to PostgreSQL and Redis by the worker's two consumer groups.

### 2.1 Runtime units

| Unit | Language | Responsibility |
| --- | --- | --- |
| feed-api | Java / Spring Boot | Feed endpoint, recall orchestration, filtering and paging, ranker calls, fallback; accepts behavior events and writes the outbox; runs the outbox publisher as a scheduled task |
| worker | Java / Spring Boot | One app, two consumer groups: `user-state` updates recent user behavior (PostgreSQL + Redis); `video-stats` updates real-time trending (Redis) |
| ranker | Python / gRPC | Loads a model package; encodes and scores candidates in batches; returns both task probabilities and the model version |
| Offline jobs | Python | Data audit, feature snapshot, ItemCF similarity table, training and evaluation; produce immutable versioned artifacts; not on the online path |
| Replayer | Python + k6 | Sends KuaiRand logs after the split time to the API as real traffic, for demos and load tests |

### 2.2 Tech stack

| Layer | Technology | What it does in this project |
| --- | --- | --- |
| Application backend | Java 21, Spring Boot, Spring MVC, Bean Validation | REST endpoints, request validation, unified errors via `@ControllerAdvice`, concurrent recall on virtual threads |
| Data access | PostgreSQL, Spring Data JPA, Flyway | Catalog, events, outbox, version metadata; transactions, indexes, migrations; hot queries reviewed with `EXPLAIN` |
| Cache and online state | Redis, Spring Data Redis | Session pages, seen sets, recent behavior, trending (ZSET); Lua scripts for atomic updates |
| Event processing | Kafka, Spring Kafka | Behavior-event topic, two consumer groups, backoff retries and a dead-letter topic |
| Service-to-service | gRPC, Protobuf | Java → Python batch scoring; contract versioned separately, code generated on both sides |
| Recommendation model | PyTorch, FuxiCTR | MMoE as the main model, ShareBottom as the baseline |
| Observability | Micrometer, Prometheus, Grafana; OpenTelemetry (Slice 4) | Latency, error rate, fallback rate, cache hit rate, consumer lag; cross-service tracing later |
| Testing | JUnit 5, Testcontainers, pytest, k6 | Integration tests against real PostgreSQL / Redis / Kafka, cross-language contract tests, load tests |
| Delivery and deployment | Docker Compose, GitHub Actions; Kubernetes (Slice 4) | One-command startup, CI build/test/images; later, probes, resource limits and rolling updates on a kind cluster |

## 3. Data and model

Training uses KuaiRand-Pure, demo users map directly to real users in the dataset, and the model uses only offline snapshot features. Real-time behavior affects results through recall and filtering, not as model input. Training and inference share one encoding implementation, and online statistical features are frozen at T0.

### 3.1 Dataset and time split

- Use the official KuaiRand-Pure release (about 27K users and 7,583 candidate videos; see the official docs). Raw files are stored read-only with download date and checksums.
- Split train / validation / test by global time. The start of the test period is **T0**.
- Train only on standard-exposure logs; random-exposure logs (`is_rand`) are not used in v1.
- Pure keeps only interactions within the candidate pool, so user histories are incomplete. This is listed under known limitations.

### 3.2 Demo users and demo clock

- Demo users are real KuaiRand user IDs. Their history before T0 is imported as initial state, so the user embeddings in the model are meaningful.
- The system clock starts at T0. The replayer sends post-T0 logs to the API in time order; you can also view and like manually in the demo page.
- Demo events carry `source=demo` or `source=replay` and never enter training data.
- Unknown users get a cold start: trending recall only, user ID encoded as OOV.

### 3.3 Prediction tasks

| Task | Label | Notes |
| --- | --- | --- |
| Long view | `long_view` | Official field as-is; definition per the official docs |
| Like | `is_like` | Positives expected to be sparse; after Slice 0 audits every label's distribution, decide whether to change the second task |

`is_click` means different things on different pages, so it is not a v1 target.

### 3.4 Features and consistency

- **Feature set**: user ID and attributes; video ID, duration, author and tags; historical stats for users and videos (such as long-view rate and like rate).
- **Stats use only data before T0** and are written into a versioned feature snapshot. In training, each sample uses only stats from before its own timestamp; online serving reads the snapshot.
- **One encoding implementation**: Java sends raw feature values only. Vocabularies, OOV handling and normalization all happen in the Python ranker, sharing `feature_spec.yaml` and preprocessing code with training.
- **Golden test**: for a batch of test samples, offline scores must match the scores returned through Java → gRPC → ranker.
- Watch time and likes for the current impression are labels only, never features.

### 3.5 Model and score fusion

- FuxiCTR's MMoE is the main model and ShareBottom the baseline, with the same split, features and training budget.
- Loss is a weighted sum of two binary cross-entropies; weights are chosen on the validation set.
- Ranking score:

```latex
score = \alpha \cdot p_{long\_view} + \beta \cdot p_{like}
```

- α and β live in feed-api config and are chosen on the validation set, never tuned on the test set.
- **Model package**: weights, vocabularies, `feature_spec.yaml`, evaluation results, code and data versions, checksums. The directory name is the version; nothing is overwritten in place.

## 4. APIs and data contracts

The public surface is three REST endpoints plus one internal gRPC method. Identity is resolved server-side from a demo token; a `user_id` in the request is never trusted.

### 4.1 Endpoints

| Endpoint | Purpose | Key rules |
| --- | --- | --- |
| `GET /v1/feed?limit=&cursor=` | Fetch the feed | No cursor starts a new session; `limit` defaults to 20, max 50; retrying a cursor returns the same page |
| `GET /v1/videos/{id}` | Video details | Returns displayable content only |
| `POST /v1/events` | Report behavior | Max 100 events per batch; 202 after the DB commit, with per-event accepted / duplicate / invalid status |
| `Ranker.ScoreBatch` (gRPC) | Batch scoring | Request carries a deadline and `feature_schema_version`; candidate cap set after Slice 3 load tests |

The cursor is an opaque Base64 string holding `session_id` and a page number. The server looks up the session in Redis and checks it belongs to the caller; an expired session returns `410 SESSION_EXPIRED` and the client refreshes.

### 4.2 Request and response examples

`GET /v1/feed?limit=2` response:

```json
{
  "request_id": "req_7f3a",
  "items": [
    {"video_id": 4821, "impression_id": "imp_7f3a_0", "duration_ms": 15200, "tags": ["food"], "recall": "itemcf"},
    {"video_id": 1093, "impression_id": "imp_7f3a_1", "duration_ms": 41000, "tags": ["pets"], "recall": "trending"}
  ],
  "next_cursor": "c2VzczoxMjM6cDI",
  "model_version": "mmoe-2026-12-01-a",
  "degraded": false
}
```

`POST /v1/events` request and response:

```json
{
  "events": [
    {"event_id": "5b1e9c", "type": "impression", "video_id": 4821, "impression_id": "imp_7f3a_0", "event_time": "2026-12-01T10:00:03Z"},
    {"event_id": "5b1e9d", "type": "view_end", "video_id": 4821, "impression_id": "imp_7f3a_0", "event_time": "2026-12-01T10:00:19Z", "payload": {"watch_ms": 15200}},
    {"event_id": "5b1e9e", "type": "like_set", "video_id": 4821, "impression_id": "imp_7f3a_0", "event_time": "2026-12-01T10:00:20Z", "payload": {"liked": true}}
  ]
}
```

```json
{"results": [{"event_id": "5b1e9c", "status": "accepted"}, {"event_id": "5b1e9d", "status": "accepted"}, {"event_id": "5b1e9e", "status": "duplicate"}]}
```

Likes carry the target state `liked: true/false`, not a toggle, so a retry never flips the state back. The client generates `event_id` (UUID).

### 4.3 gRPC contract

```protobuf
service Ranker {
  rpc ScoreBatch(ScoreRequest) returns (ScoreResponse);
}
message ScoreRequest {
  string request_id = 1;
  string feature_schema_version = 2;
  map<string, string> user_features = 3;
  repeated Candidate candidates = 4;
}
message Candidate {
  int64 video_id = 1;
  map<string, string> features = 2;
}
message ScoreResponse {
  string model_version = 1;
  repeated Score scores = 2;   // same order as candidates
}
message Score {
  int64 video_id = 1;
  float p_long_view = 2;
  float p_like = 3;
}
```

If the schema version does not match the model package, the ranker returns `FAILED_PRECONDITION` and feed-api falls back.

### 4.4 Core tables (PostgreSQL)

| Table | Key columns | Purpose |
| --- | --- | --- |
| `videos` | `video_id` PK, `author_id`, `duration_ms`, `tags`, `status` | Content catalog |
| `users` | `user_id` PK, attributes, `demo_token` | Demo users |
| `user_events` | `event_id` UNIQUE, `user_id`, `video_id`, `type`, `event_time`, `payload`, `source` | Accepted raw events; ingress dedup |
| `outbox` | `id`, `event_id`, `published_at` | Written in the same transaction as `user_events` |
| `processed_events` | (`consumer_group`, `event_id`) PK | Idempotency records for the `user-state` consumer |
| `user_recent_state` | `user_id` PK, recent positive-feedback videos, `updated_at`, `redis_synced` | Durable copy of recent behavior; Redis is rebuilt from it |
| `artifact_versions` | `version` PK, `kind` (model / itemcf / features), `path`, `checksum`, `active` | Versions and activation state of models, ItemCF tables and feature snapshots |

### 4.5 Redis keys

| Key | Type | Contents |
| --- | --- | --- |
| `sess:{session_id}` | Hash + List | Session owner and committed pages; with TTL |
| `seen:{session_id}` | Set | Videos already shown in the session, for dedup; with TTL |
| `recent:{user_id}` | List | Recent positive-feedback videos (long view or like), fixed length, with TTL |
| `trending:{hour}` | ZSET | Hourly bucketed video popularity; recall merges the latest buckets |
| `dedup:stats:{event_id}` | String | Idempotency marker for the `video-stats` consumer; with TTL |

### 4.6 Kafka

| Topic | Partition key | Consumer groups |
| --- | --- | --- |
| `user-events` | `user_id` (keeps per-user order) | `user-state`, `video-stats` |
| `user-events.DLT` | Same | Replayed manually or by script after a fix |

Messages are JSON with a `schema_version`. Only backward-compatible field additions are allowed; incompatible changes go to a new topic.

## 5. Core flows

Every page is generated fresh, so recent behavior shapes the next page. Each generated page is committed to the session, and retries return it unchanged.

### 5.1 One feed request

1. Resolve the user from the demo token and validate `limit` and the cursor. If this page is already committed, return it from `sess:{session_id}`.
2. Read `recent:{user_id}` (on a miss, backfill from `user_recent_state`).
3. Run recall channels concurrently on virtual threads, each with its own timeout:
   1. ItemCF: videos similar to recent positive-feedback videos;
   2. Real-time trending: merge the latest `trending:{hour}` buckets;
   3. Global popular: the offline snapshot, as the last fallback.
4. Drop non-displayable videos and videos already shown in this session, merge and dedupe, cap at the candidate limit, and keep the recall source.
5. Read raw features from the feature snapshot and call `Ranker.ScoreBatch` with a deadline.
6. On success, sort by the fused score; on timeout or error, sort by recall order (trending first), set `degraded=true` and record the fallback metric.
7. Generate `impression_id`s and commit the page with one Lua script: only if the page is not yet committed, write `sess:{session_id}` and the seen set together.
8. If the commit succeeds, return the page. If a concurrent request already committed it, discard this result and return the committed page. Each page has exactly one result.

Returned items do not count as impressions; the client reports an `impression` event only when an item is actually shown.

### 5.2 One event report

1. **Ingest**: in one transaction, the API writes `user_events` (`ON CONFLICT (event_id) DO NOTHING`; a conflict means duplicate) and `outbox`, then returns 202 after commit. 202 only means the event is durable.
2. **Publish**: the outbox publisher claims a batch with `SELECT … FOR UPDATE SKIP LOCKED`, sends it to `user-events` with an idempotent producer (`acks=all`), and sets `published_at` after the ack. A crash after sending but before marking causes a duplicate delivery, which consumers absorb.
3. **`user-state` consumer**: in one DB transaction, insert into `processed_events`, update `user_recent_state` and set `redis_synced=false`; after commit, write Redis `recent:{user_id}` (with TTL), set `redis_synced=true` on success, then commit the offset.
4. **Redis write failure**: retry a bounded number of times with backoff; if it still fails, leave `redis_synced=false` and alert. A scheduled reconciler scans those rows and overwrites Redis from the latest PostgreSQL state. Even if it has not run yet, the stale value expires with its TTL and is backfilled on read.
5. **`video-stats` consumer**: one Lua script atomically runs `SET dedup:stats:{event_id} NX EX` and `ZINCRBY trending:{hour}`, so duplicates are never double-counted. Per-event-type popularity weights are configurable.
6. **Time bound on trending dedup**: dedup markers live at least as long as the allowed replay window (the limit for DLT replays and offset rewinds). Replays beyond the window never add to live rankings; the affected `trending:{hour}` buckets are rebuilt from `user_events` instead.
7. **Failures**: Spring Kafka's `DefaultErrorHandler` retries a bounded number of times with exponential backoff, then routes to `user-events.DLT` and alerts.

### 5.3 Model and offline artifact updates

1. An offline job writes a new version directory (model package / ItemCF table / feature snapshot) and registers it in `artifact_versions` with `active=false`.
2. On startup the ranker loads the configured version, warms up and runs the golden samples; readiness passes only after that.
3. Switching models = changing the version config and restarting the ranker (Kubernetes rolling update in Slice 4); rollback = switching back to the previous version.
4. ItemCF tables and feature snapshots are fully loaded as a new version first, then `active` is flipped in one transaction; feed-api refreshes its cached active version on a schedule.

## 6. Reliability and failure handling

The event pipeline promises at-least-once delivery with idempotent consumers, and user projections are eventually consistent. On any single failure, the feed path prefers returning a degraded result.

| Failure | Handling | What the user sees |
| --- | --- | --- |
| Client resends an event | Unique `event_id` constraint | Marked `duplicate` in the response; not counted twice |
| Outbox resends / consumer restarts | `processed_events` and Redis dedup markers | No impact |
| Kafka unavailable | Events stay in the outbox; publisher retries with backoff; unpublished backlog is monitored | Reporting works; preference updates slow down |
| PostgreSQL unavailable | Events are not acknowledged | Reporting returns 503 and the client retries; the feed keeps serving from data already in Redis |
| Redis unavailable | New sessions read the popular snapshot from PostgreSQL; existing sessions cannot be recovered | A non-personalized popular list; old cursors get 410 |
| Ranker timeout or down | Give up at the deadline and sort by recall order | Usable results with `degraded=true` |
| Model / feature schema mismatch | Ranker refuses to score, or never becomes ready at startup | Same as above, plus an alert |
| Invalid or persistently failing events | Bounded backoff retries, then the DLT | No impact; after a fix, replay by script within the replay window, otherwise rebuild trending |
| Out-of-order events | Same user, same partition keeps order; like state is last-write-wins by `event_time` | No impact |

Every retry has a cap, backoff and jitter; all thread pools and queues are bounded. Propagation delay is defined as the time from the 202 until `recent:{user_id}` is readable, measured in Slice 2. User IDs are never Prometheus labels, to avoid high cardinality.

## 7. Alternatives considered

Each choice had to be doable by one person while still reflecting how production systems work. Where the current choice may hit a limit, the table says when to switch.

| Question | Chosen | Alternative | Why |
| --- | --- | --- | --- |
| How to keep the DB write and the message consistent | Transactional outbox | API publishes to Kafka directly; Debezium CDC | Direct publishing is a dual write: the DB commits, Kafka fails, the event is lost. CDC is cleaner but adds Kafka Connect to run |
| Events are already in the DB — why Kafka | Kafka fans out to two consumer groups | Update projections inside the API transaction | User state, trending (and later archiving) scale and replay independently; API latency is isolated from downstream work |
| Should impressions go through the outbox | Everything goes through the outbox in the MVP | Impressions straight to Kafka; likes and other state events stay on the outbox | Simple and reliable first. If Slice 4 load tests show PostgreSQL writes are the bottleneck, split them, with before/after numbers |
| Real-time behavior as model input | No; it only affects recall and filtering | Online real-time features + offline recomputation | Real-time features need matching offline and online definitions: much more work, more risk. Here training and inference share one encoding implementation, and online stats are frozen at T0 |
| Stream processing framework | Spring Kafka consumers + Redis | Kafka Streams, Flink | Only counters and list updates today; no windowed joins or state backends needed |
| Recall | ItemCF + trending | Two-tower vector recall (pgvector / Faiss) | With 7,583 candidates, ItemCF is enough and explainable; vector recall is a future extension |
| Java ↔ Python transport | gRPC + Protobuf | REST + JSON | Typed contract, compact binary batches, native deadlines |
| Where inference runs | A separate Python ranker | Export to ONNX and infer inside Java | Shares preprocessing code with training, so encoding exists once; ONNX saves a network hop but means re-implementing encoding in Java |
| Paging stability | Commit each generated page to the session | Re-rank on every request | Retries get the same page; dedup stays under control |
| Number of deployables | One worker app, two consumer groups | Two separate services | Cheaper for one person to run; consumer groups already isolate the work and can be split later |

## 8. Validation and plan

The MVP is done when the end-to-end path runs, acknowledged events are never lost or double-counted, fallbacks are tested, and there is a load-test baseline from a fixed environment. Every performance number comes from measurement; none are assumed in this doc.

### 8.1 Testing

- **Unit tests**: recall merging, filtering, score fusion, cursor parsing.
- **Integration tests (Testcontainers)**: against real PostgreSQL / Redis / Kafka, verify transaction rollback, duplicate events, consumer crashes before and after the offset commit, and outbox crashes before marking.
- **Contract tests**: Java ↔ Python missing fields, OOV, candidate cap, deadline, schema version mismatch.
- **Golden test**: offline and online scores match for the same samples.
- **Failure drills**: stop Redis, pause Kafka, inject ranker latency; confirm behavior matches the table in section 6.

### 8.2 Model evaluation

- Per task: AUC, LogLoss, positive rate and sample count.
- MMoE and ShareBottom each run with 3 random seeds; report mean and spread.
- Offline metrics describe offline performance only.

### 8.3 Load testing

- Fix and record the environment: CPU / memory, instance count, candidate count, cold or warm cache.
- k6 ramps up load on `GET /v1/feed` while the replayer generates event traffic.
- Report QPS, p50 / p95 / p99, error rate, fallback rate, consumer lag and propagation delay, and name the first bottleneck.

### 8.4 Slice plan

| Slice | Deliverables | Acceptance |
| --- | --- | --- |
| 0 Data audit | Download and pin KuaiRand-Pure; label distributions, T0 split, feature allowlist, `feature_spec.yaml` | No label leakage; second task decided from label distributions |
| 1 API and data layer | Spring Boot + Flyway, catalog import, trending feed, session paging, Docker Compose, CI | Cold start / paging / retry / session-expiry tests pass |
| 2 Event pipeline | Events endpoint, outbox, Kafka, two consumer groups, Redis projections, real-time trending, Prometheus + Grafana | Duplicate / restart / Kafka-pause recovery tests pass; propagation delay measured |
| 3 Personalization and model | ItemCF, ShareBottom / MMoE training, model package, gRPC ranker, fallback, replayer, baseline load test | Contract and golden tests pass; model comparison report; first load-test baseline |
| 4 Stretch | OpenTelemetry tracing, Kubernetes rolling update and rollback on kind, impressions straight to Kafka, event archiving | Before/after load-test comparison; one full release-and-rollback demo |

### 8.5 Open questions

- [ ] Which label becomes the second task after the label audit? (Slice 0)
- [ ] ItemCF positive feedback: long views only, or long views or likes? (Slice 3)
- [ ] Per-channel recall quotas, candidate cap, ranker deadline (set after Slice 3 load tests)
- [ ] Session TTL, seen-set cap, replay window length (Slices 1–2)
- [ ] Kafka partition count and target QPS for load tests (frozen before Slice 4)
- [ ] Demo page: a simple static page showing cards (tags, duration), with buttons to simulate views and likes

### 8.6 Known limitations

- KuaiRand-Pure user histories contain only candidate-pool interactions, not full viewing histories.
- The dataset has no playable videos; the demo shows metadata cards only.
- The model trains on standard-exposure logs only, so exposure bias remains; offline metrics are not online gains.
- Single region, single PostgreSQL instance; no high availability or disaster recovery.

### References

1. [KuaiRand official data and field docs](https://kuairand.com/)
2. [FuxiCTR (includes MMoE and ShareBottom)](https://github.com/reczoo/FuxiCTR)
3. [Transactional outbox pattern](https://microservices.io/patterns/data/transactional-outbox.html)
4. [Spring Boot](https://spring.io/projects/spring-boot)
5. [Apache Kafka use cases](https://kafka.apache.org/uses)
6. [gRPC introduction](https://grpc.io/docs/what-is-grpc/introduction/)
7. [Testcontainers](https://testcontainers.com/)
8. [OpenTelemetry](https://opentelemetry.io/docs/)
