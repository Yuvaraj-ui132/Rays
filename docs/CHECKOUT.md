# Hosted Checkout (`services/checkout`)

> **TEST MODE ONLY — FAKE MONEY.** Never enter real card numbers, real UPI IDs, or real bank details. QR codes on the checkout page point strictly to the local sandbox bank page — never to a real `upi://` link.

## 1. Customer Checkout Flow

1. A merchant calls `POST /v1/checkout/sessions` with their `rk_test_` API key (`amount`, `currency: "INR"`, optional `success_url`, `cancel_url`, `client_reference`, `fee_payer`).
2. `services/payments` creates a `checkout_sessions` row with a 30-minute expiry (configurable), stores only the SHA-256 hash of a 32-byte random `base64url` token, and returns `url = ${CHECKOUT_BASE_URL}/c/<token>` once.
3. The customer opens `/c/<token>` in a browser. The `services/checkout` BFF validates the token format (`^[A-Za-z0-9_-]{43}$`), looks up safe display fields via HMAC-signed `POST /internal/checkout/lookup`, and renders the checkout page.
4. The customer chooses a method (`card`, `upi`, or `netbanking`) and a sandbox outcome (`approve`, `decline`, or `timeout`):
   - **Card:** test card chooser only (no card-number input fields).
   - **UPI:** displays an SVG QR code (`data:image/svg+xml;base64,...`, rendered as an `<img>`) encoding `${CHECKOUT_BASE_URL}/c/<token>/sandbox` and plain text `test@rayspay` (never a `upi://` URI).
   - **Netbanking:** chooser with 3 fake test banks.
5. Submitting payment calls `POST /api/pay` on `services/checkout`, which forwards to HMAC-signed `POST /internal/checkout/pay` on `services/payments`.
6. `services/payments` locks the session row, ensures at most one payment is created, creates a payment with `capture_mode = 'automatic'`, and calls `services/simulator`.
7. When the simulator's `authorization_succeeded` callback commits, `services/payments` attempts automatic capture against LedgerGuard (reusing deterministic key `capture:<paymentId>`). On capture (or authorization failure), `checkout_sessions.status` moves to `'completed'` (and the API returns `"completed"` or `"failed"`). If auto-capture fails, the payment remains `authorized` for manual capture and a counts-only warning is logged.
8. While payment is in flight, the database row stays `'open'` and the API derives `"processing"`. The browser polls `GET /api/status` (capped per server) until the session finishes, then shows a result screen with a "Return to merchant" link only if `success_url` was set (or `cancel_url` on cancel).

## 2. Public vs Internal Surfaces

| Surface | Path | Auth |
| --- | --- | --- |
| Merchant API (`payments`) | `POST /v1/checkout/sessions`, `GET /v1/checkout/sessions/{id}` | Merchant `rk_test_` Bearer API key |
| Internal Checkout API (`payments`) | `POST /internal/checkout/lookup`, `POST /internal/checkout/pay`, `POST /internal/checkout/status` | HMAC-SHA256 (`CHECKOUT_INTERNAL_SECRET`, timestamp in seconds ±300 s) |
| Public Checkout BFF (`checkout`) | `GET /c/:token`, `GET /c/:token/sandbox`, `GET /api/session`, `POST /api/pay`, `GET /api/status`, `GET /p/:publicId`, `GET /api/link`, `POST /api/link/start`, `GET /health` | Opaque 32-byte session token or `pl_` public link ID (never holds merchant API keys) |
| Merchant Payment Links (`payments`) | `POST /v1/payment-links`, `GET /v1/payment-links`, `GET /v1/payment-links/{id}`, `POST /v1/payment-links/{id}/deactivate` | Merchant `rk_test_` API key or `rs_test_` session token |
| Internal Payment Links (`payments`) | `POST /internal/checkout/links/lookup`, `POST /internal/checkout/links/start` | HMAC-SHA256 (`CHECKOUT_INTERNAL_SECRET`, timestamp in seconds ±300 s) |

### Payment Links (`V12`)
- Payment links reuse `checkout_sessions` (`checkout_sessions.payment_link_id`) and the existing `/c/:token` UI and payment flow — no second payment path.
- Lock order is always `payment_links` (`FOR UPDATE`) → `checkout_sessions` (`FOR UPDATE`) → `merchants` (`FOR SHARE`) to prevent deadlocks.
- Exactly one unresolved payment attempt and at most one successful (`authorized`, `captured`, `refunded`) payment per link. If a link's active checkout session has **no payment yet**, a new start expires and replaces it (and neither public nor merchant status reports `payment_pending` for an unpaid session). Retry is also allowed after a real failure (`payment.status = 'failed'`).
- Deactivated, expired, or disabled-merchant links cannot start a payment (including unpaid sessions created earlier). Payments already started before deactivation, expiry, or merchant disable continue to settle normally.
- Public `/p/:publicId`, `/api/link`, and `/api/link/start` routes are rate-limited separately in `services/checkout`.

## 3. Threat Model

- **Token guessing:** Tokens are 32 random bytes encoded as `base64url` (43 chars). Only the SHA-256 hex digest is stored in PostgreSQL. Malformed tokens return a generic `404`.
- **Brute force & DoS:** `services/checkout` applies per-IP and per-token rate limits, body size caps, and a cap on concurrent status polls.
- **Open redirects:** `success_url` and `cancel_url` allow only `http:` or `https:` with no embedded credentials (`userinfo`), max `2048` characters, and are checked by `RealCardDataGuard`. The checkout BFF never auto-redirects with a server `3xx`; it only renders an explicit link when configured.
- **Double-pay & replay:** `POST /internal/checkout/pay` locks the `checkout_sessions` row with `FOR UPDATE`. Expired or already-completed sessions are rejected. If a session already has a `payment_id`, replays return the existing status without creating a second payment.
- **Disabled merchants:** Unpaid (`payment_id IS NULL`) checkout sessions of a disabled merchant return a generic `404 NOT_FOUND` on `lookup`, `status`, and `pay` (`SELECT disabled_at FROM merchants WHERE id = ? FOR SHARE` prevents a race with concurrent disable). Sessions that already have a submitted/authorized payment **still allow status checks, replay, and background auto-capture** via `ledger_ops` / `LedgerOpWorker` so an already-authorized bank hold settles cleanly instead of remaining orphaned.
- **Cross-merchant IDOR:** `GET /v1/checkout/sessions/{id}` filters by the authenticated `merchant_id`; requests from another merchant return `404`.
- **QR scan risk:** The UPI QR encodes only the sandbox confirmation page URL (`/c/<token>/sandbox`), never a `upi://` deep link or payment credentials.
- **Secret leakage & XSS:** `services/checkout` never holds merchant API keys or admin tokens, sets a strict CSP (`default-src 'self'; script-src 'self'; style-src 'self'`), disallows inline styles/scripts, and returns generic errors without leaking upstream bodies.

## 4. Known Limits

- Pending simulator callbacks live in memory and are lost if `services/simulator` restarts.
- Auto-capture is durably enqueued into `ledger_ops` (`V9`) when `authorization_succeeded` commits and retried in the background by `LedgerOpWorker` (including for payments that were already authorized before the merchant was disabled). Exhausted unknown outcomes move to `NEEDS_REVIEW` (retryable or closable via `/v1/admin/ledger-ops/{id}/{retry,close}`).
- `services/checkout` polls status rather than using push/SSE.
- The sandbox QR page uses the same public session token; anyone who scans it can choose Approve/Decline/Timeout until the session expires or finishes.
- Single currency (`INR` integer paise) and full refunds only.
