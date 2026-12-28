# Merchant Webhooks (`hookmend v2.1.1`)

> **Note for Rays:** `hookmend` and the demo `merchant-receiver` are not included in this repository's Docker Compose stack. Webhook delivery is wired and demonstrated in the [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) repository and verified in CI against `hookmend v2.1.1` (pinned to peeled commit SHA `a2dc64e9be032fdb1e5d35847e9807607320454e`). In Rays, `infra/docker-compose.yml` sets `OUTBOX_RELAY_ENABLED=false` so the `payments` service starts without `hookmend` and keeps events as `PENDING` rows in `outbox_events`.

> **TEST MODE ONLY — FAKE MONEY.** Webhooks are delivered through `hookmend v2.1.1` (API + BullMQ worker, MongoDB 7 `rs0`, Redis 7).

## 1. Registering an Endpoint

One active webhook endpoint per merchant is supported in `v1`.

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/webhook-endpoints \
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: wh-register-1" \
  -d '{"url":"https://merchant.example/webhooks"}'
```

- **URL rules:** `https://` only unless `PAYMENTS_ALLOW_INSECURE_WEBHOOKS=true` (local demo stack only), no embedded credentials, no `#fragment`, max `2048` characters, and checked by `RealCardDataGuard`. When insecure webhooks are disabled, `WebhookUrlValidator` also rejects `localhost`, `*.localhost`, `*.internal`, `*.local`, IPv4 literals in loopback/private/link-local/metadata/CGNAT/multicast/reserved ranges (including decimal, octal, hex, and shorthand encodings), and IPv6 loopback/unspecified/ULA/link-local/multicast and IPv4-mapped forms. Hostnames are intentionally not DNS-resolved in Rays; DNS pinning runs in Hookmend delivery.
- **Backing source, per-merchant secret & schema provisioning:** `services/payments` creates or updates a `hookmend` source with slug `m-<merchantId>` (`38` chars, fitting hookmend's 41-char limit), adapter `generic-hmac`, shared ingest env var name `RAYSPAY_INGEST_SECRET`, and `generateOutgoingSecret: true` (requires `OUTGOING_SECRETS_KEY` on Hookmend `v2.1.2+`). The generated `outgoingSecret` is returned **once** on `201` creation, never stored in the Rays database (including saved idempotency responses), never logged, and omitted on idempotent replays or when updating an existing source (`409` path). Draft-07 JSON Schemas for all five event types are provisioned **outside any database transaction** via `POST /api/schemas` (`409 SCHEMA_EXISTS` treated as success). Responses expose `schemaStatus` (`pending`, `provisioned`, or `failed`) and `schemaLastError`. Provisioning failures never roll back or lose the endpoint; retry via audited admin endpoint `POST /v1/admin/webhooks/backfill-schemas`.
- **Manage & rotate:** `GET /v1/webhook-endpoints` lists caller endpoints (never returns `outgoingSecret`); `POST /v1/webhook-endpoints/{id}/rotate-secret` rotates the per-merchant outgoing signing secret outside any database transaction (`404` for other merchant's or missing endpoint, `409` for inactive endpoint, `503` if Hookmend fails); `DELETE /v1/webhook-endpoints/{id}` soft-deactivates the endpoint and its hookmend source. `POST /v1/admin/webhooks/backfill-schemas` (`X-Admin-Token`) retries schema provisioning for active endpoints.

## 2. Event Types & Payload Contract

Delivery is **at-least-once** and events **may arrive out of order** (especially during retries). Deduplicate by `eventId` (and the `x-hookmend-event-id` header). Every payload is a JSON object carrying a string `event` field (never secrets or keys).

- `payment.created`
- `payment.authorized`
- `payment.failed`
- `payment.captured`
- `payment.refunded`

**Core fields (required on all five events):**

| Field | JSON Type | Notes |
| --- | --- | --- |
| `event` | `string` | One of the five event types above |
| `eventId` | `string` | Outbox event UUID |
| `paymentId` | `string` | Payment UUID |
| `merchantId` | `string` | Merchant UUID |
| `amountPaise` | `integer` | Base payment amount in integer paise |
| `feePaise` | `integer` | Platform fee (2% half-up) in integer paise |
| `totalPaise` | `integer` | Total customer charge in integer paise |
| `netToMerchantPaise` | `integer` | Net merchant credit in integer paise |
| `feePayer` | `string` | `"merchant"` or `"customer"` |
| `currency` | `string` | `"INR"` |
| `status` | `string` | Payment status matching the event |
| `occurredAt` | `string` | ISO-8601 UTC timestamp |
| `createdAt` | `string` | ISO-8601 UTC timestamp |

**Event-specific optional fields:**
- `payment.authorized`, `payment.failed`: `processorEventId` (`string`)
- `payment.failed`: `reason` (`string`, included when non-blank)
- `payment.captured`: `ledgerCaptureJournalId` (`string`), `netPaise` (`integer`, **deprecated optional** legacy alias for `netToMerchantPaise`)
- `payment.refunded`: `ledgerCaptureJournalId` (`string`), `ledgerRefundJournalId` (`string`)

Example `payment.captured` payload (placeholders only):

```json
{
  "event": "payment.captured",
  "eventId": "0b5c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "paymentId": "5b0c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11",
  "merchantId": "11111111-2222-4333-8444-555555555555",
  "amountPaise": 10000,
  "feePaise": 200,
  "netPaise": 9800,
  "totalPaise": 10000,
  "netToMerchantPaise": 9800,
  "feePayer": "merchant",
  "currency": "INR",
  "status": "captured",
  "ledgerCaptureJournalId": "a7d1a9f0-2e11-4f3b-8e2a-5b0c7c7e2e5a",
  "occurredAt": "2026-12-19T14:00:01.123456Z",
  "createdAt": "2026-12-19T14:00:01.123456Z"
}
```

## 3. Hookmend Ingest Contract (`generic-hmac`, `v2.1.1`)

Rays sends `POST /ingest/m-<merchantId>` to Hookmend with:
- `content-type: application/json`
- `x-gateway-timestamp`: integer Unix epoch **milliseconds** (accepted within `±300 s`)
- `x-gateway-delivery-id`: unique id matching `^[A-Za-z0-9_-]{8,128}$` (Rays uses the `outbox_events.id` UUID, 36 chars, stable across retries)
- `x-gateway-signature`: `sha256=<64-char-lowercase-hex>` computed as:
  `HMAC-SHA256(secret, "${timestampMs}.${deliveryId}.${rawBody}")`
- JSON object body containing a string field `event` (the event type)

Responses: `200` = accepted or duplicate, `401` = bad signature or replay (rejected / stale timestamp / tampered delivery id), other `4xx` = rejected.

### Fixed Synthetic Test Vector

Shared reference vector verified by `HookmendClientTest`:
- `secret`: `synthetic-hookmend-test-secret-0123456789`
- `timestampMs`: `1700000000000`
- `deliveryId`: `0b5c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11`
- `rawBody`: `{"event":"payment.captured","amountPaise":10000}`
- signed string: `1700000000000.0b5c7c7e-2e5a-4f3b-8e2a-6d1a9f0c2e11.{"event":"payment.captured","amountPaise":10000}`
- expected hex: `12ec489d48442d54950f2dc6d0b1fb3e1702c2c08ea3bfdbe854cf6b29e1ab2e`
- `x-gateway-signature`: `sha256=12ec489d48442d54950f2dc6d0b1fb3e1702c2c08ea3bfdbe854cf6b29e1ab2e`

## 4. Outgoing Headers & Signature Verification

Hookmend sends a `POST` with:
- `content-type: application/json`
- `x-hookmend-event-id`: stable delivery/event UUID
- `x-hookmend-event-type`: e.g. `payment.captured`
- `x-hookmend-attempt`: 1-based attempt number
- `x-hookmend-timestamp`: Unix epoch **milliseconds** (`Date.now()`)
- `x-hookmend-signature`: `sha256=<64-char-lowercase-hex>` computed as:
  `HMAC-SHA256(OUTGOING_SIGNING_SECRET, "${timestamp}.${eventId}.${rawBody}")`

Reject timestamps older or newer than `5 minutes` (`300000 ms`) and compare digests in constant time over the **exact raw body bytes**.

### Node.js 20 example

```js
import { createHmac, timingSafeEqual } from "node:crypto";

export function verifyHookmendSignature(secret, headers, rawBodyBuffer) {
  const ts = headers["x-hookmend-timestamp"];
  const eventId = headers["x-hookmend-event-id"];
  const sig = headers["x-hookmend-signature"];
  if (!ts || !eventId || !sig || !sig.startsWith("sha256=")) return false;
  if (Math.abs(Date.now() - Number(ts)) > 300_000) return false;

  const expected = createHmac("sha256", secret)
    .update(`${ts}.${eventId}.`, "utf8")
    .update(rawBodyBuffer)
    .digest();
  const received = Buffer.from(sig.slice(7), "hex");
  return expected.length === received.length && timingSafeEqual(expected, received);
}
```

### Java 21 example

```java
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

boolean verify(String secret, String tsMs, String eventId, byte[] rawBody, String sigHeader) throws Exception {
    if (tsMs == null || eventId == null || sigHeader == null || !sigHeader.startsWith("sha256=")) return false;
    if (Math.abs(System.currentTimeMillis() - Long.parseLong(tsMs)) > 300_000L) return false;
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((tsMs + "." + eventId + ".").getBytes(StandardCharsets.UTF_8));
    mac.update(rawBody);
    byte[] expected = mac.doFinal();
    byte[] received = HexFormat.of().parseHex(sigHeader.substring(7));
    return MessageDigest.isEqual(expected, received);
}
```

## 5. Retries, Dead-Letter & Ordering

- **Payments outbox relay → hookmend:** Claims `PENDING` rows with `FOR UPDATE SKIP LOCKED`, signs with `x-gateway-timestamp` (**milliseconds**), `x-gateway-delivery-id` (the outbox row UUID, matching `^[A-Za-z0-9_-]{8,128}$`), and `x-gateway-signature` (`sha256=<hex>` over `${timestampMs}.${deliveryId}.${rawBody}`). Retries network errors, `429`, and `5xx` with exponential backoff + jitter up to `OUTBOX_RELAY_MAX_ATTEMPTS` (`10`) before `DEAD_LETTER`. Non-retryable `4xx` (including `401`) moves to `DEAD_LETTER` immediately. Hookmend's `200 { ok: true, deduplicated: true }` counts as `PUBLISHED`. Merchants without an active endpoint have rows marked `PUBLISHED` with `last_error = "no_endpoint"`.
- **Hookmend → merchant:** Retries `5xx`, `408`, `429`, and network errors up to `PROCESS_EVENT_ATTEMPTS` (`5`) with exponential backoff (`1 s` base, `30 s` max). `3xx` redirects, SSRF blocks, and other `4xx` move straight to `dead` (replayable via `POST /api/events/:id/requeue` on hookmend).

## 6. Sandbox Limits

> **WARNING — LOCAL DEMO ONLY.**
> - **Per-merchant outgoing signing secrets (required):** Rays sends `generateOutgoingSecret: true` when creating each new Hookmend source and exposes `POST /v1/webhook-endpoints/{id}/rotate-secret`. Hookmend **must** be configured with `OUTGOING_SECRETS_KEY` (32 bytes, base64-encoded), or webhook registration fails with `503 WEBHOOK_GATEWAY_UNAVAILABLE`. Rotation replaces the secret immediately with no overlap window.
> - **One shared ingest secret env var:** All merchant sources share `RAYSPAY_INGEST_SECRET` (documented design trade-off; rotate with Hookmend `v2.1.0+` overlap rotation below; per-merchant ingest secrets remain on the roadmap).
> - **`ALLOW_PRIVATE_DOWNSTREAM=true` and `PAYMENTS_ALLOW_INSECURE_WEBHOOKS=true`** are enabled **only** in local/CI isolated demo stacks so hookmend can deliver to `http://merchant-receiver:4001` or the simulator receiver. **Never enable either setting on a public deployment.**

## 7. Ingest Secret Rotation (Zero-Downtime, Hookmend `v2.1.0+`)

Hookmend `v2.1.0+` supports overlapping ingest secret rotation (`>= 32` bytes, distinct current and previous values, `validForHours` integer `1`–`168`):

1. **Add the new secret in Hookmend and restart:** keep the old value under a temporary env var (e.g., `RAYSPAY_INGEST_SECRET_PREV`), place the new secret in `RAYSPAY_INGEST_SECRET` (both `>= 32` bytes and distinct), and restart Hookmend API.
2. **Start overlap rotation:** call `POST /api/sources/:id/rotation` (Bearer admin token) with `{ "previousSecretEnvVar": "RAYSPAY_INGEST_SECRET_PREV", "validForHours": 24 }` so Hookmend accepts either secret during the overlap window.
3. **Switch Rays' signing secret and restart:** update `HOOKMEND_INGEST_SECRET` / `RAYSPAY_INGEST_SECRET` in `services/payments` to the new secret and restart `payments`.
4. **Watch `previousSecretLastUsedAt` go quiet:** poll `GET /api/sources` / `GET /api/sources/:id` and confirm `rotation.previousSecretLastUsedAt` stops advancing after in-flight retries finish.
5. **End rotation and clean up:** call `POST /api/sources/:id/rotation/end` (or wait for `rotation.validUntil` to expire), remove the old env var (`RAYSPAY_INGEST_SECRET_PREV`) from Hookmend, and restart.
