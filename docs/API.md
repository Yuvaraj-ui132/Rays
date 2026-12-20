# Rayspay Payments API (`v1`)

> **TEST MODE ONLY — FAKE MONEY.** Never send real card numbers, real bank details, or production credentials.

All `/v1/**` endpoints require `Authorization: Bearer rk_test_xxx` (obtained once from `POST /internal/merchants`) and return JSON. Every response includes `X-Request-Id`. Errors always follow `{ "code": "...", "message": "...", "requestId": "..." }` with no stack traces.

Rate limits are **single-instance and in-memory** (default `300/min` per IP before authentication, `60/min` per API key after authentication; `429` includes `Retry-After`).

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
  "createdAt": "2026-12-19T03:30:00.123456Z"
}
```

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

### Capture Payment — `POST /v1/payments/{id}/capture`

Moves an `authorized` payment to `captured` by posting a single balanced `PAYMENT` journal to LedgerGuard `v1.0.1` (`Idempotency-Key` and `referenceId` set to `capture:<paymentId>`):
- `DEBIT` customer clearing (`ASSET`) for `amountPaise`
- `CREDIT` merchant payable (`LIABILITY`) for `amountPaise - feePaise`
- `CREDIT` platform fees (`REVENUE`) for `feePaise` (omitted when `feePaise == 0`, producing a 2-leg journal)

Platform fee is integer arithmetic, 2% rounded half up in paise: `feePaise = (amountPaise * 2 + 50) / 100`.

- **Required headers:** `Authorization: Bearer rk_test_xxx`, `Idempotency-Key`
- **Body:** Optional (empty or `{}`; any unknown fields are rejected with `400`).

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/payments/5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11/capture \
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
  "updatedAt": "2026-12-19T03:31:00.123456Z"
}
```

### Refund Payment — `POST /v1/payments/{id}/refunds`

Executes a full refund of a `captured` payment via LedgerGuard's two-step reversal workflow (request by `rayspay-payments`, approval by `rayspay-sandbox-approver` with deterministic approval `Idempotency-Key` `refund:<paymentId>`).

- **Required headers:** `Authorization: Bearer rk_test_xxx`, `Idempotency-Key`
- **Body:** Optional (empty or `{}`; any unknown fields are rejected with `400`).

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/payments/5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11/refunds \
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
  "updatedAt": "2026-12-19T03:32:00.123456Z"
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

Register, list, and deactivate the merchant's webhook destination (one active endpoint per merchant in `v1`). Backed by `hookmend` `v1.0.0` sources (`m-<merchantId>`). See [docs/WEBHOOKS.md](./WEBHOOKS.md) for event payloads and signature verification.

- `POST /v1/webhook-endpoints` (`Authorization: Bearer rk_test_xxx`, `Idempotency-Key`, body `{"url":"https://..."}`): returns `201` with `{ id, url, active, hookmendSlug, createdAt, updatedAt }` (`503 WEBHOOK_GATEWAY_UNAVAILABLE` if hookmend is unreachable; nothing stored).
- `GET /v1/webhook-endpoints`: returns `200 { "data": [ ... ] }`.
- `DELETE /v1/webhook-endpoints/{id}`: soft-deactivates endpoint and hookmend source (`404` for missing or other merchant's endpoint).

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

---

## Idempotency Rules

- Scoped to `(merchant_id, Idempotency-Key)`.
- Request hash is the SHA-256 of the canonical form of method, path, and normalized body (`amountPaise`, `currency`, `merchantReference`).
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
| `413` | `PAYLOAD_TOO_LARGE` | Request body exceeds `16 KB` |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | `Content-Type` is not `application/json` |
| `422` | `IDEMPOTENCY_KEY_REUSED` | `Idempotency-Key` reused with a different request payload |
| `422` | `REAL_CARD_DATA_REJECTED` | Request contains a standalone 13–19 digit Luhn-valid sequence (never echoed or logged). Best-effort test-mode safeguard, not a security control: skips canonical UUID `Idempotency-Key` values, ignores digit runs touching letters or digits, and does not detect card numbers split by other separators or hidden in longer digit strings |
| `429` | `RATE_LIMIT_EXCEEDED` | Per-IP or per-API-key rate limit exceeded (`Retry-After` header set) |
| `500` | `INTERNAL_ERROR` | Unexpected internal error (details omitted) |
| `400` | `INVALID_WEBHOOK_URL` | Webhook URL failed validation (scheme, credentials, fragment, length > 2048, or malformed) |
| `502` | `PAYMENT_LEDGER_REJECTED` | LedgerGuard rejected the request with a `4xx` response |
| `503` | `PAYMENT_LEDGER_UNAVAILABLE` | LedgerGuard timed out, was unreachable, or returned `5xx` |
| `503` | `PAYMENT_PROCESSOR_UNAVAILABLE` | Simulator timed out, was unreachable, or returned non-`200`/`202` |
| `503` | `WEBHOOK_GATEWAY_UNAVAILABLE` | Hookmend was unreachable or returned an error |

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
