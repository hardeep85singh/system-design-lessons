# System design lessons

Open `index.html` for the catalog (or host with GitHub Pages: Settings → Pages → branch `main`, folder `/`).

Each lesson folder has `index.html` (the lesson), `lesson.json` (its source), a Java lab starter with tests (`java <File>.java`, fails until you implement it) and a reference solution in `solution/`.

Levels: 🟢 basic · 🟡 medium · 🔴 hard. Work top to bottom: the design problems build on the earlier folders.

```
system-design/
├── 01-foundations/
│   ├── back-of-envelope-estimation/
│   ├── latency-throughput-availability/
│   ├── scaling-vertical-vs-horizontal/
│   ├── load-balancing/
│   ├── api-design-rest-grpc-pagination/
│   └── realtime-push-polling-sse-ws/
├── 02-data-and-storage/
│   ├── sql-vs-nosql-choice/
│   ├── indexing-btree-vs-lsm/
│   ├── replication-leader-multi-quorum/
│   ├── partitioning-sharding/
│   ├── consistent-hashing/
│   ├── blob-object-storage/
│   ├── search-inverted-index/
│   └── geospatial-geohash-quadtree/
├── 03-caching-and-delivery/
│   ├── caching-strategies-eviction/
│   ├── cache-invalidation-stampede/
│   └── cdn/
├── 04-distributed-systems-core/
│   ├── cap-and-pacelc/
│   ├── consistency-models/
│   ├── clocks-lamport-vector-hlc/
│   ├── consensus-raft-leader-election/
│   ├── distributed-transactions-2pc-saga/
│   ├── idempotency-exactly-once/
│   └── unique-id-generation-snowflake/
├── 05-messaging-and-streaming/
│   ├── queues-vs-logs-kafka/
│   └── stream-processing-windows/
├── 06-resilience-and-ops/
│   ├── rate-limiting-algorithms/
│   ├── retries-backoff-circuit-breaker/
│   ├── probabilistic-bloom-hll-cms/
│   └── observability-metrics-logs-traces/
└── 07-design-problems/
    ├── url-shortener/
    ├── pastebin/
    ├── rate-limiter-service/
    ├── notification-system/
    ├── news-feed/
    ├── chat-system/
    ├── search-autocomplete/
    ├── web-crawler/
    ├── nearby-places-yelp/
    ├── ride-hailing-uber/
    ├── video-streaming-youtube/
    ├── file-sync-dropbox/
    ├── photo-sharing-instagram/
    ├── ticket-booking/
    ├── hotel-reservation/
    ├── payment-system/
    ├── top-k-leaderboard-trending/
    ├── ad-click-aggregation/
    ├── metrics-monitoring-system/
    ├── distributed-job-scheduler/
    ├── distributed-cache/
    ├── distributed-kv-store-dynamo/
    ├── distributed-message-queue/
    ├── distributed-file-system-gfs-hdfs/
    ├── collaborative-editor-gdocs/
    ├── stock-exchange-matching/
    └── online-judge-leetcode/
```

## Foundations (`system-design/01-foundations/`)

| Lesson | Level | Minutes |
|---|---|---|
| [Back-of-the-envelope estimation](system-design/01-foundations/back-of-envelope-estimation/) | 🟢 Basic | 45 |
| [Latency, throughput and availability: percentiles, SLOs and nines](system-design/01-foundations/latency-throughput-availability/) | 🟢 Basic | 50 |
| [Scaling up vs scaling out](system-design/01-foundations/scaling-vertical-vs-horizontal/) | 🟢 Basic | 45 |
| [Load balancing: L4 vs L7, algorithms, P2C and Maglev](system-design/01-foundations/load-balancing/) | 🟢 Basic | 55 |
| [API design: REST vs gRPC, pagination, versioning and idempotency](system-design/01-foundations/api-design-rest-grpc-pagination/) | 🟢 Basic | 50 |
| [Real-time push: polling, long polling, SSE and WebSockets at scale](system-design/01-foundations/realtime-push-polling-sse-ws/) | 🟡 Medium | 60 |

## Data and storage (`system-design/02-data-and-storage/`)

| Lesson | Level | Minutes |
|---|---|---|
| [SQL vs NoSQL: choosing a data store from access patterns](system-design/02-data-and-storage/sql-vs-nosql-choice/) | 🟢 Basic | 45 |
| [Storage engines: B+trees vs LSM trees and the three amplifications](system-design/02-data-and-storage/indexing-btree-vs-lsm/) | 🟡 Medium | 70 |
| [Replication: single-leader, multi-leader and leaderless quorums](system-design/02-data-and-storage/replication-leader-multi-quorum/) | 🟡 Medium | 70 |
| [Partitioning and sharding: range vs hash, hot spots, rebalancing, secondary indexes](system-design/02-data-and-storage/partitioning-sharding/) | 🟡 Medium | 70 |
| [Consistent hashing: sharding that survives change](system-design/02-data-and-storage/consistent-hashing/) | 🟡 Medium | 50 |
| [Blob and object storage: how S3-style systems keep exabytes safe](system-design/02-data-and-storage/blob-object-storage/) | 🟡 Medium | 60 |
| [Search: inverted indexes, BM25 and sharding a Lucene-style index](system-design/02-data-and-storage/search-inverted-index/) | 🟡 Medium | 60 |
| [Geospatial indexing: geohash, quadtrees, S2 and H3 for nearby search](system-design/02-data-and-storage/geospatial-geohash-quadtree/) | 🟡 Medium | 60 |

## Caching and delivery (`system-design/03-caching-and-delivery/`)

| Lesson | Level | Minutes |
|---|---|---|
| [Caching strategies and eviction: cache-aside to W-TinyLFU](system-design/03-caching-and-delivery/caching-strategies-eviction/) | 🟢 Basic | 50 |
| [Cache invalidation and stampedes: TTLs, races, leases and early expiry](system-design/03-caching-and-delivery/cache-invalidation-stampede/) | 🟡 Medium | 55 |
| [CDNs: edge caching, cache keys, purge and anycast](system-design/03-caching-and-delivery/cdn/) | 🟢 Basic | 50 |

## Distributed systems core (`system-design/04-distributed-systems-core/`)

| Lesson | Level | Minutes |
|---|---|---|
| [CAP and PACELC: what you really give up, during and between partitions](system-design/04-distributed-systems-core/cap-and-pacelc/) | 🟡 Medium | 55 |
| [Consistency models: linearizable to eventual, and the session guarantees in between](system-design/04-distributed-systems-core/consistency-models/) | 🟡 Medium | 60 |
| [Clocks in distributed systems: Lamport, vector, HLC and TrueTime](system-design/04-distributed-systems-core/clocks-lamport-vector-hlc/) | 🔴 Hard | 75 |
| [Consensus with Raft: terms, elections, log matching and commit](system-design/04-distributed-systems-core/consensus-raft-leader-election/) | 🔴 Hard | 80 |
| [Distributed transactions: 2PC, 3PC, sagas and the outbox](system-design/04-distributed-systems-core/distributed-transactions-2pc-saga/) | 🔴 Hard | 80 |
| [Idempotency and exactly-once: keys, dedup tables and Kafka transactions](system-design/04-distributed-systems-core/idempotency-exactly-once/) | 🟡 Medium | 65 |
| [Unique ID generation: UUIDs, ticket servers and Snowflake](system-design/04-distributed-systems-core/unique-id-generation-snowflake/) | 🟢 Basic | 50 |

## Messaging and streaming (`system-design/05-messaging-and-streaming/`)

| Lesson | Level | Minutes |
|---|---|---|
| [Queues vs logs: how Kafka really works](system-design/05-messaging-and-streaming/queues-vs-logs-kafka/) | 🟡 Medium | 70 |
| [Stream processing: windows, watermarks and checkpoints](system-design/05-messaging-and-streaming/stream-processing-windows/) | 🔴 Hard | 85 |

## Resilience and operations (`system-design/06-resilience-and-ops/`)

| Lesson | Level | Minutes |
|---|---|---|
| [Rate limiting algorithms: from fixed windows to token buckets](system-design/06-resilience-and-ops/rate-limiting-algorithms/) | 🟢 Basic | 55 |
| [Retries, backoff, circuit breakers, bulkheads and load shedding](system-design/06-resilience-and-ops/retries-backoff-circuit-breaker/) | 🟡 Medium | 70 |
| [Probabilistic structures: Bloom filter, HyperLogLog, Count-Min sketch](system-design/06-resilience-and-ops/probabilistic-bloom-hll-cms/) | 🟡 Medium | 70 |
| [Observability: metrics, logs and traces](system-design/06-resilience-and-ops/observability-metrics-logs-traces/) | 🟢 Basic | 55 |

## Design problems (`system-design/07-design-problems/`)

| Lesson | Level | Minutes |
|---|---|---|
| [Design a URL shortener](system-design/07-design-problems/url-shortener/) | 🟢 Basic | 60 |
| [Design Pastebin](system-design/07-design-problems/pastebin/) | 🟢 Basic | 55 |
| [Design a distributed rate limiter service](system-design/07-design-problems/rate-limiter-service/) | 🟢 Basic | 60 |
| [Design a Notification System (push, SMS, email)](system-design/07-design-problems/notification-system/) | 🟡 Medium | 60 |
| [Design a News Feed (fan-out, celebrities, ranking)](system-design/07-design-problems/news-feed/) | 🟡 Medium | 60 |
| [Design a Chat System (WhatsApp-like)](system-design/07-design-problems/chat-system/) | 🟡 Medium | 65 |
| [Design Search Autocomplete (typeahead)](system-design/07-design-problems/search-autocomplete/) | 🟡 Medium | 55 |
| [Design a Web Crawler (frontier, politeness, dedup, robots.txt)](system-design/07-design-problems/web-crawler/) | 🟡 Medium | 60 |
| [Design nearby places search (Yelp / proximity service)](system-design/07-design-problems/nearby-places-yelp/) | 🟡 Medium | 60 |
| [Design ride hailing (Uber / Lyft): location updates, matching, dispatch](system-design/07-design-problems/ride-hailing-uber/) | 🔴 Hard | 75 |
| [Design video streaming (YouTube / Netflix): upload, transcode, adaptive bitrate, CDN](system-design/07-design-problems/video-streaming-youtube/) | 🔴 Hard | 75 |
| [Design file sync (Dropbox / Google Drive): chunking, dedup, metadata, conflicts](system-design/07-design-problems/file-sync-dropbox/) | 🔴 Hard | 80 |
| [Design photo sharing (Instagram): media pipeline, IDs, and the news feed](system-design/07-design-problems/photo-sharing-instagram/) | 🟡 Medium | 60 |
| [Design a ticket booking system (Ticketmaster): seat holds, contention, waiting room](system-design/07-design-problems/ticket-booking/) | 🔴 Hard | 75 |
| [Design a hotel reservation system: inventory counts, overbooking, concurrency control](system-design/07-design-problems/hotel-reservation/) | 🟡 Medium | 60 |
| [Design a payment system: double-entry ledger, idempotency, PSP integration, reconciliation](system-design/07-design-problems/payment-system/) | 🔴 Hard | 80 |
| [Design top-k: leaderboards with sorted sets, trending with count-min sketch and a heap](system-design/07-design-problems/top-k-leaderboard-trending/) | 🟡 Medium | 65 |
| [Design ad click aggregation: stream windows, exactly-once, reconciliation, lambda vs kappa](system-design/07-design-problems/ad-click-aggregation/) | 🔴 Hard | 80 |
| [Design a Metrics Monitoring and Alerting System](system-design/07-design-problems/metrics-monitoring-system/) | 🔴 Hard | 75 |
| [Design a Distributed Job Scheduler (cron at scale)](system-design/07-design-problems/distributed-job-scheduler/) | 🔴 Hard | 75 |
| [Design a Distributed Cache (Redis Cluster / Memcached at scale)](system-design/07-design-problems/distributed-cache/) | 🔴 Hard | 75 |
| [Design a Distributed Key-Value Store (Dynamo)](system-design/07-design-problems/distributed-kv-store-dynamo/) | 🔴 Hard | 80 |
| [Design a distributed message queue (Kafka): segments, index, replication, offsets](system-design/07-design-problems/distributed-message-queue/) | 🔴 Hard | 75 |
| [Design a distributed file system (GFS / HDFS): master, blocks, leases, pipelines, rack-aware replicas](system-design/07-design-problems/distributed-file-system-gfs-hdfs/) | 🔴 Hard | 80 |
| [Design a collaborative editor (Google Docs): OT vs CRDT, server ordering, presence](system-design/07-design-problems/collaborative-editor-gdocs/) | 🔴 Hard | 80 |
| [Design a Stock Exchange Matching Engine](system-design/07-design-problems/stock-exchange-matching/) | 🔴 Hard | 75 |
| [Design an Online Judge (LeetCode / Codeforces)](system-design/07-design-problems/online-judge-leetcode/) | 🟡 Medium | 60 |
