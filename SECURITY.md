# Security Policy

> **Reminder:** Rays operates in **TEST MODE ONLY** with **FAKE MONEY**. Never submit or test with real card numbers, real bank details, or real credentials.

## Reporting a Vulnerability

**Please do not open public GitHub issues for security vulnerabilities.**

Instead, report vulnerabilities privately through GitHub's **Private Vulnerability Reporting** feature:

1. Open the repository's **Security** tab on GitHub: `https://github.com/Yuvaraj-ui132/Rays/security/advisories`
2. Click **"Report a vulnerability"** (or go to `https://github.com/Yuvaraj-ui132/Rays/security/advisories/new`).
3. Include a clear description of the issue, affected component(s), reproduction steps, and possible impact.

## Response Times

- **Initial acknowledgment:** within **48 hours** of report submission.
- **Triage & severity assessment:** within **5 business days**.
- **Status updates & fix plan:** provided at least **weekly** until resolved.

## Scope & Hygiene

- Never commit `.env` files, private keys, API tokens, or real financial/personal data.
- CI checks for tracked `.env` files and secret patterns on every push and pull request.
- GitHub Actions workflows use read-only permissions except where a job explicitly needs write access, and actions are pinned to full commit SHAs.
