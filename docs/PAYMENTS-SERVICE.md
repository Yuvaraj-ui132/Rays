# Payments Service (`services/payments`)

> **TEST MODE ONLY — FAKE MONEY.** Never submit real card numbers, real bank details, or production credentials.

The payments service is a Java 21 / Spring Boot (`4.2.0`) service using **Spring Data JPA** (chosen so entities, optimistic/pessimistic locking, and repository queries map cleanly with minimal boilerplate), **JdbcTemplate** for explicit atomic SQL idempotency reservations and keyset pagination, and PostgreSQL + Flyway.

For HTTP endpoint contracts, `curl` examples, error codes, and idempotency rules, see [docs/API.md](./API.md).

## Schema (`V1`–`V6`)

| Table | Key Columns & Database-Enforced Rules |
| --- | --- |
| `merchants` | `id`, `name`, `display_name` (`V5`), `disabled_at` (`V5`), nullable `ledger_account_id` (partial unique index), `created_at` |
| `api_keys` | `id`, `merchant_id`, `key_prefix` (unique), `key_hash` (`CHAR(64)` SHA-256 hex, unique), `created_at`, `revoked_at`. **No plaintext key column exists.** |
| `payments` | `id`, `merchant_id`, optional `merchant_reference` (`UNIQUE (merchant_id, merchant_reference)`), `amount_paise` (`BIGINT CHECK > 0`), `currency` (`CHAR(3) CHECK = 'INR'`), `status` (`CHECK` in 5 states + `BEFORE UPDATE` transition trigger), `fee_payer` (`merchant`/`customer`, `V5`), `customer_fee_paise` (`V5`), `capture_mode` (`manual`/`automatic`, `V5`), `ledger_capture_journal_id`, `ledger_refund_journal_id`, `failure_reason`, `version`, timestamps. Keyset indexes added in `V2__payments_keyset_index.sql`. |
| `payment_events` | `id`, `payment_id`, `actor`, `from_status`, `to_status`, `reason`, `created_at`. **Append-only** via `BEFORE UPDATE OR DELETE` and `BEFORE TRUNCATE` triggers. |
| `idempotency_keys` | `id`, `merchant_id`, `key` (`UNIQUE (merchant_id, key)`), `request_hash`, `response_status`, `response_body`, `created_at`, `expires_at` (24h TTL with scheduled batched cleanup). |
| `outbox_events` | `id`, `aggregate_type`, `aggregate_id`, `event_type`, `payload`, `status` (`PENDING`, `PUBLISHED`, `DEAD_LETTER`), `retry_count`, `next_attempt_at`, `last_error`, `created_at` |
| `ledger_accounts` | Added in `V3`: caches global LedgerGuard account IDs (`CUSTOMER_CLEARING` / `RAYSPAY-CLEARING`, `PLATFORM_FEES` / `RAYSPAY-FEES`). |
| `processor_events` | Added in `V3`: deduplicates simulator callbacks by `event_id` and stores `result`, `response_status`, and `response_body`. |
| `webhook_endpoints` | Added in `V4`: stores merchant webhook URL, `hookmend_slug`, and `active` flag (one active endpoint per merchant in v1). |
| `checkout_sessions` | Added in `V5`: stores hashed 32-byte token (`token_hash` unique), amount, `fee_payer`, `status`, `expires_at`, optional `payment_id`, `success_url`, `cancel_url`, and `client_reference`. |
| `admin_audit_log` | Added in `V6`: **append-only** SHA-256 hash-chained log (`prev_hash`, `row_hash`) of admin actions and failed admin auth attempts. Triggers forbid `UPDATE`, `DELETE`, and `TRUNCATE`. |

## LedgerGuard Integration (`v1.0.1`)

- `LedgerJwtSigner` fails closed at startup unless `LEDGER_JWT_SECRET` is at least 32 bytes, and mints 60-second HS256 JWTs with least privilege (`rayspay-payments` for `INGESTION`/`OPS_MAKER`, `rayspay-sandbox-approver` for `OPS_CHECKER`/`SENIOR_CHECKER`).
- `LedgerClient` uses Java 21 `HttpClient` (connect `2 s`, read `5 s`, no blind retries), maps timeouts/IO/`5xx` to `503 PAYMENT_LEDGER_UNAVAILABLE` and `4xx` to `502 PAYMENT_LEDGER_REJECTED`, and logs only HTTP status and extracted RFC 9457 error slug (never secrets, tokens, or bodies).
- `LedgerAccountManager` creates global accounts on startup (`RAYSPAY-CLEARING`, `RAYSPAY-FEES`) and merchant accounts lazily on first capture (`RAYSPAY-MERCHANT-<merchantId>`), recovering idempotently on `409 Conflict` by paging `GET /api/v1/accounts`.
- Capture (`POST /v1/payments/{id}/capture`) and refund (`POST /v1/payments/{id}/refunds`) lock the payment row (`SELECT ... FOR UPDATE`), reuse `IdempotencyHelper`, call LedgerGuard with deterministic keys (`capture:<paymentId>`, `refund:<paymentId>`), and transition via `PaymentStateMachine` in the same local transaction as `payment_events`, `outbox_events`, and `idempotency_keys`.
- `POST /internal/processor-events` is isolated from `AdminTokenFilter` and `MerchantApiKeyFilter`, authenticated solely by `HMAC-SHA256("<timestamp>.<eventId>.<rawBody>")` with `PAYMENTS_PROCESSOR_SECRET` (fail-closed: missing, `< 32` bytes, or `change-me`).

## Payment State Machine

Implemented in `PaymentStateMachine` (`canTransition(from, to)` and `@Transactional transition(payment, to, reason)`) and mirrored by the `trg_enforce_payment_status_transition` database trigger:

- `created` → `authorized` or `failed`
- `authorized` → `captured` or `failed`
- `captured` → `refunded`
- `failed` and `refunded` are terminal (`IllegalPaymentTransitionException` → HTTP `409 Conflict`).

## Security & Runtime Limits

- **Merchant API key format:** `rk_test_<base64url>` from at least 32 `SecureRandom` bytes (`51+` chars). Stored only as a 16-character `key_prefix` plus 64-character SHA-256 `key_hash`.
- **`/v1/**` filter (`MerchantApiKeyFilter`):** Requires `Authorization: Bearer rk_test_...`, looks up by `key_prefix`, verifies the SHA-256 digest with constant-time `MessageDigest.isEqual`, and returns an identical `401` JSON `{code, message, requestId}` for missing, malformed, non-`rk_test_`, unknown, or revoked keys.
- **Real card data guard (`RealCardDataGuard`):** A **best-effort test-mode safeguard, not a security control**. It scans JSON string values, `merchantReference`, and non-UUID `Idempotency-Key` values for standalone 13–19 digit Luhn-valid sequences (allowing single spaces or hyphens between digit groups) and rejects matches with `422 REAL_CARD_DATA_REJECTED` without echoing or logging the value. Canonical UUID `Idempotency-Key` values (`8-4-4-4-12` hex digits) are skipped, and digit runs touching letters or digits on either side are ignored; it does not detect card numbers split by other separators or hidden in longer digit strings.
- **Rate limits (single-instance, in-memory):** Fixed 60-second windows with bounded bucket maps and eviction. Per-IP runs **before** authentication (`PAYMENTS_RATE_LIMIT_IP_PER_MINUTE`, default `300`); per-API-key runs **after** authentication (`PAYMENTS_RATE_LIMIT_KEY_PER_MINUTE`, default `60`). Client IP uses socket address unless `PAYMENTS_TRUST_PROXY_HOPS > 0`, taking the Nth entry from the right of `X-Forwarded-For`. Because limits are held in memory, they are **per instance only** (not shared across multiple replicas).
- **Amount & payload caps:** `PAYMENTS_MAX_AMOUNT_PAISE` (default `10000000`) and `PAYMENTS_MAX_BODY_BYTES` (default `16384`, 16 KB).
- **`POST /internal/merchants`:** Bootstraps a merchant and returns the plaintext `rk_test_` key once. Protected by `X-Admin-Token` against `PAYMENTS_ADMIN_TOKEN` (fail-closed at startup: non-blank, `>= 24` chars, not `change-me`; constant-time check).
- **Actuator:** Only `/actuator/health` is exposed (`show-details: never`).

## Known Limits

- **Ledger call inside database transaction:** During capture and refund, the LedgerGuard HTTP call runs inside the PostgreSQL transaction while holding the payment row lock and a pooled Hikari connection for up to the 5-second read timeout. Capture and refund throughput is therefore bounded by the connection pool size (`16` by default via `PAYMENTS_DB_POOL_SIZE`).
- **Sandbox reversal approver:** Automatic approval by `rayspay-sandbox-approver` satisfies LedgerGuard's distinct-identity check for test mode only; it is **not** real four-eyes control.

## Running Tests

Requires **JDK 21**, **Maven 3.9+**, and **Docker** (for Testcontainers PostgreSQL):

```bash
mvn -f services/payments/pom.xml test -B
```

Or run the Compose stack locally using the [Quick Start](../README.md#quick-start) in the README.
