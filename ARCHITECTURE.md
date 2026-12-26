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

A shared in-process, read-only projection refreshes pending offers from PostgreSQL every 350 ms, replacing two database queries on every rider poll. Its freshness is bounded, with single-flight refresh on startup or after 3 seconds, retaining only nonexpired cached entries on transient failures. Offer expiry is filtered on read; acceptance never trusts the projection and still locks authoritative rows. This trades a short discovery delay for far lower database connection pressure. The free single-container deployment caps JVM heap/native thread overhead and Redis memory; these are operational constraints, not changes to business invariants.
