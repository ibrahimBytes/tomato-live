# Tomato Live — order dispatch and tracking backend

Java 21 / Spring Boot modular monolith implementing an order lifecycle, payment verification, background dispatch, rider location tracking and grounded support. Built as an AI-assisted India AI Open Round 2 project. No frontend.

## Running locally

Prerequisites: Java 21 + Maven 3.9, Docker for PostgreSQL / Redis and Testcontainers.

```bash
cp .env.example .env
docker compose up --build
```

Open `http://localhost:8080/docs` (Swagger UI), `/v3/api-docs` (OpenAPI JSON), and `/actuator/health`.

For an IDE workflow, start the data stores with `docker compose up -d postgres redis`, export the environment variables from your edited .env, and use `mvn spring-boot:run`. Local defaults are not production credentials.

## API guide

All authenticated endpoints require `Authorization: Bearer <JWT>`. JSON error response is `{"error":{"code":"...","message":"..."}}`. Identifiers are UUIDs. Monetary values have up to two decimal places. Coordinates are degrees (lat/lng).

| Method / route | Role | Body / result |
| --- | --- | --- |
| POST /api/eval/actors | evaluation only | `{"riders":2,"restaurants":1,"customers":1,"near":{"lat":13.6288,"lng":79.4192},"rider_capacity":2}` → `{"riders":[{"id":"…","token":"…","capacity":2}],"restaurants":[{"id":"…","token":"…"}],"customers":[{"id":"…","token":"…"}]}` |
| POST /api/orders | customer | `Idempotency-Key` required. `{"restaurant_id":"…","total":249.00,"pickup":{"lat":13.6288,"lng":79.4192},"dropoff":{"lat":13.633,"lng":79.422}}`. Returns order id, status, total, details. Same key/same normalized payload returns existing order; different payload is 409. |
| POST /api/orders/{id}/status | authorized owner/admin | `{"status":"ACCEPTED"}` etc. |
| POST /api/riders/{id}/location | owning rider | `{"lat":13.6289,"lng":79.4193}` |
| GET /api/riders/{id}/offers | owning rider | `{"offers":[{"offer_id":"…","order_id":"…"}]}` |
| POST /api/riders/{id}/offers/{offerId}/accept | owning rider | No body. Returns accepted offer details; conflict if expired, assigned or capacity exhausted. |
| GET /api/orders/{id} | customer, restaurant, assigned/offered rider, admin | Order with id, status, total and authorized details. |
| GET /api/orders/{id}/track | owning customer or admin | SSE snapshot and tracking events. |
| POST /api/payments/webhook | signed mock provider | `{"id":"evt-123","type":"payment.succeeded","data":{"order_id":"…","amount":249.00}}` plus X-Signature. |
| POST /api/support/ask | owning customer or admin | `{"order_id":"…","question":"why is my order late?"}` → grounded answer, status, ETA, delay reason, model_used/tool_used. |

The brief does not fully specify the order-create/status/location/support body shapes. The documented shapes above are selected defaults; common camelCase, flat/nested coordinates and amount aliases are supported for order creation.

### Example flow

1. Enable synthetic evaluation fixture via `EVAL_ENABLED=true`, call `/api/eval/actors`; keep the returned tokens private.
2. Customer creates order with an idempotency key. Generate webhook signature: timestamp in Unix seconds, lower-case HMAC-SHA256 hex using the secret and exact UTF-8 body bytes prefixed with `<timestamp>.`. Header format: `X-Signature: t=<seconds>,v1=<hex>`. Production secrets are env-only; evaluation mock secret must be `whsec_aiopen_r2_test`.
3. Restaurant changes order to ACCEPTED only after verified payment, then READY. READY commits a durable queue job and outbox row atomically. HTTP does not dispatch.
4. Rider publishes position, polls offers, accepts within 30 seconds. Rider changes assigned order to PICKED_UP then DELIVERED. Customer can cancel before pickup; restaurant may cancel before pickup; terminal states cannot transition.
5. Customer follows live stream: `curl -N -H "Authorization: Bearer $CUSTOMER_TOKEN" http://localhost:8080/api/orders/$ORDER_ID/track`. An initial event and changed snapshots include location, status, approximate ETA and delay classification.

### Production-aware security

The public evaluation hook must be enabled for the competition environment; do not load real customer data there, and disable the hook afterward. Use a fresh strong JWT secret, TLS database/Redis connections, and hosted HTTPS. For non-evaluation provisioning, set a high-entropy `ADMIN_BOOTSTRAP_SECRET`, POST `/api/auth/admin/token` with `X-Admin-Bootstrap`, then use its admin JWT to POST `/api/admin/actors` with `{"role":"RIDER","capacity":2}`. Consumer credential/login integration is out of scope; no production identity provider is included.

### Tests & load simulator

```bash
mvn verify
python3 scripts/simulator.py --base-url http://localhost:8080 --riders 100 --orders 300 --seconds 120
```

Testcontainers tests require a Docker-capable host. External integration tests are restricted to a **disposable** PostgreSQL/Redis instance (they truncate test tables). See source for `TOMATO_TEST_EXTERNAL` and `TEST_DATABASE_URL` configuration. Simulator uses fictional actors and creates traffic. Do not run against real customers or unapproved third-party services.

AI support uses a configured OpenAI-compatible model with a forced tool invocation and a server-side authoritative result. Set `AI_API_KEY`, `AI_BASE_URL`, and `AI_MODEL` for real calls. Without a key the same authenticated tool supplies facts via an explicitly marked deterministic fallback; this is not a live model test.

## Measured load baseline (hosted, 26 December 2026)

The following results are for **deployed baseline commit `75a94b7`**, not the newer optimization branch. The synthetic cohorts were isolated and independently checked through authenticated GET:

| Riders / orders | Dispatch p95 |
| --- | ---: |
| 10 / 30 | 5.685 s |
| 25 / 75 | 9.692 s |
| 50 / 150 (corrected cohort) | 5.101 s |
| 100 / 300 (corrected cohort) | 32.079 s |

The full 100-rider / 300-order run scheduled arrivals over 120 seconds, completed READY by 124.48 s, and completed delivery and verification in 162.60 s. All 13,512 HTTP requests succeeded, with 300 deliveries independently verified by authenticated GET, zero observed assignment/capacity violations, no errors, and no foreign-cohort accepts. The free Render instance's 0.15 CPU allocation was saturated; memory peaked at 365 MiB of 512 MiB. After switching to the liveness health check, there were no restarts in this measured run. This is not a guarantee of 2-minute end-to-end completion or later availability.

Evidence: [staged baseline run](https://github.com/ibrahimBytes/tomato-live/actions/runs/51955481310) and [corrected cohort run](https://github.com/ibrahimBytes/tomato-live/actions/runs/51956095270). The combined optimization branch reduces SQL round trips for dispatch, order creation/transitions and payment, coalesces Redis Stream wakeups, batches outbox acknowledgments, and keeps offer discovery DB-free on the request path. Its code passed CI (including real PostgreSQL/Redis race and expiry tests); hosted throughput for that variant is pending and must not be inferred from the baseline. The M7 hosted path remains a labeled factual fallback until a real model key is configured and tested. Free Render hosting has no guaranteed uptime through 31 January.

### AI assistance / walkthrough

AI coding tools were used to implement modules, generate tests, review concurrency logic, and prepare docs. Human review of the implementation and independent walkthrough are required. This file does not attest that the participant personally verified any untested endpoint, deployment, or code. See [ARCHITECTURE.md](ARCHITECTURE.md) for the invariants and limitations.

For a small isolated hosted evaluation container, set `REDIS_EMBEDDED=true` to run a real, loopback-only Redis process inside the Docker image (ephemeral; PostgreSQL outbox/jobs/locations recover state). This is not recommended for multi-instance production and does not replace an independently managed Redis service. Configure PostgreSQL separately, with its own durable database. Never use Trimly's database or Redis namespace for this project.
