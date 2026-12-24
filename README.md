<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./docs/assets/rayspay-logo-dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="./docs/assets/rayspay-logo-light.png" />
    <img src="./docs/assets/rayspay-logo-light.png" alt="Rayspay" width="280" />
  </picture>
</p>

# Rays

The gateway of a test-mode, fake-money payment simulator.

> **TEST MODE ONLY — FAKE MONEY.** Never enter real card numbers or bank details. Rays is a learning and portfolio project, not a licensed payment service.

[![CI](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/ci.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/ci.yml)
[![Payments Service](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/payments.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/payments.yml)
[![Simulator Service](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/simulator.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/simulator.yml)
[![Checkout Service](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/checkout.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/checkout.yml)
[![Gateway End-to-End Flow](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/e2e.yml/badge.svg)](https://github.com/Yuvaraj-ui132/Rays/actions/workflows/e2e.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](./LICENSE)

## What this repo contains

| Service | Folder | Stack | Purpose |
| --- | --- | --- | --- |
| **Payments** | `services/payments` | Java 21, Spring Boot, PostgreSQL, Flyway | Gateway exposing `/v1` APIs (payments, checkout sessions, fees, multi-merchant admin, hash-chained audit log), idempotency, LedgerGuard integration, and transactional outbox |
| **Simulator** | `services/simulator` | Node 20, Express 5 | Fake bank sending HMAC-signed callbacks for scenarios like `success`, `insufficient_funds`, `bank_timeout`, `late_callback`, `duplicate_callback`, `out_of_order`, and seeded `random` |
| **Checkout** | `services/checkout` | Node 20, Express 5, React 18, Vite 6.4.6 | Customer-facing hosted checkout page (`http://127.0.0.1:3002/c/<token>`) with strict CSP, no card-number inputs, sandbox UPI QR page, and polling |

## Architecture

```mermaid
flowchart LR
  Customer["Customer browser"] -->|"GET /c/:token"| Checkout["checkout (hosted page)"]
  Checkout -->|"HMAC /internal/checkout/*"| Payments["payments (gateway)"]
  Client["Client / curl"] -->|"rk_test_ Bearer + Idempotency-Key"| Payments
  Admin["Operator"] -->|"X-Admin-Token /v1/admin/*"| Payments
  Payments --> PG[("PostgreSQL 16 (pgvector)")]
  Payments -->|"HMAC POST /v1/authorize"| Simulator["simulator (bank)"]
  Simulator -->|"HMAC callback"| Payments
  Payments -->|"HS256 JWT REST"| Ledger["LedgerGuard v1.0.1"]
  Ledger --> PG
  Payments -.->|"optional outbox relay"| Hookmend["hookmend (in Rayspay)"]
```

Webhook delivery needs [hookmend](https://github.com/Yuvaraj-ui132/hookmend) and is shown end to end in [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay). In Rays, `infra/docker-compose.yml` runs PostgreSQL, LedgerGuard (`ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1`), `simulator`, `payments`, and `checkout` with `OUTBOX_RELAY_ENABLED=false` so events remain `PENDING` in `outbox_events`.

## Quick start

Requires Docker and Node.js 20+.

1. Generate local dev secrets into a git-ignored `.env`:
   - Bash: `bash scripts/gen-dev-secrets.sh`
   - PowerShell: `powershell -ExecutionPolicy Bypass -File scripts/gen-dev-secrets.ps1`
2. Start PostgreSQL, LedgerGuard, simulator, payments, and checkout:
   ```bash
   docker compose --env-file .env -f infra/docker-compose.yml up -d --wait
   ```
3. Run the gateway end-to-end flow check (covers payments, checkout on port `3002`, fees, and scenarios):
   ```bash
   node scripts/e2e-payment-flow.mjs
   ```

To open a hosted checkout page manually, create a session with `POST /v1/checkout/sessions` and visit the returned `url` (`http://127.0.0.1:3002/c/<token>`).

To stop and remove containers and volumes:

```bash
docker compose --env-file .env -f infra/docker-compose.yml down -v
```

## API overview

| Method & Path | Auth | Purpose |
| --- | --- | --- |
| `POST /internal/merchants` | `X-Admin-Token` | Create a test merchant and return its `rk_test_` key once |
| `GET/POST /v1/admin/merchants` | `X-Admin-Token` | List or create merchants (also `rotate-key`, `disable`, `enable`) |
| `GET /v1/admin/audit` / `/verify` | `X-Admin-Token` | Read or verify the append-only SHA-256 hash-chained admin audit log |
| `POST /v1/payments` | `Bearer rk_test_...` + `Idempotency-Key` | Create a payment in `INR` paise (optional `fee_payer`: `merchant` or `customer`) |
| `POST /v1/payments/{id}/confirm` | `Bearer rk_test_...` + `Idempotency-Key` | Ask the simulator to run a test scenario |
| `POST /v1/payments/{id}/capture` | `Bearer rk_test_...` + `Idempotency-Key` | Capture an authorized payment and post to LedgerGuard |
| `POST /v1/payments/{id}/refunds` | `Bearer rk_test_...` + `Idempotency-Key` | Refund a captured payment in full via LedgerGuard reversal |
| `GET /v1/payments/{id}` / `GET /v1/payments` | `Bearer rk_test_...` | Read one payment or list payments |
| `POST /v1/checkout/sessions` | `Bearer rk_test_...` + optional `Idempotency-Key` | Create a hosted checkout session and return its one-time URL |
| `GET /v1/checkout/sessions/{id}` | `Bearer rk_test_...` | Read status and `payment_id` for a merchant's checkout session |
| `POST /internal/checkout/*` | Checkout HMAC | Internal `lookup`, `pay`, and `status` endpoints called by `services/checkout` |
| `POST /internal/processor-events` | Simulator HMAC | Receive signed callbacks from `simulator` |

See [docs/API.md](./docs/API.md) for request/response bodies, error codes, idempotency rules, and a `curl` walkthrough.

## Docs

- [docs/DESIGN.md](./docs/DESIGN.md) — gateway design, money rules, and integration summary
- [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md) — components, diagram, and payment states
- [docs/API.md](./docs/API.md) — HTTP endpoints, error codes, and idempotency
- [docs/CHECKOUT.md](./docs/CHECKOUT.md) — hosted checkout flow, threat model, and limits
- [docs/PAYMENTS-SERVICE.md](./docs/PAYMENTS-SERVICE.md) — schema, API keys, rate limits, and limits
- [docs/SIMULATOR.md](./docs/SIMULATOR.md) — scenarios, delays, signing, and limits
- [docs/LEDGER-CONTRACT.md](./docs/LEDGER-CONTRACT.md) — LedgerGuard `v1.0.1` REST contract
- [docs/WEBHOOKS.md](./docs/WEBHOOKS.md) — Hookmend contract (used when wired in Rayspay)

## Roadmap

- [x] Hosted checkout page (`services/checkout`) with auto-capture and sandbox QR page
- [x] Multi-merchant admin API (`/v1/admin/merchants`, key rotation, disable/enable)
- [x] Configurable fee payer (`fee_payer`: `merchant` or `customer`)
- [x] Append-only SHA-256 hash-chained admin audit log (`/v1/admin/audit`)
- [ ] Admin UI
- [ ] Per-merchant webhook secrets wiring

## Limits (on purpose)

- **Fake money only:** No real cards, banks, UPI, or payouts. A best-effort Luhn check rejects card-like strings.
- **No webhook delivery in this stack:** `hookmend` and the demo merchant receiver are not included here; `outbox_events` holds rows as `PENDING` until an external Hookmend is configured.
- **Hookmend startup secrets still checked:** `HookmendClient` validates `HOOKMEND_ADMIN_TOKEN` (>= 24 chars) and `RAYSPAY_INGEST_SECRET` (>= 32 bytes) when `payments` starts, even with `OUTBOX_RELAY_ENABLED=false`. The secret-generation scripts populate them automatically.
- **DB locks held during HTTP calls:** LedgerGuard capture/refund calls (and `OutboxRelay` when enabled) hold database locks and pooled connections during outbound HTTP calls (default pool size `16`).
- **Sandbox reversal approver:** Automatic approval by `rayspay-sandbox-approver` satisfies LedgerGuard's distinct-identity rule for test mode only; it is not real four-eyes control.
- **In-memory simulator callbacks:** Pending callbacks live in memory and are lost if the simulator restarts.
- **Single currency and full refunds only:** `INR` integer paise only; partial refunds are not implemented.

## TODO

- Rename Java package names (currently `com.rayspay.payments`) and environment variable names (such as `RAYSPAY_MODE`, `PAYMENTS_PROCESSOR_SECRET`, `RAYSPAY_INGEST_SECRET`) to Rays names in a separate change. They are kept unchanged for now so behavior matches the imported code.

## Part of Rayspay

Rays is part of the [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) project, which connects:

- [Rays](https://github.com/Yuvaraj-ui132/Rays) — payments gateway and bank simulator (this repo)
- [LedgerGuard](https://github.com/Yuvaraj-ui132/Ledgerguard) — double-entry ledger (`ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1`)
- [hookmend](https://github.com/Yuvaraj-ui132/hookmend) — webhook delivery gateway (`ghcr.io/yuvaraj-ui132/hookmend:v1.0.0`)
- [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) — full demo stack with webhook delivery, demo merchant receiver, and dashboard

This code was imported (without git history) from [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) commit `e0665affac500e81ebb51999adbff88ce8823e70`.

## Security, contributing, and license

- Security: see [SECURITY.md](./SECURITY.md).
- Contributing: see [CONTRIBUTING.md](./CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](./CODE_OF_CONDUCT.md).
- License: [MIT License](./LICENSE).
