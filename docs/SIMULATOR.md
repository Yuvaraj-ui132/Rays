# Payment Simulator (`services/simulator`)

> **TEST MODE ONLY — FAKE MONEY.** Simulates synthetic payment processor authorization callbacks. Never enter real card numbers or bank details.

Node 20 / Express 5 (ESM) service on the internal Docker Compose network (not published to the host). Only `services/payments` calls it.

## Dependencies

- **`express` (runtime):** HTTP server and routing, matching `services/gateway`'s Express 5 stack.
- **`express-rate-limit` (runtime):** Bounded per-IP rate limiting on `POST /v1/authorize` (`SIMULATOR_RATE_LIMIT_PER_MINUTE`, default `600`). Because `services/payments` is the single HTTP client calling the simulator, this limit applies to all authorization traffic collectively from that service; raise it if a test run needs higher burst throughput.
- **`vitest` (dev):** Unit test runner with fake timers for scenario delay and retry verification.

## Endpoints

- `GET /health` → `200 { "status": "UP", "service": "rayspay-simulator" }`
- `POST /v1/authorize` (HMAC-signed, max `16 KB`, strict JSON):
  - Body: `{ "paymentId": "<UUID>", "amountPaise": <integer > 0>, "scenario": "<name>" }`
  - Rejects unknown fields (`400`), oversized bodies (`413`), and Luhn-valid 13–19 digit strings in non-UUID fields (`422`).
  - Deduplicates by `paymentId`: first request returns `202 { "result": "accepted", "paymentId": "..." }`; repeat returns `200 { "result": "already_requested" }` and schedules nothing.

## Scenarios & Configurable Delays

| Scenario | Behavior | Delay Env Var (Default) |
| --- | --- | --- |
| `success` | Sends `authorization_succeeded` | `SIMULATOR_DELAY_SUCCESS_MS` (`300 ms`) |
| `insufficient_funds` | Sends `authorization_failed` (`reason: "insufficient_funds"`) | `SIMULATOR_DELAY_INSUFFICIENT_FUNDS_MS` (`300 ms`) |
| `bank_timeout` | Silent delay, then `authorization_failed` (`reason: "bank_timeout"`) | `SIMULATOR_DELAY_BANK_TIMEOUT_MS` (`30000 ms`) |
| `late_callback` | Sends `authorization_succeeded` after long delay | `SIMULATOR_DELAY_LATE_CALLBACK_MS` (`8000 ms`) |
| `duplicate_callback` | Sends `authorization_succeeded` twice with the **same** `eventId` | `SIMULATOR_DELAY_DUPLICATE_GAP_MS` (`200 ms`) |
| `out_of_order` | Sends `authorization_succeeded`, then a separate `authorization_failed` (ignored by payments) | `SIMULATOR_DELAY_OUT_OF_ORDER_GAP_MS` (`250 ms`) |
| `random` | Deterministic pick from weighted scenarios (`success: 85`, `insufficient_funds: 8`, `bank_timeout: 4`, `duplicate_callback: 3`) as a pure function of `(SIMULATOR_SEED, paymentId)` | Uses selected scenario's delay |

## Signing & Callback Delivery

- **Inbound (`payments` → `simulator`):** `HMAC-SHA256("<timestamp>.<requestId>.<rawBody>")` keyed with `SIMULATOR_SHARED_SECRET` (headers `X-Rayspay-Timestamp`, `X-Rayspay-Request-Id`, `X-Rayspay-Signature`), verified in constant time over raw bytes before JSON parsing (`±300 s` window).
- **Outbound (`simulator` → `payments` `POST /internal/processor-events`):** `HMAC-SHA256("<timestamp>.<eventId>.<rawBody>")` keyed with `PAYMENTS_PROCESSOR_SECRET` (headers `X-Rayspay-Timestamp`, `X-Rayspay-Signature`).
- **Deterministic `eventId`:** SHA-256-derived v5 UUID from `(paymentId, eventType)`, so retries and `duplicate_callback` deliver the identical event.
- **Retries:** Exponential backoff with jitter (max `6` attempts) on network errors, `429`, and `5xx`. Other `4xx` responses (including `401` and `404`) are permanent: logged (status only, no secrets/bodies) and dropped.
- **Fail-closed startup:** Crashes immediately if `SIMULATOR_SHARED_SECRET` or `RAYS_PROCESSOR_SECRET` (fallback: `PAYMENTS_PROCESSOR_SECRET`) is missing, shorter than 32 bytes, or equals `change-me`.

## Known Limits

- **In-memory pending callbacks:** Scheduled callbacks are stored in memory. If the simulator restarts, pending callbacks are lost; a payments-side sweeper for stale `created` payments is planned later.
- **Background retry after failed confirm:** Because `services/payments` commits a durable `auth_dispatch_requests` row before calling `/v1/authorize`, a `confirm` that returns `503` is **still retried in the background** and **may authorize later**. If dispatch retries are exhausted, payments marks the payment `failed` (`authorization_dispatch_exhausted`) **even if the simulator received the request**; late callbacks arriving afterward are recorded and ignored.
- **Bounded deduplication window (`SIMULATOR_MAX_TRACKED_PAYMENTS`, default `100000`):** Tracked `paymentId`s live in a bounded FIFO set that evicts the oldest entries first to cap memory. A payment evicted from the set may be accepted for authorization again, which is acceptable because `services/payments` only confirms payments currently in `created`.
- **Single-client rate limit (`SIMULATOR_RATE_LIMIT_PER_MINUTE`, default `600`):** Because `services/payments` is the only client calling `/v1/authorize`, the per-IP limiter caps total aggregate authorization requests per minute from that instance.
- **Best-effort card guard:** Like `services/payments`, the Luhn check is a test-mode safeguard, not a security control.
