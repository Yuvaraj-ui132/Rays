# Merchant Webhooks (`hookmend v1.0.0`)

> **Note for Rays:** `hookmend` and the demo `merchant-receiver` are not included in this repository's Docker Compose stack. Webhook delivery is wired and demonstrated in the [Rayspay](https://github.com/Yuvaraj-ui132/Rayspay) repository. In Rays, `infra/docker-compose.yml` sets `OUTBOX_RELAY_ENABLED=false` so the `payments` service starts without `hookmend` and keeps events as `PENDING` rows in `outbox_events`.

> **TEST MODE ONLY — FAKE MONEY.** Webhooks are delivered through `ghcr.io/yuvaraj-ui132/hookmend:v1.0.0` (single-container API + BullMQ worker, MongoDB 7 `rs0`, Redis 7).

## 1. Registering an Endpoint

One active webhook endpoint per merchant is supported in `v1`.

```bash
curl -sS -X POST http://127.0.0.1:8080/v1/webhook-endpoints \
  -H "Authorization: Bearer rk_test_xxx" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: wh-register-1" \
  -d '{"url":"https://merchant.example/webhooks"}'
```

- **URL rules:** `https://` only unless `PAYMENTS_ALLOW_INSECURE_WEBHOOKS=true` (local demo stack only), no embedded credentials, no `#fragment`, max `2048` characters, and checked by `RealCardDataGuard`.
- **Backing source:** `services/payments` creates or updates a `hookmend` source with slug `m-<merchantId>` (`38` chars, fitting hookmend `v1.0.0`'s 41-char limit), adapter `generic-hmac`, and shared env var name `RAYSPAY_INGEST_SECRET`.
- **Manage:** `GET /v1/webhook-endpoints` lists caller endpoints; `DELETE /v1/webhook-endpoints/{id}` soft-deactivates the endpoint and its hookmend source.

## 2. Event Types & Example Payloads

Delivery is **at-least-once** and events **may arrive out of order** (especially during retries). Deduplicate by `eventId` (and the `x-hookmend-event-id` header). Every payload includes `event`, `eventId`, `paymentId`, `occurredAt`, and payment metadata (never secrets or keys).

- `payment.created`
- `payment.authorized`
- `payment.failed`
- `payment.captured`
- `payment.refunded`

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
  "currency": "INR",
  "status": "captured",
  "ledgerCaptureJournalId": "a7d1a9f0-2e11-4f3b-8e2a-5b0c7c7e2e5a",
  "occurredAt": "2026-12-19T14:00:01.123456Z",
  "createdAt": "2026-12-19T14:00:01.123456Z"
}
```

## 3. Outgoing Headers & Signature Verification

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

## 4. Retries, Dead-Letter & Ordering

- **Payments outbox relay → hookmend:** Claims `PENDING` rows with `FOR UPDATE SKIP LOCKED`, signs with `x-gateway-timestamp` (**milliseconds**), `x-gateway-delivery-id` (the outbox row UUID, no dots), and `x-gateway-signature`. Retries network errors, `429`, and `5xx` with exponential backoff + jitter up to `OUTBOX_RELAY_MAX_ATTEMPTS` (`10`) before `DEAD_LETTER`. Non-retryable `4xx` moves to `DEAD_LETTER` immediately. Hookmend's `200 { ok: true, deduplicated: true }` counts as `PUBLISHED`. Merchants without an active endpoint have rows marked `PUBLISHED` with `last_error = "no_endpoint"`.
- **Hookmend → merchant:** Retries `5xx`, `408`, `429`, and network errors up to `PROCESS_EVENT_ATTEMPTS` (`5`) with exponential backoff (`1 s` base, `30 s` max). `3xx` redirects, SSRF blocks, and other `4xx` move straight to `dead` (replayable via `POST /api/events/:id/requeue` on hookmend).

## 5. Sandbox Limits (v1)

> **WARNING — LOCAL DEMO ONLY.**
> - **One shared outgoing signing secret:** Hookmend `v1.0.0` uses a single global `OUTGOING_SIGNING_SECRET` for all merchants (per-merchant outgoing secrets require a future hookmend feature).
> - **One shared ingest secret env var:** All merchant sources share `RAYSPAY_INGEST_SECRET`.
> - **`ALLOW_PRIVATE_DOWNSTREAM=true` and `PAYMENTS_ALLOW_INSECURE_WEBHOOKS=true`** are enabled **only** in the local Docker Compose demo stack so hookmend can deliver to `http://merchant-receiver:4001`. **Never enable either setting on a public deployment.**
