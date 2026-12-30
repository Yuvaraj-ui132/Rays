# Rays Gateway Design

Rays is a **test-mode-only** payment gateway with **fake money**. It contains the `payments` service and the `simulator` service extracted from [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay). It never handles real card numbers or bank details.

## 1. Goals and non-goals

Goals
- Run the core payment flow: create, confirm, authorize (via simulator callback), capture, fail, and full refund.
- Keep money records consistent: integer paise only, balanced double-entry journals in LedgerGuard, idempotency keys on writes, and no lost outbox rows.
- Start locally with Docker Compose without needing Hookmend or a dashboard.

Non-goals
- Real money, real cards, real bank or UPI integrations.
- Webhook delivery runtime, demo merchant receiver, or web dashboard (those live in [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) and [hookmend](https://github.com/Yuvaraj-ui132/hookmend)).
- Multiple currencies, tax, partial refunds, payouts to real banks, or Kafka.

## 2. Components in scope

| Component | Location | Tech | Responsibility |
| --- | --- | --- | --- |
| **Payments service** | `services/payments` | Java 21, Spring Boot `4.2.1`, PostgreSQL, Flyway (`V1`–`V7`) | Public `/v1` API (payments, checkout sessions, fees, admin & hash-chained audit log), merchant API keys, payment state machine, idempotency, LedgerGuard client, simulator client, and transactional outbox. |
| **Hosted checkout** | `services/checkout` | Node 20, Express 5, React 18, Vite 6.4.6 | Customer-facing hosted checkout page (`/c/:token`) with strict CSP, no card-number inputs, sandbox UPI QR page, and polling over HMAC-signed `/internal/checkout/*`. |
| **Simulator** | `services/simulator` | Node 20, Express 5 | Acts as the bank: runs configurable test scenarios and sends HMAC-signed authorization callbacks to `payments`. |
| **LedgerGuard** (external image) | `ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1` | Java 21, Spring Boot, PostgreSQL | Double-entry ledger core consumed over REST. Not copied into this repo. |
| **Hookmend** (external, optional) | `hookmend v2.1.1` | Node 20, Express 5, MongoDB, Redis | Optional webhook delivery gateway used in [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) and tested in CI against `v2.1.1` (`a2dc64e9be032fdb1e5d35847e9807607320454e`). Not started by Rays Compose. |

## 3. Money rules

- Amounts are integers in the smallest unit (paise), stored as `BIGINT`. No floating-point numbers.
- One currency in v1: `INR`. The currency code is stored on every record.
- Every LedgerGuard journal has at least two postings and debits equal credits.
- Ledger entries are append-only. Refunds create reversing entries instead of updating or deleting rows.
- Capture takes a fake 2% platform fee, rounded half up in integer paise (`(amountPaise * 2 + 50) / 100`). With `fee_payer: "merchant"` (default), the customer pays `amountPaise` and the merchant receives `amountPaise - feePaise`; with `fee_payer: "customer"`, the customer pays `amountPaise + feePaise` and the merchant receives `amountPaise`.

## 4. Payment state machine

States: `created`, `authorized`, `captured`, `failed`, `refunded`.

Allowed transitions:
- `created` -> `authorized`
- `created` -> `failed`
- `authorized` -> `captured`
- `authorized` -> `failed`
- `captured` -> `refunded` (full refund only)

`failed` and `refunded` are terminal. Any other transition returns `409`. Every transition writes an audit row in `payment_events` in the same database transaction as the state change, and a PostgreSQL trigger enforces the same rules.

## 5. How Payments talks to LedgerGuard

- **Service auth:** LedgerGuard `v1.0.1` has no token endpoint for service-to-service auth in cloud mode, so `payments` signs 60-second HS256 JWTs with `JWT_SECRET` (`LEDGER_JWT_SECRET`) and issuer `ledgerguard`.
- **Accounts:** Deterministic codes created on startup or on first merchant use:
  - `RAYSPAY-CLEARING` (`ASSET`)
  - `RAYSPAY-FEES` (`REVENUE`)
  - `RAYSPAY-MERCHANT-<merchantId>` (`LIABILITY`)
- **Capture:** `POST /api/v1/journals` with `entryType: PAYMENT`, deterministic `Idempotency-Key` and `referenceId` set to `capture:<paymentId>`:
  - `DEBIT` `RAYSPAY-CLEARING` for the gross amount
  - `CREDIT` `RAYSPAY-MERCHANT-<merchantId>` for the net amount
  - `CREDIT` `RAYSPAY-FEES` for the fee (omitted if fee is `0`)
  - `payments` stores the returned `journalEntryId`.
- **Refund:** Two-step reversal on LedgerGuard:
  1. `rayspay-payments` (`OPS_MAKER`) requests reversal with reason `refund:<paymentId>`.
  2. `rayspay-sandbox-approver` (`OPS_CHECKER`, or `SENIOR_CHECKER` above `500000` paise) approves with `Idempotency-Key: refund:<paymentId>`.
  - Automatic approval by a second service identity is a sandbox simplification, not real four-eyes control.
- See [docs/LEDGER-CONTRACT.md](./LEDGER-CONTRACT.md) for the exact request/response contract.

## 6. How Payments talks to the Simulator

- `payments` calls `POST /v1/authorize` on `simulator` signed with `SIMULATOR_SHARED_SECRET` (`HMAC-SHA256("<timestamp>.<requestId>.<rawBody>")`).
- Supported scenarios: `success`, `insufficient_funds`, `bank_timeout`, `late_callback`, `duplicate_callback`, `out_of_order`, and seeded `random`.
- `simulator` sends callbacks to `POST /internal/processor-events` on `payments` signed with `PAYMENTS_PROCESSOR_SECRET` (`HMAC-SHA256("<timestamp>.<eventId>.<rawBody>")`, headers `X-Rayspay-Timestamp` and `X-Rayspay-Signature`, 5-minute timestamp window, checked over raw bytes before parsing).
- Duplicate `eventId`s are ignored. Callbacks for payments no longer in `created` are recorded and answered `200 {"result":"ignored"}`.
- Pending callbacks live in memory and are lost if the simulator restarts.
- `confirm` and checkout start commit a durable `auth_dispatch_requests` row first and call the simulator outside any DB transaction. A failed `confirm` (`503`) is **still retried automatically in the background** by `AuthDispatchWorker` and **may authorize later**. If retries are exhausted (`AUTH_DISPATCH_MAX_ATTEMPTS`), the payment is marked `failed` (`authorization_dispatch_exhausted`) **even if the simulator actually received the request** (for example, when its response was lost before the callback arrived). Any later callback is recorded and ignored without double-authorizing.
- See [docs/SIMULATOR.md](./SIMULATOR.md).

## 7. How Payments talks to Hookmend (optional)

- Every state change writes an outbox row into `outbox_events` in the same database transaction.
- When `OUTBOX_RELAY_ENABLED=false` (the default in Rays Compose), `payments` starts normally without Hookmend and leaves rows as `PENDING` in `outbox_events`.
- When Hookmend (`v2.1.1`) is running and `OUTBOX_RELAY_ENABLED=true`, `OutboxRelay` claims `PENDING` rows with `FOR UPDATE SKIP LOCKED` and posts them to `POST /ingest/m-<merchantId>` on Hookmend with `x-gateway-timestamp` (integer ms, `±300 s`), `x-gateway-delivery-id` (matching `^[A-Za-z0-9_-]{8,128}$`), and `x-gateway-signature` (`"sha256=" + hex HMAC-SHA256(secret, "${timestampMs}.${deliveryId}.${rawBody}")`). JSON bodies carry a string `event` field. `200` = accepted or duplicate, `401` = bad signature or replay, other `4xx` = rejected.
- Webhook registration, delivery retries, and the demo merchant receiver are shown in [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay). See [docs/WEBHOOKS.md](./WEBHOOKS.md) for the contract.

## 8. API and idempotency

- Merchant endpoints require a `rk_test_...` bearer API key (`POST /v1/payments`, `POST /v1/payments/{id}/confirm`, `POST /v1/payments/{id}/capture`, `POST /v1/payments/{id}/refunds`, `GET /v1/payments/{id}`, `GET /v1/payments`).
- Write endpoints require `Idempotency-Key`: scoped per `(merchant_id, key)`, enforced with a unique database constraint, replays stored response on identical body, returns `422` on changed body, `409` while in flight, expires after 24 hours.
- Errors return `{ code, message, requestId }` with no stack traces.
- See [docs/API.md](./API.md).

## 9. Security rules

- Merchant API keys use prefix `rk_test_`, are shown once, and are stored only as hashes.
- Best-effort Luhn check rejects card-like 13–19 digit strings.
- Rate limits per IP (`PAYMENTS_RATE_LIMIT_IP_PER_MINUTE`, default `300`), separate ceiling for signed callbacks (`PAYMENTS_RATE_LIMIT_CALLBACK_PER_MINUTE`, default `1200`), and per API key (`PAYMENTS_RATE_LIMIT_KEY_PER_MINUTE`, default `60`), plus request body size limits.
- Secrets come only from environment variables; shared startup validation (`SecretValidator` / `requireStrongSecret`) fails closed if any secret is blank, shorter than 32 UTF-8 bytes, `change-me`, `replace_with_*`, or contains `example`/`placeholder`.
- `WebhookUrlValidator` blocks localhost, internal/local domains, userinfo, and private/loopback/link-local/metadata/CGNAT/multicast/reserved IPv4 (including decimal/octal/hex/shorthand encodings) and IPv6 literals when insecure webhooks are disabled (DNS resolution/pinning runs in Hookmend delivery).
- Failed `X-Admin-Token` attempts are coalesced in memory per client IP per rolling minute into a single `admin.auth_failed` audit row (`clientIp`, `count`, `suppressed`) without taking the global advisory lock on every attempt.
- PostgreSQL runs LedgerGuard and `payments` in separate databases with separate roles.
- Dependencies are checked by Dependabot and CodeQL; GitHub Actions are pinned to full commit SHAs with read-only permissions (except `packages: write` in the tag-only release job).

## 10. Known limitations

### Non-transactional outbound HTTP (`V8` + `V9`)

As of Flyway `V8` and `V9`, **none** of the outbound HTTP paths (`OutboxRelay`, webhook register/delete sync, `confirm`, checkout start, capture, auto-capture, and refund) hold PostgreSQL transactions or row locks during outbound HTTP calls. They use short claim/finalize transactions with leased intent tables (`outbox_events`, `webhook_sync_ops`, `auth_dispatch_requests`, `ledger_ops`) and linearizable batch lease renewal.

Important operational notes:
- **Async completion after `503`:** A `confirm`, `capture`, or `refund` request that returns `503` (`PAYMENT_PROCESSOR_UNAVAILABLE` / `PAYMENT_LEDGER_UNAVAILABLE`) leaves its durable row `PENDING` and **may complete later** in the background via `AuthDispatchWorker` or `LedgerOpWorker`.
- **`NEEDS_REVIEW` blocks further ops:** Unknown LedgerGuard outcomes or non-ledger-call failures (DB write, account creation, response parsing) exhausted past `LEDGER_OPS_MAX_ATTEMPTS`, unexpected `409` responses, or permanent errors after a reversal request exists move to `NEEDS_REVIEW` (never `FAILED`). If the DB itself is unavailable while recording a failure, lease expiry recovers the op. Inspect, retry, or close via `GET /v1/admin/ledger-ops`, `POST /v1/admin/ledger-ops/{id}/retry`, and `POST /v1/admin/ledger-ops/{id}/close` (Flyway `V10`, mandatory reason, atomic `ledger_op.closed` audit entry). Closing does **not** call LedgerGuard or mutate `payments.status`; operators must verify LedgerGuard state first.
- **Exhausted confirm retries:** If `auth_dispatch_requests` exhausts retries, the payment is marked `failed` (`authorization_dispatch_exhausted`) even if the simulator received the request.
- **No `by-reference` lookup in LedgerGuard:** `LedgerClient` does not add or call any `by-reference` lookup endpoints; an unexpected `409` on capture moves directly to `NEEDS_REVIEW`.
- **Shared Hookmend ingest secret:** All merchant sources share one ingest secret env var (zero-downtime rotation documented in [docs/WEBHOOKS.md](./WEBHOOKS.md)).
- **Sandbox reversal approver:** Automatic approval by `rayspay-sandbox-approver` satisfies LedgerGuard's distinct-identity check for test mode only, not real four-eyes control.
- **Test mode only:** Fake money only; not audited or intended for real payment card or bank data.
