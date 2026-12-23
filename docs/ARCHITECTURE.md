# Rays Architecture

> **TEST MODE ONLY — FAKE MONEY.** Rays never processes real currency, real cards, or real bank accounts.

See [docs/DESIGN.md](./DESIGN.md) for the gateway design, money rules, and integration contracts.

## Components

| Component | Source / Image | Stack | Responsibility |
| --- | --- | --- | --- |
| **Payments Service** | `services/payments` | Java 21, Spring Boot, PostgreSQL, Flyway | Public `/v1` API (payments, checkout sessions, fees, admin & audit), merchant API keys, payment state machine, idempotency, LedgerGuard client, simulator client, and transactional outbox. |
| **Hosted Checkout** | `services/checkout` | Node 20, Express 5, React 18, Vite 6.4.6 | Customer-facing hosted checkout BFF/UI (`/c/:token`) with strict CSP, no card-number inputs, sandbox UPI QR page, and status polling. |
| **Payment Simulator** | `services/simulator` | Node 20, Express 5 | Synthetic bank authorization callbacks with configurable scenarios and delays. |
| **LedgerGuard** (external) | `ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1` | Java 21, Spring Boot, PostgreSQL | Double-entry accounting, accounts, balanced journals, and two-step reversals. Consumed as a pinned image. |
| **Hookmend** (external, optional) | `ghcr.io/yuvaraj-ui132/hookmend:v1.0.0` | Node 20, Express 5, MongoDB 7, Redis 7 | Receives outbox events, signs webhooks, and delivers them to merchants. Not started in Rays Compose; see [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay). |

## Gateway Flow

```mermaid
flowchart LR
  Customer["Customer browser"] -->|"GET /c/:token"| Checkout["checkout (Node 20 + React 18)"]
  Checkout -->|"HMAC /internal/checkout/*"| Payments["payments (Java 21 + Spring Boot)"]
  Client["Client / Merchant API"] -->|"rk_test_ Bearer + Idempotency-Key"| Payments
  Admin["Operator"] -->|"X-Admin-Token /v1/admin/*"| Payments
  Payments --> PG[("PostgreSQL 16 (pgvector)")]
  Payments -->|"HMAC POST /v1/authorize"| Simulator["simulator (Node 20 + Express 5)"]
  Simulator -->|"HMAC POST /internal/processor-events"| Payments
  Payments -->|"HS256 JWT REST"| Ledger["LedgerGuard v1.0.1"]
  Ledger --> PG
  Payments -.->|"optional OutboxRelay + HMAC"| Hookmend["hookmend v1.0.0 (in Rayspay)"]
```

Without Hookmend, `OUTBOX_RELAY_ENABLED=false` keeps payment lifecycle events as `PENDING` rows in `outbox_events`.

## Payment States

- **`created`**: Payment created with test amount, currency, and idempotency key.
- **`authorized`**: Simulator approved a synthetic hold. No ledger journal is posted yet.
- **`captured`**: 3-leg `PAYMENT` journal posted to LedgerGuard (clearing debit, merchant credit, fee credit).
- **`failed`**: Payment failed authorization (terminal state).
- **`refunded`**: Captured payment reversed in full via LedgerGuard two-step reversal (terminal state).

```text
created ──▶ authorized ──▶ captured ──▶ refunded
   │            │
   ▼            ▼
 failed       failed
```
