# Architecture

## Why a modular monolith?
One Spring Boot deployment, one PostgreSQL authority, one Redis service. It avoids network hops and distributed transactions between domain modules while preserving separate responsibilities: auth, orders/payment, dispatch/location, live tracking/support. The workload is about 0.58 orders/second on daily average but burst tests require 2.5 arrivals/second plus rider pings. The actual achieved rate must be measured; averages alone cannot prove performance.

```mermaid
flowchart LR
 C[Customer / restaurant / rider] --> API[Spring MVC + JWT]
 API --> O[Order and payment services]
 O --> PG[(PostgreSQL)]
 PG --> Q[Durable dispatch jobs + outbox]
 Q --> W[Independent scheduled worker]
 W --> R[(Redis GEO + Streams)]
 W --> PG
 API --> L[Rider location service]
 L --> R
 L --> PG
 PG --> SSE[Authorized SSE snapshots]
 SSE --> C
 API --> S[Support tool callback]
 S --> PG
 S -. optional configured model .-> AI[LLM function call]
```

## Correctness invariants

- One order belongs to precisely one customer and restaurant. Unique (customer_id,idempotency_key) arbitrates concurrent inserts; the canonical request hash rejects reuse with different data.
- State machine PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED; cancellation permitted before pickup. ACCEPTED requires paid; pickup and delivery require assignment. Terminal states block re-entry.
- The payment webhook validates HMAC over exact raw bytes and timestamp, constant-time comparison, bounded freshness, matching amount and globally unique event ID. A repeated valid event is acknowledged idempotently without side effects; a forged or stale event is rejected. Receipt and payment update commit together.
- READY commits both a durable scheduled job and an outbox event in the order transaction. The worker publishes to Redis Streams, reads events, and separately polls due jobs for recovery. Stream duplicates or missing wakeups are safe: job processing locks the order and checks current state. If a crash occurs before commit, the job remains; after commit, retries cannot create an additional live offer.
- Lock order: order row first, offer rows and related job, then rider row. Different order transactions can contend for a rider. Rider row update checks active_count < capacity; database CHECK protects bounds. Pending offers are soft reservations checked while holding rider lock. The accepted-offer partial unique index and orders.rider_id prevent double assignment. Terminal transitions release capacity only once inside the same order transaction.
- 30-second expiration evaluated using PostgreSQL clock_timestamp, including after waiting for rider lock. A late accept cannot claim the rider; a successful prior accept is idempotent. Worker expires the previous offer before offering the next candidate.
- Redis GEO assists nearest lookup; PostgreSQL positions and freshness are authoritative, including cache misses and outages. Candidate radius checking and ranking use spherical distance. A rider silent for 60 seconds is ineligible. Durable state survives cache loss.

## Live updates and support

Tracking subscriptions authorize the customer at connection time. Read shared snapshots at ~1 second cadence; send changed data and periodic keepalive. This approach is bounded and simple; reconnect gets a fresh snapshot rather than relying on historical packets. ETA is approximate straight-line distance at assumed 20 km/h, not road routing or live traffic. Delay classifications are derived from timestamps and missing/offline riders. Configured AI receives a question, selects a function call; server executes the scoped read-only tool and renders factual results; provider failure falls back to a labeled deterministic response.

## Tradeoffs / future work

The durable DB queue is deliberately retained even with Redis Streams. It prevents relying on a volatile cache for business invariants, at the cost of polling and duplicate wakeups. Improve at higher scale with sharded dispatch, a more sophisticated geospatial index, outbox retention/compaction, streaming fanout, rate limits on public eval routes, production identity provider, metrics dashboards, and measured road ETA. No real billing/payment data is supported in the evaluation environment. Free hosting may sleep or have quotas; availability through January 31 cannot be promised without monitoring and appropriate service limits.

## Offer discovery under burst traffic

A shared in-process, read-only projection refreshes pending offers from PostgreSQL every 350 ms, replacing two database queries on every rider poll. On the combined optimization branch, refresh happens in the background only: rider GET never performs a synchronous database refresh. The snapshot derives conservative monotonic expiration deadlines from the database clock; stale nonexpired offers may be shown briefly until refresh, but acceptance never trusts the projection and still locks authoritative rows. A host or DB stall may delay discovery beyond the normal refresh interval. This trades a short discovery delay for far lower database connection pressure. The free single-container deployment caps JVM heap/native thread overhead and Redis memory; these are operational constraints, not changes to business invariants.

## Measured hosting constraint and optimization validation

The deployed baseline at **`75a94b7`** passed a corrected isolated 100-rider/300-order simulation: 13,512 successful HTTP requests, all 300 deliveries verified via authenticated GET, zero errors, zero observed assignment/capacity violations, and zero foreign-cohort accepts. The generator scheduled arrivals over 120 s; all READY by 124.48 s, total completion 162.60 s, dispatch p95 32.079 s. Smaller staged p95 values were 5.685 s (10/30), 9.692 s (25/75), and 5.101 s (corrected 50/150). CPU saturated its 0.15-core allocation; memory peaked at 365 MiB/512 MiB. With the liveness health check there were no restarts in that run. [Staged run](https://github.com/ibrahimBytes/tomato-live/actions/runs/51955481310); [corrected cohort run](https://github.com/ibrahimBytes/tomato-live/actions/runs/51956095270).

Combined optimizations reduce database round trips via transactional dependent CTEs/RETURNING, batch outbox acknowledgments after successful XADD, and consolidate stream wakeups into a single in-process queue drain. Database locking, capacity checks, expiry and recovery invariants remain unchanged. These optimizations passed real PostgreSQL/Redis CI integration tests; no hosted load result is claimed for the newer variant yet. Hosted M7 is a labeled fallback while the provider key is pending. Free hosting cannot guarantee availability through 31 January.

## Opt-in single-instance idle operation

Set `IDLE_AWARE_ENABLED=true` only for one app instance that is the sole writer of dispatch orders, offers, jobs and outbox rows. Each scheduler starts in recovery mode on process startup. The job lane sleeps only after a successful database check finds no jobs, including future-due offer expiration; the outbox lane sleeps only after no unpublished rows remain; offer discovery sleeps when its successful pending-offer query is empty. A monotonic generation counter is incremented after committed READY, terminal status, offer creation and assignment; a signal invalidates any concurrent empty-query proof. Ambiguous transaction completion also signals conservatively. HTTP handlers only publish this local wake, never perform dispatch. All pending work remains on normal polling cadence with authoritative row locks and database expiry. Idle gate checks themselves do not touch PostgreSQL or Redis.

For this single-process free deployment, use `DB_MIN_IDLE=0`, `DB_KEEPALIVE_MS=0`, `DB_IDLE_TIMEOUT_MS=60000` to let Hikari close unused connections, and a liveness-only health probe. Active dispatch jobs/outbox events, authenticated requests and active SSE connections legitimately use database resources; an abandoned READY order will not be silently dropped to save quota. External SQL writers and multi-instance deployment require polling mode (default) or an additional durable inter-instance wake mechanism. A crash restarts with all gates active and recovers persisted work. Budget and cloud sleep behavior still require measurement with the actual host and are not guaranteed.