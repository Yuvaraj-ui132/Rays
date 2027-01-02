# Changelog

All notable changes to Rays are documented in this file.
Versions follow [Semantic Versioning](https://semver.org/).

> **TEST MODE ONLY — FAKE MONEY.** Never use Rays with real card numbers, real bank accounts, or real funds.

## [0.8.0] - 2027-01-02

### Added
- **Payment links backed by existing hosted checkout sessions (`V12`):**
  - Added `payment_links` table and nullable `checkout_sessions.payment_link_id` (`V12__payment_links.sql`), purely additive for existing databases.
  - Added merchant endpoints `POST /v1/payment-links`, `GET /v1/payment-links`, `GET /v1/payment-links/{id}`, and `POST /v1/payment-links/{id}/deactivate`, authenticated with either `rk_test_` API keys or `rs_test_` session tokens and strictly scoped to the owning merchant.
  - Generates high-entropy retrievable `pl_<43 base64url chars>` public IDs with optional `expires_at` (default 7 days, max 365 days), `description`, and `fee_payer` (`merchant` or `customer`).
  - Added HMAC-signed internal endpoints `POST /internal/checkout/links/lookup` and `POST /internal/checkout/links/start` under `/internal/checkout/**`.
  - Added rate-limited public routes in `services/checkout` (`GET /p/:publicId`, `GET /api/link`, `POST /api/link/start`) and a minimal `/p/:publicId` React view that redirects to the existing `/c/:token` checkout flow (no second payment path).
  - Enforced deadlock-free lock order (`payment_links FOR UPDATE` → `checkout_sessions FOR UPDATE` → `merchants FOR SHARE`): if an active session has no payment yet, a new start expires and replaces it (status stays `active`, never `payment_pending`); unresolved payment attempts block new starts (`409 PAYMENT_LINK_ATTEMPT_IN_PROGRESS`); at most one successful (`authorized`/`captured`/`refunded`) payment per link; retry allowed after a real failure (`payment.status = 'failed'`); deactivated/expired/disabled-merchant links cannot start new payments (generic `404` for disabled merchants) while already-started payments continue to complete.

## [0.7.0] - 2027-01-01

### Added
- **Merchant signup, login, logout, and session tokens (`#25`, Flyway `V11`):**
  - Added `merchant_users` (unique case-insensitive `email_norm`, bcrypt password hashes via `spring-security-crypto`, default cost `12`, `10–72` UTF-8 bytes) and `merchant_sessions` (random `rs_test_...` tokens stored only as `token_prefix` + SHA-256 `token_hash`, with expiry and `revoked_at`).
  - Added `POST /v1/auth/signup` (disabled by default via `PAYMENTS_AUTH_SIGNUP_ENABLED=false` → `403 SIGNUP_DISABLED`), `POST /v1/auth/login` (identical `401 INVALID_CREDENTIALS` and dummy bcrypt check for unknown email, wrong password, or disabled merchant), `POST /v1/auth/logout` (session-only revocation), and `GET /v1/auth/me` (accepts session token or API key).
  - Updated `MerchantApiKeyFilter` so `/v1/**` merchant endpoints accept `rs_test_...` session tokens alongside existing `rk_test_...` API keys, scoped strictly to that merchant and rate-limited per prefix.
  - `POST /v1/admin/merchants/{id}/disable` now revokes all active `merchant_sessions` in the same transaction; re-enabling does not resurrect revoked sessions.
  - Bcrypt hashing (`signup`) and verification (`login`) run strictly outside database transactions using short `TransactionTemplate` blocks so no connection sits `idle in transaction`; concurrent duplicate signups stay atomic and return `409 EMAIL_ALREADY_EXISTS`.
  - Added dedicated in-memory brute-force rate limiters (`PAYMENTS_AUTH_SIGNUP_IP_PER_MINUTE=5`, `PAYMENTS_AUTH_LOGIN_IP_PER_MINUTE=10`, `PAYMENTS_AUTH_LOGIN_EMAIL_PER_MINUTE=5`). No email verification or password reset yet; passwords and session tokens are never logged.
  - Existing API key and admin flows are unchanged.

## [0.6.2] - 2026-12-31

### Security
- **Block unpaid hosted checkout sessions of disabled merchants (`#23`):**
  - `CheckoutInternalService.lookupByToken` (also backing session status) returns generic `404 NOT_FOUND` when the merchant is disabled and `payment_id IS NULL`.
  - `CheckoutInternalService.startPayment` checks `SELECT disabled_at FROM merchants WHERE id = ? FOR SHARE` after the idempotent `payment_id != null` replay check and returns `404 NOT_FOUND` if disabled (0 payments, outbox, or auth-dispatch rows created; 0 simulator calls).
  - Documented in `docs/CHECKOUT.md` that already-submitted / already-authorized auto-capture payments continue to settle via `ledger_ops` / `LedgerOpWorker` and remain viewable/replayable on checkout status so no bank hold is left orphaned.

## [0.6.1] - 2026-12-30

### Security
- **Patch `CVE-2026-124747` in Node runtime images (`#21`):** upgraded Alpine `busybox`, `busybox-binsh`, and `ssl_client` (`1.38.0-r9 -> 1.38.0-r13`) via `apk upgrade --no-cache` in `services/simulator/Dockerfile` and `services/checkout/Dockerfile`.

### Added
- **Audited admin close endpoint for `NEEDS_REVIEW` `ledger_ops` (`#21`, Flyway `V10`):**
  - Added `V10__ledger_ops_close.sql` extending `ledger_ops_status_check` with `'CLOSED'` and adding `closed_at`, `closed_by`, and `close_reason`.
  - Added `POST /v1/admin/ledger-ops/{id}/close` (`X-Admin-Token`, required non-blank `reason` <= 500 chars). Atomically transitions `NEEDS_REVIEW -> CLOSED` (unblocking the payment) and writes `ledger_op.closed` to `admin_audit_log`. Does not call LedgerGuard or mutate `payments.status`.
  - Replaying the closed op's original `Idempotency-Key` returns `409 LEDGER_OP_CLOSED`.

## [0.6.0] - 2026-12-29

### Changed
- **Non-transactional capture, auto-capture, and refund via durable `ledger_ops` (`#19`, Flyway `V9`):**
  - Added `ledger_ops` (`V9__ledger_ops.sql`) with partial unique index `uq_ledger_ops_payment_blocking` (`WHERE status IN ('PENDING', 'NEEDS_REVIEW')`), lease columns (`locked_by`, `locked_until`), immutable claim-time request snapshot (account IDs persisted before posting, `amount_paise`, `fee_paise`, `total_paise`, `net_to_merchant_paise`, `fee_payer`, `currency`, `ledger_idempotency_key`, `reason`), `idempotency_key_row_id`, and checkpointed `reversal_request_id`.
  - Moved all LedgerGuard HTTP calls for capture, auto-capture (`ProcessorEventService` enqueues inside commit TX), and refund strictly outside PostgreSQL transactions via `LedgerOpService`, `LedgerOpWorker` (with linearizable batch lease renewal), and `LedgerOpScheduler`.
  - Reused `IdempotencyHelper`'s `in_progress_until` crash-window resume logic for `capture` and `refund` (`409 IDEMPOTENCY_IN_PROGRESS` while active, safe resume after expiry for the same hash, `422 IDEMPOTENCY_KEY_REUSED` for a different hash).
  - Retries `429`, `408`, timeouts, IO errors, and `5xx` (honouring `Retry-After` delta-seconds and RFC 1123 HTTP-date). Capture/refund calls returning `503 PAYMENT_LEDGER_UNAVAILABLE` remain `PENDING` and may complete later in the background.
  - Unknown outcomes **never** become `FAILED`: exhausted `max_attempts`, unexpected `409`s, permanent errors after `reversal_request_id` exists, and repeated non-ledger-call failures (DB write, account creation, response parsing) count attempts, apply backoff, and move to `NEEDS_REVIEW`, keeping the payment blocked until reviewed. Added audited admin endpoints `GET /v1/admin/ledger-ops` and `POST /v1/admin/ledger-ops/{id}/retry` (`ledger_op.retried`). If the DB itself is unavailable while recording failure, lease expiry recovers the op.
  - No `by-reference` lookup endpoints added in LedgerGuard.

### Limitations
- `NEEDS_REVIEW` operations can currently **only be retried**; there is no endpoint yet to close or dismiss an operation whose retry can never succeed.

## [0.5.0] - 2026-12-29

### Fixed
- **Stop holding DB transactions open during outbound HTTP calls (`#17`, Flyway `V8`):**
  - **`OutboxRelay`:** lease-based claim (`locked_by`, `locked_until`, `FOR UPDATE SKIP LOCKED`), HTTP send strictly outside any DB transaction using stable `outbox_events.id` delivery ID, and fenced conditional updates (`WHERE status = 'PENDING' AND locked_by = ?`).
  - **Webhook register & delete (`WebhookEndpointService`, `WebhookSyncReconciler`):** all Hookmend upsert, delete, and schema provisioning calls run outside DB transactions with per-merchant monotonic `sync_version` and durable `webhook_sync_ops` intent rows (reconciled automatically after crashes or transient failures).
  - **Confirm & checkout start (`PaymentApiService.confirmPayment`, `CheckoutInternalService.startPayment`, `AuthDispatchWorker`):** commit durable `auth_dispatch_requests` row (`payment_id` PK) first, then call the simulator outside any DB transaction. Failed confirms (`503`) release the uncommitted idempotency reservation and are still retried automatically in the background; exhausted retries transition `created` → `failed` (`authorization_dispatch_exhausted`) even if the simulator received the request. Late/duplicate callbacks are ignored without double-authorizing.
  - **Idempotency crash-window resume (`IdempotencyHelper`):** added `in_progress_until` lease on `idempotency_keys` and `idempotency_key_row_id` on `webhook_sync_ops` so crashed multi-phase requests resume safely with the same key and request hash after lease expiry; different hashes always return `422 IDEMPOTENCY_KEY_REUSED`.
  - **Linearizable batch lease renewal:** `OutboxRelay`, `AuthDispatchWorker`, and `WebhookSyncReconciler` renew remaining unstarted items before each item (`WHERE locked_by = ? AND locked_until > ?`); `WebhookSyncReconciler` defers schema provisioning past the leased op loop.

### Docs
- Added [docs/CAPTURE-REFUND-PLAN.md](./docs/CAPTURE-REFUND-PLAN.md) (plan only, no code) covering non-transactional capture, auto-capture, and refund plus verified LedgerGuard `idempotency_keys` behavior.
- Documented confirm background retry and exhausted-retry failure semantics in `docs/API.md`, `docs/DESIGN.md`, and `docs/SIMULATOR.md`.

## [0.4.0] - 2026-12-28

### Breaking Changes
- **Hookmend now requires `OUTGOING_SECRETS_KEY`:** `POST /v1/webhook-endpoints` sends `generateOutgoingSecret: true` when creating a Hookmend source. If Hookmend does not have a valid 32-byte base64 `OUTGOING_SECRETS_KEY` configured, webhook registration fails with `503 WEBHOOK_GATEWAY_UNAVAILABLE`.

### Added
- **Per-merchant outgoing webhook secrets:** `POST /v1/webhook-endpoints` sends `generateOutgoingSecret: true` when creating a Hookmend source and returns `outgoingSecret` once. The secret is never stored in the Rays database (including saved idempotency responses), never logged, and omitted on idempotent replays or the existing-source `409` path.
- **Webhook secret rotation (`POST /v1/webhook-endpoints/{id}/rotate-secret`):** Scoped to the calling merchant, calls Hookmend's `POST /api/sources/{slug}/outgoing-secret/rotate` outside any database transaction, and returns the new secret once (`404` missing/other merchant, `409` inactive, `503` Hookmend failure).

## [0.3.3] - 2026-12-27

### Added
- **Merchant-scoped balance endpoint (`GET /v1/balances`):** Authenticated by merchant API key (`Authorization: Bearer rk_test_...`). Returns only `{ merchantPaise, currency, asOf }` for the calling merchant's payable account (never global clearing or fee accounts). Returns `0` without calling LedgerGuard when no ledger account exists yet, and fails with `503 PAYMENT_LEDGER_UNAVAILABLE` (or `502 PAYMENT_LEDGER_REJECTED` on `4xx`) instead of returning a fake `0`.

## [0.3.2] - 2026-12-26

### Changed
- **Node.js 24 migration (`#13`):** Moved `services/checkout` and `services/simulator` Dockerfiles, CI workflows, and `package.json` `engines` from Node 20 (EOL) to pinned `node:24.24.0-alpine3.25@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f`, and stripped `npm`, `npx`, `corepack`, and `yarn` from runtime images.

## [0.3.1] - Unreleased

### Security
- **Shared startup secret validation** (`SecretValidator` in `services/payments`, `requireStrongSecret` in `services/checkout` and `services/simulator`): every startup secret check now rejects blank values, secrets shorter than 32 UTF-8 bytes, `change-me` (any case), `replace_with_*` prefixes (any case), and values containing `example` or `placeholder` (case-insensitive). Error messages name only the variable, never its value.
- **Webhook URL SSRF hardening** (`WebhookUrlValidator`): when `PAYMENTS_ALLOW_INSECURE_WEBHOOKS=false`, rejects `localhost`, `*.localhost`, `*.internal`, `*.local`, userinfo, IPv4 literals in loopback/private/link-local/metadata/CGNAT/multicast/reserved ranges (including decimal, octal, hex, and shorthand forms such as `2130706433`, `0177.0.0.1`, `0x7f.1`), and IPv6 loopback/unspecified/ULA/link-local/multicast and IPv4-mapped forms. Hostnames are intentionally not DNS-resolved in Rays; DNS pinning runs in Hookmend delivery.
- **Callback rate limiting** (`IpRateLimitFilter`): added a separate configurable per-IP rate limit ceiling for `/internal/processor-events` and `/internal/checkout/*` (`PAYMENTS_RATE_LIMIT_CALLBACK_PER_MINUTE`, default `1200`).
- **Failed admin auth audit coalescing** (`AdminAuditLogService`): coalesces failed `X-Admin-Token` attempts in memory per client IP per rolling minute into a single `admin.auth_failed` audit row carrying `clientIp`, `count`, and `suppressed`, removing global advisory-lock contention during unauthenticated bursts while leaving the hash chain and successful-mutation audit path unchanged.

### Changed
- **Package rename & env var aliases** (`#11`, merged on `main` after `v0.3.0`): renamed Java package from `com.rayspay.payments` to `com.rays.payments`, Maven `groupId` to `com.rays`, simulator package to `@rays/simulator`, and added `RAYS_*` environment variable aliases with legacy fallbacks (`RAYSPAY_*`, `PAYMENTS_PROCESSOR_SECRET`).
- Aligned package versions across `services/payments/pom.xml`, `services/checkout/package.json` (`+ lockfile`), and `services/simulator/package.json` (`+ lockfile`) to `0.3.1`. (`release.yml` tags container images from the git tag `github.ref_name`, so there is no tag conflict.)
- Updated `docs/PAYMENTS-SERVICE.md`, `docs/WEBHOOKS.md`, `docs/DESIGN.md`, `docs/API.md`, `README.md`, and `.env.example` to match the current codebase (`V1`–`V7`, Spring Boot `4.2.1`, Hookmend `v2.1.1` pin `a2dc64e9be032fdb1e5d35847e9807607320454e`, `POST /v1/admin/webhooks/backfill-schemas`, `schemaStatus`/`schemaLastError`, and DB-transaction-during-HTTP limitations).
- Ignored `.local-notes/`, `ci-logs/`, and `scratch/` in `.gitignore`.

### Migration Note
- Existing local `.env` files containing placeholder values (`replace_with_*`, `change-me`, `example`, `placeholder`) or admin tokens shorter than 32 bytes will now fail closed at startup. Regenerate `.env` with `bash scripts/gen-dev-secrets.sh` or `pwsh scripts/gen-dev-secrets.ps1`.

## [0.3.0] - 2026-12-24

### Added
- **Hookmend `v2.1.1` integration & CI verification** (`#5`, `#9`): pinned Hookmend integration workflow to peeled commit SHA `a2dc64e9be032fdb1e5d35847e9807607320454e` (`v2.1.1`) with a `rev-parse` guard, masked secrets, and a pre-upload `grep -Fq` leak gate; added `docs/WEBHOOKS.md` zero-downtime secret rotation procedure.
- **Per-merchant Draft-07 schema provisioning** (`#5`): Flyway `V7` adds `schema_status` and `schema_last_error` on `webhook_endpoints`; `WebhookEndpointService` provisions schemas outside database transactions via `TransactionTemplate`, treats `409 SCHEMA_EXISTS` as success, and exposes audited `POST /v1/admin/webhooks/backfill-schemas`.

### Fixed
- Bumped `helmet` in `services/checkout` (`#4`).
- Removed accidentally added Rayspay brand assets from Rays (`#7`).

### Docs
- Adopted Best-README-Template structure and documented verified 10/10 CI gates (`#8`, `#10`).

## [0.2.0]

### Added
- Hosted checkout page (`services/checkout`) with strict CSP, sandbox UPI QR page, and auto-capture (`#3`).
- Multi-merchant admin API (`/v1/admin/merchants`, key rotation, disable/enable) (`#3`).
- Configurable fee payer (`fee_payer`: `merchant` or `customer`, Flyway `V5`) (`#3`).
- Append-only SHA-256 hash-chained admin audit log (`/v1/admin/audit`, `/v1/admin/audit/verify`, Flyway `V6`) (`#3`).
- Release workflow OCI labels and disabled provenance attestations (`#2`).
- Spring Boot parent upgrade (`#1`).

## [0.1.0]

### Added
- Initial Rays gateway extracted from Rayspay `e0665af` (`services/payments`, `services/simulator`, LedgerGuard `v1.0.1` contract, Flyway `V1`–`V4`).
