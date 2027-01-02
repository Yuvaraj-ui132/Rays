# Rayspay Payments API (`v1`)

> **TEST MODE ONLY — FAKE MONEY.** Never send real card numbers, real bank details, or production credentials.

All `/v1/**` merchant endpoints require `Authorization: Bearer <token>`, accepting either a merchant API key (`rk_test_...`, obtained from `POST /internal/merchants` or `POST /v1/admin/merchants`) or a merchant session token (`rs_test_...`, obtained from `POST /v1/auth/signup` or `POST /v1/auth/login`), and return JSON. Every response includes `X-Request-Id`. Errors always follow `{ "code": "...", "message": "...", "requestId": "..." }` with no stack traces.

Rate limits are **single-instance and in-memory** (default `300/min` per IP before authentication, `1200/min` per IP for signed callbacks `/internal/processor-events` and `/internal/checkout/*` via `PAYMENTS_RATE_LIMIT_CALLBACK_PER_MINUTE`, and `60/min` per API key prefix or session token prefix after authentication; `429` includes `Retry-After`). Public auth endpoints enforce additional brute-force limits (default `5/min` per IP on signup, `10/min` per IP and `5/min` per normalized email on login).

---

## Merchant Auth (`/v1/auth`)

> No email verification or password reset in Step 1 (test mode / localhost). Passwords are hashed with **bcrypt** (`PAYMENTS_AUTH_BCRYPT_STRENGTH`, default `12`) and session tokens (`rs_test_<base64url>`) are stored only as SHA-256 hashes with expiry (`PAYMENTS_AUTH_SESSION_TTL_HOURS`, default `24`). Plaintext passwords and session tokens are never logged.

### Signup — `POST /v1/auth/signup`

Creates a merchant account, owner user (`merchant_users`, unique case-insensitive `email_norm`), and initial session token (`merchant_sessions`). **Disabled by default** (`PAYMENTS_AUTH_SIGNUP_ENABLED=false`) — returns `403 SIGNUP_DISABLED` when off.

- **Body (strict allowlist; unknown fields rejected with `400`):**
  - `businessName` (required string, trimmed, `1–255` chars)
  - `email` (required valid email, trimmed, `3–255` chars; unique case-insensitively)
  - `password` (required string, `10–72` UTF-8 bytes)
- **Responses:**
  - `201 Created`: `{ "merchantId", "businessName", "email", "sessionToken": "rs_test_...", "expiresAt", "createdAt" }`
  - `403 SIGNUP_DISABLED`: public signup is turned off
  - `409 EMAIL_ALREADY_EXISTS`: duplicate email (case-insensitive)
  - `429 RATE_LIMIT_EXCEEDED`: exceeded `PAYMENTS_AUTH_SIGNUP_IP_PER_MINUTE` (default `5/min`)

### Login — `POST /v1/auth/login`

Authenticates an existing merchant user and returns a fresh session token (`rs_test_...`). Works even when public signup is disabled. Missing emails, wrong passwords, and disabled merchants all execute a bcrypt check (dummy hash when needed) and return the **exact same** `401 INVALID_CREDENTIALS` response.

- **Body:** `{ "email": "...", "password": "..." }`
- **Responses:**
  - `200 OK`: `{ "merchantId", "businessName", "email", "sessionToken": "rs_test_...", "expiresAt" }`
  - `401 INVALID_CREDENTIALS`: `"Invalid email or password"`
  - `429 RATE_LIMIT_EXCEEDED`: exceeded `PAYMENTS_AUTH_LOGIN_IP_PER_MINUTE` (default `10/min`) or `PAYMENTS_AUTH_LOGIN_EMAIL_PER_MINUTE` (default `5/min`)

### Logout — `POST /v1/auth/logout`

Revokes the caller's active session token (`revoked_at = NOW()`). Requires `Authorization: Bearer rs_test_...` (API keys return `401 UNAUTHORIZED`).

- **Response (`200 OK`):** `{ "revoked": true }`

### Current Merchant — `GET /v1/auth/me`

Returns the authenticated merchant profile. Accepts either a session token (`rs_test_...`) or an API key (`rk_test_...`).

- **Response (`200 OK`):** `{ "merchantId", "name", "displayName", "email", "authType": "session" | "api_key", "status": "active", "createdAt", "expiresAt" }` (`email` is `null` if no user account exists; `expiresAt` is `null` for API keys).

Disabling a merchant (`POST /v1/admin/merchants/{id}/disable`) immediately revokes all active `merchant_sessions` for that merchant; re-enabling does not resurrect revoked sessions.

---

## Endpoints

### Create Payment — `POST /v1/payments`

Creates a test payment in status `created`, appends an audit row (`from: null` → `to: "created"`, actor `merchant:<id>`), and writes a `payment.created` row to `outbox_events` inside one database transaction.

- **Required headers:**
  - `Authorization: Bearer rk_test_xxx`
  - `Content-Type: application/json`
  - `Idempotency-Key: <1–128 chars matching [A-Za-z0-9_.:-]>`
- **Body (max 16 KB; unknown fields and wrong types rejected with `400`):**
  - `amountPaise` (required integer, `1` to `PAYMENTS_MAX_AMOUNT_PAISE`, default `10000000`)
  - `currency` (optional, must be `"INR"`)
  - `merchantReference` (optional, `1–128` chars matching `[A-Za-z0-9_.:-]`, unique per merchant)
  - `fee_payer` (optional, `"merchant"` or `"customer"`; defaults to `"merchant"`)

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/payments \
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: idem-order-1001" \
  -d '{"amountPaise":10000,"currency":"INR","merchantReference":"order-1001"}'
```

Response (`201 Created`):

```json
{
  "id": "5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "status": "created",
  "amountPaise": 10000,
  "currency": "INR",
  "merchantReference": "order-1001",
  "createdAt": "2026-12-19T03:30:00.123456Z",
  "feePaise": 200,
  "totalPaise": 10000,
  "netToMerchantPaise": 9800,
  "feePayer": "merchant"
}
```

#### Fee Calculation & Rounding Rule

All amounts are integer paise. Platform fee is 2% rounded half up: `feePaise = (amountPaise * 2 + 50) / 100`.

| `fee_payer` | Customer pays (`totalPaise`) | Fee (`feePaise`) | Merchant receives (`netToMerchantPaise`) | Example (`amountPaise = 10000`) |
| --- | --- | --- | --- | --- |
| `"merchant"` (default) | `amountPaise` | `(amountPaise * 2 + 50) / 100` | `amountPaise - feePaise` | `10000` / `200` / `9800` |
| `"customer"` | `amountPaise + feePaise` | `(amountPaise * 2 + 50) / 100` | `amountPaise` | `10200` / `200` / `10000` |

When `amountPaise < 25`, `feePaise` rounds to `0` and the platform fee leg is omitted from the ledger journal (2-leg journal). The four fee fields (`feePaise`, `totalPaise`, `netToMerchantPaise`, `feePayer`) are additive on payment, capture, and refund responses; omitting `fee_payer` preserves previous behavior.

### Confirm Payment — `POST /v1/payments/{id}/confirm`

Requests simulated authorization from `services/simulator` for a payment in status `created`. Does **not** change payment status synchronously; status transitions only when the simulator's signed callback arrives at `POST /internal/processor-events`.

- **Required headers:** `Authorization: Bearer rk_test_xxx`, `Idempotency-Key`
- **Optional JSON body:** `{ "testScenario": "success" | "insufficient_funds" | "bank_timeout" | "late_callback" | "duplicate_callback" | "out_of_order" | "random" }` (empty body or `{}` defaults to `"success"`; unknown fields or values return `400`).

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/payments/5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11/confirm \
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: confirm-order-1001" \
  -d '{"testScenario":"success"}'
```

Response (`202 Accepted`):

```json
{
  "paymentId": "5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "status": "created",
  "message": "authorization requested"
}
```

> **Retry & failure behavior:** `confirm` commits a durable `auth_dispatch_requests` row before calling the simulator outside any DB transaction. Even if a `confirm` call returns `503 PAYMENT_PROCESSOR_UNAVAILABLE`, the dispatch row remains `PENDING` and **is still retried automatically in the background** by `AuthDispatchWorker` — so the payment **may still authorize later** (and retrying with the same `Idempotency-Key` also works safely). Once `AUTH_DISPATCH_MAX_ATTEMPTS` is exhausted, the worker marks the dispatch `DEAD_LETTER` and transitions the payment from `created` to `failed` (`reason: "authorization_dispatch_exhausted"`) **even if the simulator actually received the request** (for example, if the response timed out or was lost and the callback has not arrived yet). Any subsequent late callback is recorded and ignored by `POST /internal/processor-events` without double-authorizing.

### Capture Payment — `POST /v1/payments/{id}/capture`

Moves an `authorized` payment to `captured` by posting a single balanced `PAYMENT` journal to LedgerGuard `v1.0.1` (`Idempotency-Key` and `referenceId` set to `capture:<paymentId>`):
- `DEBIT` customer clearing (`ASSET`) for `totalPaise`
- `CREDIT` merchant payable (`LIABILITY`) for `netToMerchantPaise`
- `CREDIT` platform fees (`REVENUE`) for `feePaise` (omitted when `feePaise == 0`, producing a 2-leg journal)

See **Fee Calculation & Rounding Rule** above for `"merchant"` vs `"customer"` fee modes.

- **Required headers:** `Authorization: Bearer rk_test_xxx`, `Idempotency-Key`
- **Body:** Optional (empty or `{}`; any unknown fields are rejected with `400`).

> **Async retry & `503` behavior:** Capture saves an immutable snapshot in `ledger_ops` (amount, fee, accounts, idempotency key `capture:<paymentId>`) before calling LedgerGuard outside any DB transaction. A **`503 PAYMENT_LEDGER_UNAVAILABLE`** response (`429`, `408`, `5xx`, timeout, or IO error) leaves the op `PENDING` and **it may still complete later** in the background via `LedgerOpWorker` (honouring `Retry-After` when present). Unknown outcomes exhausted past `LEDGER_OPS_MAX_ATTEMPTS` — or unexpected `409` responses — move to `NEEDS_REVIEW` (never `FAILED`), blocking new ops on that payment until inspected and retried by an admin.
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Idempotency-Key: cap-order-1001"
```

Response (`200 OK`):

```json
{
  "id": "5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "status": "captured",
  "amountPaise": 10000,
  "feePaise": 200,
  "netPaise": 9800,
  "currency": "INR",
  "merchantReference": "order-1001",
  "ledgerCaptureJournalId": "a7d1a9f0-2e11-4f3b-8e2a-5b0c7c7e2e5a",
  "updatedAt": "2026-12-19T03:31:00.123456Z",
  "totalPaise": 10000,
  "netToMerchantPaise": 9800,
  "feePayer": "merchant"
}
```

### Refund Payment — `POST /v1/payments/{id}/refunds`

Executes a full refund of a `captured` payment via LedgerGuard's two-step reversal workflow (request by `rayspay-payments`, approval by `rayspay-sandbox-approver` with deterministic approval `Idempotency-Key` `refund:<paymentId>`). All capture journal legs are reversed, returning the full `totalPaise` that the customer paid.

- **Required headers:** `Authorization: Bearer rk_test_xxx`, `Idempotency-Key`
- **Body:** Optional (empty or `{}`; any unknown fields are rejected with `400`).

> **Async retry & `503` behavior:** Refund saves an immutable snapshot in `ledger_ops` (amount, fee, capture journal ID, reason, idempotency key `refund:<paymentId>`) and checkpoints `reversal_request_id` after step 1 so retries never change the request ID. A **`503 PAYMENT_LEDGER_UNAVAILABLE`** response leaves the op `PENDING` and **it may still complete later** in the background via `LedgerOpWorker`. Unknown outcomes exhausted past `LEDGER_OPS_MAX_ATTEMPTS`, unexpected `409` responses, or permanent errors **after** a reversal request exists move to `NEEDS_REVIEW` (never `FAILED`), blocking new ops on that payment until reviewed by an admin.
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Idempotency-Key: ref-order-1001"
```

Response (`201 Created`):

```json
{
  "id": "5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "status": "refunded",
  "amountPaise": 10000,
  "currency": "INR",
  "merchantReference": "order-1001",
  "ledgerCaptureJournalId": "a7d1a9f0-2e11-4f3b-8e2a-5b0c7c7e2e11",
  "ledgerRefundJournalId": "b8e2b0a1-3f22-4a4c-9f3b-6c1d8e9f3f6b",
  "updatedAt": "2026-12-19T03:32:00.123456Z",
  "totalPaise": 10000,
  "feePaise": 200,
  "netToMerchantPaise": 9800,
  "feePayer": "merchant"
}
```

### Processor Event Callback (Internal) — `POST /internal/processor-events`

Receives HMAC-signed authorization outcomes from the simulator. Not reachable with a merchant API key or admin token.

- **Required headers:**
  - `Content-Type: application/json`
  - `X-Rayspay-Timestamp`: Unix epoch seconds (must be within `±300` seconds)
  - `X-Rayspay-Signature`: lowercase hex `HMAC-SHA256("<timestamp>.<eventId>.<rawBody>")` keyed with `PAYMENTS_PROCESSOR_SECRET`, verified against the raw body bytes before parsing
- **Body:** `{ "eventId": "<UUID>", "paymentId": "<UUID>", "type": "authorization_succeeded" | "authorization_failed", "reason": "<optional, max 200 chars>" }`. Unknown fields rejected with `400`; string fields checked by `RealCardDataGuard`.
- **Deduplication & state handling:** Deduplicated by `eventId` in `processor_events` (replays return the stored response). Events for payments no longer in `created` are recorded and return `200 {"result":"ignored"}` without moving money or changing state. Unknown `paymentId` returns `404`.

### Webhook Endpoints — `/v1/webhook-endpoints`

Register, list, and deactivate the merchant's webhook destination (one active endpoint per merchant in `v1`). Backed by `hookmend` `v2.1.1` sources (`m-<merchantId>`). See [docs/WEBHOOKS.md](./WEBHOOKS.md) for event payloads, SSRF rules, and signature verification.

- `POST /v1/webhook-endpoints` (`Authorization: Bearer rk_test_xxx`, `Idempotency-Key`, body `{"url":"https://..."}`): returns `201` with `{ id, url, active, hookmendSlug, schemaStatus, schemaLastError, createdAt, updatedAt, outgoingSecret }` (`503 WEBHOOK_GATEWAY_UNAVAILABLE` if hookmend source upsert fails; nothing stored). Requests `generateOutgoingSecret: true` when creating a new hookmend source; **`outgoingSecret` is returned once** and is never stored in the Rays database (including saved idempotency responses), never logged, and omitted on idempotent replays or when updating an already-existing hookmend source (`409` path — call `/rotate-secret` to obtain a new secret). Draft-07 event schemas are provisioned **outside** the DB transaction; schema errors leave the endpoint active with `schemaStatus: "failed"` and `schemaLastError` set.
- `GET /v1/webhook-endpoints`: returns `200 { "data": [ ... ] }` including `schemaStatus` and `schemaLastError` (never returns `outgoingSecret`).
- `POST /v1/webhook-endpoints/{id}/rotate-secret` (`Authorization: Bearer rk_test_xxx`): rotates the per-merchant outgoing signing secret via hookmend's `POST /api/sources/{slug}/outgoing-secret/rotate` **outside any database transaction** and returns `200 { id, hookmendSlug, outgoingSecret, rotatedAt }` once (`404` for missing or other merchant's endpoint, `409` for inactive endpoint, `503 WEBHOOK_GATEWAY_UNAVAILABLE` on hookmend failure). Never stores or logs the secret.
- `DELETE /v1/webhook-endpoints/{id}`: soft-deactivates endpoint and hookmend source (`404` for missing or other merchant's endpoint).
- `POST /v1/admin/webhooks/backfill-schemas` (`X-Admin-Token`): audited admin endpoint that retries Draft-07 schema provisioning for active endpoints (treats `409 SCHEMA_EXISTS` as success and returns `{ sourcesProcessed, created, alreadyExists, failed }`).

### Get Payment — `GET /v1/payments/{id}`

Returns a single payment belonging to the authenticated merchant. Missing IDs and another merchant's IDs return the exact same `404`.

```bash
curl -sS http://127.0.0.1:8080/v1/payments/5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11 \
  -H "Authorization: Bearer rk_test_xxx"
```

### List Payments — `GET /v1/payments`

Keyset-paginated list (`ORDER BY created_at DESC, id DESC`) scoped to the authenticated merchant.

- **Query parameters (all optional):**
  - `status`: `created`, `authorized`, `captured`, `failed`, or `refunded`
  - `limit`: integer `1`–`100` (default `20`)
  - `cursor`: opaque cursor from the previous response's `nextCursor`

```bash
curl -sS "http://127.0.0.1:8080/v1/payments?status=created&limit=20" \
  -H "Authorization: Bearer rk_test_xxx"
```

Response (`200 OK`):

```json
{
  "data": [],
  "nextCursor": null,
  "hasMore": false
}
```

### Get Merchant Balance — `GET /v1/balances`

Returns only the authenticated merchant's payable balance from LedgerGuard (never the shared global clearing or platform fee accounts).

- **Required headers:** `Authorization: Bearer rk_test_xxx` (missing, malformed, unknown, revoked, or disabled keys return `401 UNAUTHORIZED`).
- **Response (`200 OK`):**
  ```json
  {
    "merchantPaise": 9800,
    "currency": "INR",
    "asOf": "2026-12-27T06:00:00.123456Z"
  }
  ```
- **No ledger account yet:** If the merchant has never captured a payment (`ledger_account_id` is `NULL`), returns `200` with `merchantPaise: 0` without calling LedgerGuard.
- **LedgerGuard unavailable:** Returns `503 PAYMENT_LEDGER_UNAVAILABLE` on upstream `5xx`, timeouts, or connection errors (and `502 PAYMENT_LEDGER_REJECTED` on upstream `4xx`). Never returns a fake `0`.

```bash
curl -sS http://127.0.0.1:8080/v1/balances \
  -H "Authorization: Bearer rk_test_xxx"
```

### Hosted Checkout Sessions — `/v1/checkout/sessions`

Creates and reads hosted checkout sessions for the authenticated merchant. See [docs/CHECKOUT.md](./CHECKOUT.md) for the full customer flow and threat model.

- **`POST /v1/checkout/sessions`** (`Authorization: Bearer rk_test_xxx`, optional `Idempotency-Key`):
  - Body: `amount` (required integer `100`–`10000000` paise by default), optional `currency` (`"INR"`), optional `success_url`, optional `cancel_url` (`http://` or `https://` only, no userinfo, max `2048` chars), optional `client_reference` (`[A-Za-z0-9_.:-]{1,64}`), optional `fee_payer` (`"merchant"` or `"customer"`, default `"merchant"`).
  - Returns `201 Created` with `{ id, url, status, amount, currency, fee_payer, client_reference, expires_at, created_at }`. The opaque 32-byte `base64url` token in `url = ${CHECKOUT_BASE_URL}/c/<token>` is returned **once**; only its SHA-256 hash is stored. Sessions expire after 30 minutes by default.
- **`GET /v1/checkout/sessions/{id}`** (`Authorization: Bearer rk_test_xxx`):
  - Returns `200 OK` with `{ id, status, payment_id, amount, currency, fee_payer, client_reference, expires_at, created_at }`. Scoped to the calling merchant; another merchant's session returns `404`.

### Internal Checkout Endpoints — `/internal/checkout/*`

Called only by `services/checkout`. Protected by HMAC-SHA256 using `CHECKOUT_INTERNAL_SECRET` over `"<timestamp>.<requestId>.<rawBody>"` (headers `X-Rayspay-Timestamp` in Unix seconds within `±300` s, `X-Rayspay-Request-Id`, `X-Rayspay-Signature`).

- `POST /internal/checkout/lookup` — body `{ "token": "..." }`. Returns safe display fields (`status`, `amount`, `fee`, `total`, `feePayer`, `currency`, `merchantDisplayName`, `expiresAt`, `allowedMethods`, `clientReference`, `paymentStatus`, `failureReason`, `successUrl`, `cancelUrl`).
- `POST /internal/checkout/pay` — body `{ "token": "...", "method": "card" | "upi" | "netbanking", "outcome": "approve" | "decline" | "timeout" }`. Atomically locks the session row, creates at most one payment with `capture_mode = 'automatic'`, and triggers the simulator (`approve` → `success`, `decline` → `insufficient_funds`, `timeout` → `bank_timeout`). Returns `202` (or `200` with `replayed: true` if already started). Expired or non-open sessions return `409`.
- `POST /internal/checkout/status` — body `{ "token": "..." }`. Returns current session and payment status for polling.

### Multi-Merchant Admin API — `/v1/admin/merchants`

Protected by `X-Admin-Token: <PAYMENTS_ADMIN_TOKEN>` (constant-time compare, fail closed, rate-limited per IP). Every action and failed admin authentication attempt is recorded in `admin_audit_log` (without secret values).

- `GET /v1/admin/merchants` — list merchants (`id`, `name`, `displayName`, `status`, `disabledAt`, `activeKeyPrefix`, `createdAt`).
- `POST /v1/admin/merchants` — body `{ "name": "...", "displayName": "..." }` (`displayName` optional). Returns `201` with `merchantId`, `name`, `displayName`, `apiKey` (shown once), `keyPrefix`, `status`, `createdAt`.
- `POST /v1/admin/merchants/{id}/rotate-key` — immediately revokes active keys for the merchant and returns a new `rk_test_` `apiKey` once (`merchantId`, `apiKey`, `keyPrefix`, `rotatedAt`).
- `POST /v1/admin/merchants/{id}/disable` — disables the merchant; disabled merchants receive the same generic `401 UNAUTHORIZED` as unknown API keys.
- `POST /v1/admin/merchants/{id}/enable` — re-enables a disabled merchant.

### Admin Audit Log — `/v1/admin/audit`

Append-only hash-chained log of admin actions and failed admin auth attempts (protected by `X-Admin-Token`). Database triggers block `UPDATE`, `DELETE`, and `TRUNCATE` on `admin_audit_log`.

- `GET /v1/admin/audit?limit=&before=` — newest-first list (`limit` `1`–`200`, default `50`; optional `before` row id). Each row includes `id`, `at`, `actor`, `action`, `targetType`, `targetId`, `details`, `prevHash`, and `rowHash`.
- `GET /v1/admin/audit/verify` — recomputes the full SHA-256 chain from the genesis hash and returns `{ "ok": true, "firstBrokenId": null, "count": N }` (or `{ "ok": false, "firstBrokenId": <id>, "count": N }` if broken).

### Admin Ledger Operations — `/v1/admin/ledger-ops`

Inspect, retry, and close unresolved `NEEDS_REVIEW` ledger operations (protected by `X-Admin-Token`, audited in `admin_audit_log`).

- `GET /v1/admin/ledger-ops?status=NEEDS_REVIEW&limit=50` — lists ledger operations filtered by status (`PENDING`, `COMPLETED`, `FAILED`, `NEEDS_REVIEW`, `CLOSED`; default `NEEDS_REVIEW`, max `limit` `200`).
- `POST /v1/admin/ledger-ops/{id}/retry` — resets a `NEEDS_REVIEW` op to `PENDING` (`retry_count = 0`, `next_attempt_at = NOW()`) and records `ledger_op.retried` in `admin_audit_log` (`404` if missing, `409` if not `NEEDS_REVIEW`).
- `POST /v1/admin/ledger-ops/{id}/close` — body `{ "reason": "..." }` (required, non-blank, max 500 chars). Atomically moves a `NEEDS_REVIEW` op to `CLOSED`, sets `closedAt`/`closedBy`/`closeReason`, and records `ledger_op.closed` in `admin_audit_log` (`400` invalid reason, `404` missing, `409` if not `NEEDS_REVIEW`). **Does not call LedgerGuard or mutate `payments.status`** — operators must verify LedgerGuard state before closing. Replaying the closed op's original `Idempotency-Key` returns `409 LEDGER_OP_CLOSED`.

---

## Idempotency Rules

- Scoped to `(merchant_id, Idempotency-Key)`.
- Request hash is the SHA-256 of the canonical form of method, path, and normalized body (`amountPaise`, `currency`, `feePayer`, `merchantReference`).
- Reserved atomically with a PostgreSQL unique constraint (`INSERT ... ON CONFLICT (merchant_id, key) DO NOTHING` + `SELECT ... FOR UPDATE`) inside the same transaction as `payments`, `payment_events`, and `outbox_events`.
- **Same key + same request:** Returns the stored status and body with header `Idempotent-Replayed: true` and creates no duplicate rows.
- **Same key + different request:** Returns `422 IDEMPOTENCY_KEY_REUSED`.
- **Concurrent duplicate request:** Waits on the row lock and replays once committed (or returns `409 IDEMPOTENCY_IN_PROGRESS` with `Retry-After` if an active reservation has not yet completed).
- **Transaction failure:** Rolls back everything, including the idempotency key reservation.
- **Expiration:** Keys expire after **24 hours** and are deleted in bounded batches by a scheduled cleanup task. Expired keys may be reused.

---

## Error Codes

| HTTP Status | `code` | Meaning |
| --- | --- | --- |
| `400` | `INVALID_JSON` | Empty body, malformed JSON, duplicate keys, or trailing tokens |
| `400` | `INVALID_REQUEST` | Missing/invalid header, unknown field, wrong type, out-of-range amount, invalid currency/reference/status/limit |
| `400` | `INVALID_CURSOR` | Malformed or tampered pagination cursor |
| `401` | `UNAUTHORIZED` | Missing, malformed, non-`rk_test_`, unknown, or revoked API key (identical response); or invalid admin token on `/internal/**` |
| `404` | `NOT_FOUND` | Payment not found (or owned by another merchant) |
| `409` | `DUPLICATE_MERCHANT_REFERENCE` | `merchantReference` already exists for this merchant under a different `Idempotency-Key` |
| `409` | `IDEMPOTENCY_IN_PROGRESS` | Another request with the same `Idempotency-Key` is still completing (`Retry-After` header set) |
| `409` | `INVALID_PAYMENT_STATE` | Operation not allowed in the payment's current status (e.g. capture before `authorized`, refund before `captured`, or duplicate capture/refund) |
| `409` | `INVALID_STATE_TRANSITION` | Payment state transition rejected by the state machine |
| `409` | `SESSION_EXPIRED` | Checkout session has expired |
| `409` | `SESSION_NOT_OPEN` | Checkout session is no longer open |
| `413` | `PAYLOAD_TOO_LARGE` | Request body exceeds `16 KB` |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | `Content-Type` is not `application/json` |
| `422` | `IDEMPOTENCY_KEY_REUSED` | `Idempotency-Key` reused with a different request payload |
| `422` | `REAL_CARD_DATA_REJECTED` | Request contains a standalone 13–19 digit Luhn-valid sequence (never echoed or logged). Best-effort test-mode safeguard, not a security control: skips canonical UUID `Idempotency-Key` values, ignores digit runs touching letters or digits, and does not detect card numbers split by other separators or hidden in longer digit strings |
| `429` | `RATE_LIMIT_EXCEEDED` | Per-IP or per-API-key rate limit exceeded (`Retry-After` header set) |
| `500` | `INTERNAL_ERROR` | Unexpected internal error (details omitted) |
| `400` | `INVALID_WEBHOOK_URL` | Webhook URL failed validation (scheme, credentials, fragment, length > 2048, or malformed) |
| `502` | `PAYMENT_LEDGER_REJECTED` | LedgerGuard rejected the request with a permanent `4xx` response (or unexpected `409` / error after reversal request moved to `NEEDS_REVIEW`) |
| `503` | `PAYMENT_LEDGER_UNAVAILABLE` | LedgerGuard timed out, was unreachable, or returned `408`/`429`/`5xx`; capture/refund op remains `PENDING` and **may complete later** in the background |
| `409` | `CAPTURE_IN_PROGRESS` | Another capture operation is actively leased for this payment (`Retry-After` header set) |
| `409` | `REFUND_IN_PROGRESS` | Another refund operation is actively leased for this payment (`Retry-After` header set) |
| `409` | `LEDGER_OP_NEEDS_REVIEW` | An unresolved `NEEDS_REVIEW` ledger operation blocks new operations on this payment until an admin retries (`POST /v1/admin/ledger-ops/{id}/retry`) or closes (`POST /v1/admin/ledger-ops/{id}/close`) it |
| `409` | `LEDGER_OP_CLOSED` | The `Idempotency-Key` belongs to a `NEEDS_REVIEW` ledger operation that an admin closed |
| `409` | `PAYMENT_LINK_ALREADY_PAID` | Payment link already has a successful (`authorized`, `captured`, or `refunded`) payment and cannot start another payment or be deactivated |
| `409` | `PAYMENT_LINK_ATTEMPT_IN_PROGRESS` | A payment attempt exists and is unresolved for this payment link (unpaid sessions are replaced on a new start) |
| `409` | `PAYMENT_LINK_DEACTIVATED` | Payment link has been deactivated and cannot start a new payment |
| `409` | `PAYMENT_LINK_EXPIRED` | Payment link has expired and cannot start a new payment |
| `503` | `PAYMENT_PROCESSOR_UNAVAILABLE` | Simulator timed out, was unreachable, or returned non-`200`/`202` |
| `503` | `WEBHOOK_GATEWAY_UNAVAILABLE` | Hookmend was unreachable or returned an error |

---

## Payment Links (`/v1/payment-links`)

Reusable single-payment links backed by `checkout_sessions` (no second payment path). Authenticated with either an `rk_test_...` API key or an `rs_test_...` session token, strictly scoped to that merchant.

| Method & Path | Description |
| --- | --- |
| `POST /v1/payment-links` | Create a link (`amount` integer paise, `currency: "INR"`, `description` 1–255 chars, optional `fee_payer`: `merchant`/`customer`, optional `expires_at` ISO-8601 future timestamp, default **7 days**, max 365 days). Returns `id`, `public_id` (`pl_<43 chars>`), `url` (`${CHECKOUT_BASE_URL}/p/<public_id>`), `status`, `expires_at`, `paid_payment_id`, `created_at`. |
| `GET /v1/payment-links?limit=50` | List the merchant's links newest-first (`limit` 1–100). Returns `{ "data": [ ... ] }`. |
| `GET /v1/payment-links/{id}` | View a single link (`404` if missing or owned by another merchant). `public_id` and `url` remain retrievable so the link can be copied again later. |
| `POST /v1/payment-links/{id}/deactivate` | Idempotently deactivate a link (`409 PAYMENT_LINK_ALREADY_PAID` if already paid; `404` for another merchant). |

Public pages are served by `services/checkout` at `GET /p/{public_id}` (backed by HMAC-signed internal `POST /internal/checkout/links/lookup` and `POST /internal/checkout/links/start`, rate-limited on both `/api/link` and `/api/link/start`). Clicking **Continue to payment** creates a normal `checkout_sessions` row under `FOR UPDATE` locking and redirects to `/c/{token}`.

**Lifecycle guarantees:**
- At most one unresolved payment attempt and at most one successful (`authorized`/`captured`/`refunded`) payment per link. If a link's active checkout session has **no payment yet**, a new start marks the old session `expired` and creates a new one (neither public nor merchant status reports `payment_pending` for an unpaid session).
- Retry is allowed after a real failure (`payment.status = 'failed'`). New starts stay blocked while an earlier payment exists and is unresolved (even if its checkout session expired).
- Deactivated, expired, or disabled-merchant links cannot start a new payment (nor pay an unpaid session created earlier). A payment already started before deactivation, expiry, or merchant disable still completes normally.
- Public lookup returns `404` for disabled merchants and never exposes internal `merchantId`, `paymentId`, or checkout session tokens.

---

## Manual curl walkthrough (bash)

Start the stack first (`bash scripts/gen-dev-secrets.sh && docker compose --env-file .env -f infra/docker-compose.yml up -d --wait`), then run:

```bash
# Bootstrap a test merchant (copy the returned apiKey once)
ADMIN_TOKEN="$(grep '^PAYMENTS_ADMIN_TOKEN=' .env | cut -d= -f2-)"
curl -sS -X POST http://127.0.0.1:8080/internal/merchants \
  -H "X-Admin-Token: ${ADMIN_TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Merchant"}'

# Create -> confirm -> capture -> refund a fake payment (replace placeholders)
API_KEY="rk_test_xxx"
PAYMENT_ID="replace-with-payment-id"

curl -sS -X POST http://127.0.0.1:8080/v1/payments \
  -H "Authorization: Bearer ${API_KEY}" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: demo-create-1" \
  -d '{"amountPaise":10000,"currency":"INR","merchantReference":"demo-1"}'

curl -sS -X POST "http://127.0.0.1:8080/v1/payments/${PAYMENT_ID}/confirm" \
  -H "Authorization: Bearer ${API_KEY}" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: demo-confirm-1" \
  -d '{"testScenario":"success"}'

# Wait ~1 s for the simulator callback to mark the payment "authorized", then:
curl -sS "http://127.0.0.1:8080/v1/payments/${PAYMENT_ID}" \
  -H "Authorization: Bearer ${API_KEY}"

curl -sS -X POST "http://127.0.0.1:8080/v1/payments/${PAYMENT_ID}/capture" \
  -H "Authorization: Bearer ${API_KEY}" \
  -H "Idempotency-Key: demo-capture-1"

curl -sS -X POST "http://127.0.0.1:8080/v1/payments/${PAYMENT_ID}/refunds" \
  -H "Authorization: Bearer ${API_KEY}" \
  -H "Idempotency-Key: demo-refund-1"
```
