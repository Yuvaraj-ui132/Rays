<a id="readme-top"></a>

<!-- PROJECT SHIELDS -->
<div align="center">

[![CI][ci-shield]][ci-url]
[![Payments Service][payments-shield]][payments-url]
[![Simulator Service][simulator-shield]][simulator-url]
[![Checkout Service][checkout-shield]][checkout-url]
[![Gateway End-to-End Flow][e2e-shield]][e2e-url]
[![Hookmend v2.1.1 Integration][hookmend-shield]][hookmend-url]
[![Tag v0.3.0][release-shield]][release-url]
[![MIT License][license-shield]][license-url]

</div>

<!-- PROJECT HEADER -->
<br />
<div align="center">
  <h1 align="center">Rays</h1>

  <p align="center">
    The gateway, bank simulator, and hosted checkout of a test-mode (fake money) payment simulator.
    <br />
    <a href="./docs/API.md"><strong>Explore the docs »</strong></a>
    <br />
    <br />
    <a href="#architecture">Architecture</a>
    &middot;
    <a href="https://github.com/Yuvaraj-ui132/Rays/issues/new">Report Bug</a>
    &middot;
    <a href="https://github.com/Yuvaraj-ui132/Rays/issues/new">Request Feature</a>
  </p>
</div>

> **TEST MODE ONLY — FAKE MONEY.** This repository is a test-mode payment simulator only and must never be used with real payment, card, or bank data.

<!-- DEMO_GIF_PLACEHOLDER -->

## System Boundaries & Verified Guarantees

| Area | Verified Guarantee / Boundary |
| :--- | :--- |
| **Payment Lifecycle & Outbox** | `create -> confirm -> capture -> refund` with integer paise, DB-enforced state triggers (`V1`–`V7`), idempotency keys, and transactional `outbox_events` relay |
| **DB Connection Safety** | Per-merchant Draft-07 schema provisioning runs outside DB transactions via `TransactionTemplate` (`V7`), handling `409 SCHEMA_EXISTS` idempotently with audited `POST /v1/admin/webhooks/backfill-schemas` |
| **Pinned Cross-Repo CI** | `Hookmend v2.1.1 Integration` pins Hookmend `v2.1.1` peeled SHA (`a2dc64e9be032fdb1e5d35847e9807607320454e`), guards with `git rev-parse HEAD`, masks secrets, and runs a pre-upload `grep -Fq` leak gate |
| **Negative Contract Checks** | CI proves tampered `amountPaise` → `401`, mutated delivery ID replay → `401` (`0` stored), byte-identical replay → `200` dedup, `±301s` timestamp → `401`, dotted delivery ID → `400`, real `401` → `DEAD_LETTER`, `5xx` → retry, and Ajv validation on all 5 real outbox payloads |
| **Honest Trade-Offs** | Schemas set `additionalProperties: true` (quarantines removals/type changes, tolerates additive fields); all merchant sources share one ingest secret (`RAYSPAY_INGEST_SECRET`), rotated zero-downtime via Hookmend `v2.1.0+` ([docs/WEBHOOKS.md](./docs/WEBHOOKS.md)) |

<!-- TABLE OF CONTENTS -->
<details>
  <summary>Table of Contents</summary>
  <ol>
    <li>
      <a href="#about-the-project">About The Project</a>
      <ul>
        <li><a href="#what-this-repo-contains">What This Repo Contains</a></li>
        <li><a href="#architecture">Architecture</a></li>
        <li><a href="#built-with">Built With</a></li>
      </ul>
    </li>
    <li>
      <a href="#getting-started">Getting Started</a>
      <ul>
        <li><a href="#prerequisites">Prerequisites</a></li>
        <li><a href="#installation">Installation</a></li>
      </ul>
    </li>
    <li>
      <a href="#usage--verification">Usage &amp; Verification</a>
      <ul>
        <li><a href="#api-overview">API Overview</a></li>
        <li><a href="#known-limitations">Known Limitations</a></li>
      </ul>
    </li>
    <li><a href="#roadmap">Roadmap</a></li>
    <li><a href="#part-of-rayspay">Part of Rayspay</a></li>
    <li><a href="#contributing">Contributing</a></li>
    <li><a href="#security">Security</a></li>
    <li><a href="#license">License</a></li>
    <li><a href="#contact">Contact</a></li>
  </ol>
</details>

<!-- ABOUT THE PROJECT -->
## About The Project

**Rays** implements the core payment gateway side of [Rayspay](https://github.com/Yuvaraj-ui132/RaysPay): merchant API keys, idempotency, database-enforced state transitions, LedgerGuard integration, configurable fee calculation (`fee_payer`: `merchant` or `customer`), multi-merchant admin endpoints with an append-only SHA-256 hash-chained audit log, a programmable fake bank simulator, and a customer-facing hosted checkout page (`services/checkout`) with strict CSP and zero card-number inputs.

### What This Repo Contains

| Service | Folder | Stack | Purpose |
| :--- | :--- | :--- | :--- |
| **Payments** | `services/payments` | Java 21, Spring Boot `4.2.1`, PostgreSQL, Flyway | Gateway exposing `/v1` APIs (payments, checkout sessions, fees, multi-merchant admin, hash-chained audit log), idempotency, LedgerGuard integration, and transactional outbox |
| **Simulator** | `services/simulator` | Node 20, Express `5` | Fake bank sending HMAC-signed callbacks for scenarios like `success`, `insufficient_funds`, `bank_timeout`, `late_callback`, `duplicate_callback`, `out_of_order`, and seeded `random` |
| **Checkout** | `services/checkout` | Node 20, Express `5.3.0`, React `18.3.1`, Vite `6.4.6` | Customer-facing hosted checkout page (`http://127.0.0.1:3002/c/<token>`) with strict CSP, no card-number inputs, sandbox UPI QR page, and polling |

### Architecture

```mermaid
flowchart LR
  Customer["Customer / Client"] -->|"HTTPS / HMAC"| Rays["Rays (Payments + Outbox)"]
  Rays -->|"HS256 JWT REST"| Ledger["LedgerGuard v1.0.1"]
  Rays -->|"HMAC + deliveryId"| Hookmend["Hookmend v2.1.1 (HMAC + Queue + Schema Repair)"]
  Hookmend -->|"Signed webhook"| Receiver["Receiver"]
  Rays <-->|"HMAC callbacks"| Sim["Simulator"]
```

Webhook delivery uses [hookmend](https://github.com/Yuvaraj-ui132/hookmend) (continuously verified in CI against `v2.1.1`) and is wired end to end in [Rayspay](https://github.com/Yuvaraj-ui132/RaysPay). In Rays, `infra/docker-compose.yml` runs PostgreSQL (`V1`–`V7`), LedgerGuard (`ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1`), `simulator`, `payments`, and `checkout` with `OUTBOX_RELAY_ENABLED=false` so events remain `PENDING` in `outbox_events`.

<p align="right">(<a href="#readme-top">back to top</a>)</p>

### Built With

[![Java][java-shield]][java-url] [![Spring Boot][spring-shield]][spring-url] [![Node.js][node-shield]][node-url] [![Express][express-shield]][express-url] [![React][react-shield]][react-url] [![Vite][vite-shield]][vite-url] [![PostgreSQL][postgres-shield]][postgres-url] [![Docker][docker-shield]][docker-url]

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- GETTING STARTED -->
## Getting Started

### Prerequisites

* **Docker & Docker Compose v2**
* **Node.js `>= 20`**
* **Java 21 & Maven 3.9+** (only if running `services/payments` tests outside CI)

### Installation

1. Generate local dev secrets into a git-ignored `.env`:
   * **Bash:**
     ```sh
     bash scripts/gen-dev-secrets.sh
     ```
   * **PowerShell:**
     ```powershell
     powershell -ExecutionPolicy Bypass -File scripts/gen-dev-secrets.ps1
     ```
2. Start PostgreSQL, LedgerGuard, simulator, payments, and checkout:
   ```sh
   docker compose --env-file .env -f infra/docker-compose.yml up -d --wait
   ```
3. Run the gateway end-to-end flow check (covers payments, checkout on port `3002`, fees, and scenarios):
   ```sh
   node scripts/e2e-payment-flow.mjs
   ```

To open a hosted checkout page manually, create a session with `POST /v1/checkout/sessions` and visit the returned `url` (`http://127.0.0.1:3002/c/<token>`).

To stop and remove containers and volumes:

```sh
docker compose --env-file .env -f infra/docker-compose.yml down -v
```

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- USAGE & VERIFICATION -->
## Usage & Verification

### API Overview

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

### Verified CI Tests (`163` total · `10/10` checks green on `main` `dd4b75d`)

| Suite | Command | Passing in CI |
| :--- | :--- | :---: |
| **Payments Service** (`services/payments`) | `mvn -f services/payments/pom.xml test -B` | **`141`** (`0` failed/skipped) |
| **Simulator Service** (`services/simulator`) | `npm ci && npm test` | **`13`** (`1` file) |
| **Checkout Service** (`services/checkout`) | `npm ci && npm test && npm run build` | **`9`** (`2` files) |

All `10/10` PR/main checks pass: `Hookmend v2.1.1 Integration`, `Payments Service Tests`, `Gateway End-to-End Flow`, `Ledger Contract Smoke Test`, `Checkout Tests`, `Simulator Tests`, `Analyze (java-kotlin)`, `Analyze (javascript-typescript)`, `CodeQL`, and `Repo Hygiene`.

### Documentation

- [docs/DESIGN.md](./docs/DESIGN.md) — gateway design, money rules, and integration summary
- [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md) — components, diagram, and payment states
- [docs/API.md](./docs/API.md) — HTTP endpoints, error codes, and idempotency
- [docs/CHECKOUT.md](./docs/CHECKOUT.md) — hosted checkout flow, threat model, and limits
- [docs/PAYMENTS-SERVICE.md](./docs/PAYMENTS-SERVICE.md) — schema, API keys, rate limits, and limits
- [docs/SIMULATOR.md](./docs/SIMULATOR.md) — scenarios, delays, signing, and limits
- [docs/LEDGER-CONTRACT.md](./docs/LEDGER-CONTRACT.md) — LedgerGuard `v1.0.1` REST contract
- [docs/WEBHOOKS.md](./docs/WEBHOOKS.md) — Hookmend contract (used when wired in Rayspay)
- [CHANGELOG.md](./CHANGELOG.md) — release history and migration notes

### Known Limitations

- **Fake money only:** No real cards, banks, UPI, or payouts. A best-effort Luhn check rejects card-like strings.
- **No webhook delivery in this stack:** `hookmend` and the demo merchant receiver are not included here; `outbox_events` holds rows as `PENDING` until an external Hookmend is configured. In CI, `hookmend-integration.yml` tests against pinned Hookmend `v2.1.1`.
- **Schema evolution & shared ingest secret:** Draft-07 event schemas provisioned on Hookmend set `additionalProperties: true` so additive fields are tolerated while removals or type changes are quarantined. All merchant sources share one ingest secret (`RAYSPAY_INGEST_SECRET`) as a documented design trade-off; rotate it with zero downtime via Hookmend `v2.1.0+` overlap rotation (see [docs/WEBHOOKS.md](./docs/WEBHOOKS.md)).
- **Hookmend startup secrets still checked:** `HookmendClient` (and all other services via shared `SecretValidator` / `requireStrongSecret`) rejects blank, shorter-than-32-byte, `change-me`, `replace_with_*`, and `example`/`placeholder` secret values at startup, even with `OUTBOX_RELAY_ENABLED=false`. Generate valid random values with `scripts/gen-dev-secrets.sh` or `scripts/gen-dev-secrets.ps1`.
- **DB locks held during HTTP calls:** `PaymentApiService`, `OutboxRelay` (when enabled), `CheckoutInternalService`, and `WebhookEndpointService` (source sync/deactivation; schema provisioning runs outside the TX) hold database connections/locks during outbound HTTP calls (default Hikari pool size `16`). See [docs/DESIGN.md](./docs/DESIGN.md#10-known-limitations).
- **Rate limits & audit coalescing:** In-memory single-instance limits (`300/min` IP, `1200/min` signed callbacks via `PAYMENTS_RATE_LIMIT_CALLBACK_PER_MINUTE`, `60/min` API key). Failed `X-Admin-Token` attempts coalesce in memory per client IP per rolling minute into one `admin.auth_failed` audit row.
- **Sandbox reversal approver:** Automatic approval by `rayspay-sandbox-approver` satisfies LedgerGuard's distinct-identity rule for test mode only; it is not real four-eyes control.
- **In-memory simulator callbacks:** Pending callbacks live in memory and are lost if the simulator restarts.
- **Single currency and full refunds only:** `INR` integer paise only; partial refunds are not implemented.

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- ROADMAP -->
## Roadmap

- [x] Hosted checkout page (`services/checkout`) with auto-capture and sandbox QR page (`v0.2.0`)
- [x] Multi-merchant admin API (`/v1/admin/merchants`, key rotation, disable/enable) (`v0.2.0`)
- [x] Configurable fee payer (`fee_payer`: `merchant` or `customer`) (`v0.2.0`)
- [x] Append-only SHA-256 hash-chained admin audit log (`/v1/admin/audit`) (`v0.2.0`)
- [x] Per-merchant Draft-07 schema provisioning, out-of-TX provisioning (`V7`), and pinned Hookmend `v2.1.1` CI integration (`v0.3.0`)
- [x] Rename Java package (`com.rays.payments`), Maven `groupId` (`com.rays`), simulator package (`@rays/simulator`), and add `RAYS_*` env var aliases with legacy fallbacks (`RAYSPAY_*`, `PAYMENTS_PROCESSOR_SECRET`)

> **Future cross-repo enhancement:** Per-merchant ingest secret wiring depends on Hookmend adding encrypted per-source ingest secrets (currently Hookmend `v2.1.1` reads named env vars for ingest). Until then, Rays uses the shared ingest secret with zero-downtime overlap rotation documented in [docs/WEBHOOKS.md](./docs/WEBHOOKS.md).

<p align="right">(<a href="#readme-top">back to top</a>)</p>

## Part of Rayspay

Rays is part of the [Rayspay](https://github.com/Yuvaraj-ui132/RaysPay) project, which connects:

- [Rays](https://github.com/Yuvaraj-ui132/Rays) — payments gateway, bank simulator, and hosted checkout (this repo, tag `v0.3.0`)
- [LedgerGuard](https://github.com/Yuvaraj-ui132/Ledgerguard) — double-entry ledger (`ghcr.io/yuvaraj-ui132/ledgerguard:v1.0.1`)
- [hookmend](https://github.com/Yuvaraj-ui132/hookmend) — webhook delivery gateway (CI pinned to `v2.1.1` `a2dc64e9be032fdb1e5d35847e9807607320454e`)
- [Rayspay](https://github.com/Yuvaraj-ui132/RaysPay) — full demo stack with webhook delivery, demo merchant receiver, and dashboard

This code was imported (without git history) from [Rayspay](https://github.com/Yuvaraj-ui132/RaysPay) commit `e0665affac500e81ebb51999adbff88ce8823e70`.

<!-- CONTRIBUTING -->
## Contributing

See [CONTRIBUTING.md](./CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](./CODE_OF_CONDUCT.md).

## Security

See [SECURITY.md](./SECURITY.md) instead of opening a public issue for vulnerabilities.

## License

Distributed under the MIT License. See [LICENSE](./LICENSE).

## Contact

Yuvaraj Murkunde · [GitHub][github-profile] · [yuvarajbmbm@gmail.com](mailto:yuvarajbmbm@gmail.com)

Project Link: [https://github.com/Yuvaraj-ui132/Rays](https://github.com/Yuvaraj-ui132/Rays)

<p align="right">(<a href="#readme-top">back to top</a>)</p>

<!-- MARKDOWN LINKS & IMAGES -->
[ci-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/ci.yml/badge.svg
[ci-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/ci.yml
[payments-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/payments.yml/badge.svg
[payments-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/payments.yml
[simulator-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/simulator.yml/badge.svg
[simulator-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/simulator.yml
[checkout-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/checkout.yml/badge.svg
[checkout-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/checkout.yml
[e2e-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/e2e.yml/badge.svg
[e2e-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/e2e.yml
[hookmend-shield]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/hookmend-integration.yml/badge.svg
[hookmend-url]: https://github.com/Yuvaraj-ui132/Rays/actions/workflows/hookmend-integration.yml
[release-shield]: https://img.shields.io/badge/tag-v0.3.0-7c3aed?style=flat-square
[release-url]: https://github.com/Yuvaraj-ui132/Rays/releases/tag/v0.3.0
[license-shield]: https://img.shields.io/badge/license-MIT-blue.svg?style=flat-square
[license-url]: ./LICENSE
[github-profile]: https://github.com/Yuvaraj-ui132
[java-shield]: https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white
[java-url]: https://openjdk.org/
[spring-shield]: https://img.shields.io/badge/Spring_Boot-4.2.1-6DB33F?style=flat-square&logo=springboot&logoColor=white
[spring-url]: https://spring.io/projects/spring-boot
[node-shield]: https://img.shields.io/badge/Node.js-20%2B-339933?style=flat-square&logo=nodedotjs&logoColor=white
[node-url]: https://nodejs.org/
[express-shield]: https://img.shields.io/badge/Express-5-000000?style=flat-square&logo=express&logoColor=white
[express-url]: https://expressjs.com/
[react-shield]: https://img.shields.io/badge/React-18.3.1-20232A?style=flat-square&logo=react&logoColor=61DAFB
[react-url]: https://react.dev/
[vite-shield]: https://img.shields.io/badge/Vite-6.4.6-646CFF?style=flat-square&logo=vite&logoColor=white
[vite-url]: https://vite.dev/
[postgres-shield]: https://img.shields.io/badge/PostgreSQL-16_%2B_pgvector-4169E1?style=flat-square&logo=postgresql&logoColor=white
[postgres-url]: https://www.postgresql.org/
[docker-shield]: https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square&logo=docker&logoColor=white
[docker-url]: https://www.docker.com/
