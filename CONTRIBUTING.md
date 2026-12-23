# Contributing to Rays

Thank you for your interest in contributing to Rays.

> **TEST MODE ONLY — FAKE MONEY:** Never add real card numbers, real bank details, or live payment provider integrations.

## Workflow

1. Create a branch from `main` (for example, `feat/short-description`, `fix/short-description`, or `docs/short-description`).
2. Keep changes focused and small.
3. Open a pull request against `main` and wait for all CI checks to pass.

## Repository Hygiene Rules

- **No secrets or `.env` files:** Only `.env.example` with placeholder values may be tracked. Never commit `.env`, `.env.local`, private keys, or API tokens.
- **Pinned GitHub Actions:** All actions in `.github/workflows/` must be pinned to a full 40-character commit SHA with a version comment.
- **Least-privilege workflows:** Keep top-level workflow permissions set to `contents: read` and grant write permissions only on the specific job that needs them.
- **Line endings & formatting:** Follow `.editorconfig` and `.gitattributes` (UTF-8, LF line endings).

## Running Tests

- **Payments (`services/payments`)** — requires Java 21, Maven, and Docker (for Testcontainers):
  ```bash
  cd services/payments
  mvn -B verify
  ```
- **Simulator (`services/simulator`)** — requires Node.js 20+:
  ```bash
  cd services/simulator
  npm ci
  npm test
  npm audit --omit=dev
  ```
- **Checkout (`services/checkout`)** — requires Node.js 20+:
  ```bash
  cd services/checkout
  npm ci
  npm test
  npm run build
  npm audit --omit=dev
  ```
- **End-to-end flow** — requires Docker Compose running (see [README.md](./README.md)):
  ```bash
  node scripts/e2e-payment-flow.mjs
  ```

## Security Reports

If you find a security vulnerability, follow [SECURITY.md](./SECURITY.md) instead of opening a public issue.
