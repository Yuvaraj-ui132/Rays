import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHmac, randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import http from "node:http";
import { resolve } from "node:path";

function loadEnv(filePath) {
  const env = {};
  for (const line of readFileSync(filePath, "utf8").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const eq = trimmed.indexOf("=");
    if (eq > 0) env[trimmed.slice(0, eq)] = trimmed.slice(eq + 1);
  }
  return env;
}

const env = loadEnv(resolve(".env"));
const PAYMENTS_URL = `http://127.0.0.1:${env.PAYMENTS_PORT || 8080}`;
const HOOKMEND_URL = `http://127.0.0.1:${env.HOOKMEND_DIRECT_PORT || 3000}`;
const RECEIVER_URL = `http://127.0.0.1:${env.RECEIVER_PORT || 4001}`;
const PROXY_PORT = Number(process.env.HOOKMEND_PROXY_PORT || 3005);

const PAYMENTS_ADMIN_TOKEN = env.PAYMENTS_ADMIN_TOKEN;
const HOOKMEND_ADMIN_TOKEN = process.env.ADMIN_API_TOKEN || env.HOOKMEND_ADMIN_TOKEN;
const INGEST_SECRET = process.env.RAYSPAY_INGEST_SECRET || env.RAYSPAY_INGEST_SECRET;
const DB_USER = env.PAYMENTS_DB_USER;
const DB_NAME = env.PAYMENTS_DB;

assert.ok(PAYMENTS_ADMIN_TOKEN, "PAYMENTS_ADMIN_TOKEN required");
assert.ok(HOOKMEND_ADMIN_TOKEN, "HOOKMEND_ADMIN_TOKEN required");
assert.ok(INGEST_SECRET, "RAYSPAY_INGEST_SECRET required");

function signHookmend(secret, tsMs, deliveryId, rawBodyBuffer) {
  const mac = createHmac("sha256", secret);
  mac.update(`${tsMs}.${deliveryId}.`, "utf8");
  mac.update(rawBodyBuffer);
  return `sha256=${mac.digest("hex")}`;
}

async function httpJson(url, options = {}) {
  const res = await fetch(url, options);
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = text;
  }
  return { status: res.status, json, text };
}

function psqlQuery(sql) {
  return execFileSync(
    "docker",
    [
      "compose",
      "--env-file",
      ".env",
      "-f",
      "infra/docker-compose.yml",
      "exec",
      "-T",
      "postgres",
      "psql",
      "-U",
      DB_USER,
      "-d",
      DB_NAME,
      "-t",
      "-A",
      "-c",
      sql
    ],
    { encoding: "utf8" }
  ).trim();
}

function startProxy() {
  let force503Count = 0;
  let force401Count = 0;

  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", async () => {
      const bodyBuf = Buffer.concat(chunks);
      const urlPath = req.url || "/";

      if (req.method === "POST" && urlPath === "/ingest/m-ci-force-401") {
        force401Count++;
        res.writeHead(401, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: "SIGNATURE_INVALID" }));
        return;
      }

      if (req.method === "POST" && urlPath === "/ingest/m-ci-force-503") {
        force503Count++;
        if (force503Count <= 2) {
          res.writeHead(503, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: "TRANSIENT_FAILURE" }));
          return;
        }
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ ok: true, deduplicated: false }));
        return;
      }

      const HOP_BY_HOP = new Set([
        "host",
        "content-length",
        "connection",
        "upgrade",
        "http2-settings",
        "keep-alive",
        "transfer-encoding",
        "te",
        "proxy-authenticate",
        "proxy-authorization",
        "trailer",
        "expect"
      ]);
      const headers = {};
      for (const [k, v] of Object.entries(req.headers)) {
        if (HOP_BY_HOP.has(k.toLowerCase())) continue;
        if (typeof v === "string") headers[k] = v;
      }
      if (bodyBuf.length > 0) {
        headers["content-length"] = String(bodyBuf.length);
      }

      const hookmendParsed = new URL(HOOKMEND_URL);
      const proxyReq = http.request(
        {
          hostname: hookmendParsed.hostname,
          port: hookmendParsed.port || 80,
          path: urlPath,
          method: req.method,
          headers
        },
        (proxyRes) => {
          const respChunks = [];
          proxyRes.on("data", (c) => respChunks.push(c));
          proxyRes.on("end", () => {
            const respBuf = Buffer.concat(respChunks);
            const outHeaders = {
              "content-type": proxyRes.headers["content-type"] || "application/json",
              "content-length": String(respBuf.length)
            };
            res.writeHead(proxyRes.statusCode || 502, outHeaders);
            res.end(respBuf);
          });
        }
      );
      proxyReq.on("error", (err) => {
        console.error("PROXY_ERROR:", req.method, urlPath, err?.code || err?.message);
        res.writeHead(502, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: "PROXY_ERROR" }));
      });
      if (bodyBuf.length > 0) {
        proxyReq.write(bodyBuf);
      }
      proxyReq.end();
    });
  });

  return new Promise((resolveListen, rejectListen) => {
    server.once("error", rejectListen);
    server.listen(PROXY_PORT, "0.0.0.0", () => {
      resolveListen({
        server,
        getCounts: () => ({ force401Count, force503Count }),
        close: () => new Promise((cb) => server.close(cb))
      });
    });
  });
}

async function createMerchant(name) {
  const { status, json } = await httpJson(`${PAYMENTS_URL}/internal/merchants`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Admin-Token": PAYMENTS_ADMIN_TOKEN },
    body: JSON.stringify({ name })
  });
  assert.equal(status, 201, `create merchant failed: ${status}`);
  return { merchantId: json.merchantId, apiKey: json.apiKey };
}

async function createPayment(apiKey, amountPaise) {
  const { status, json } = await httpJson(`${PAYMENTS_URL}/v1/payments`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${apiKey}`,
      "Idempotency-Key": `hm-create-${randomUUID()}`
    },
    body: JSON.stringify({ amountPaise, currency: "INR" })
  });
  assert.equal(status, 201, `create payment failed: ${status}`);
  return json.id;
}

async function waitForPaymentStatus(apiKey, paymentId, expected, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  let last = "unknown";
  while (Date.now() < deadline) {
    const { status, json } = await httpJson(`${PAYMENTS_URL}/v1/payments/${paymentId}`, {
      headers: { Authorization: `Bearer ${apiKey}` }
    });
    assert.equal(status, 200);
    last = json.status;
    if (last === expected) return json;
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error(`Payment ${paymentId} stayed in '${last}', expected '${expected}'`);
}

async function waitForOutboxRow(paymentId, predicate, desc, timeoutMs = 25_000) {
  const deadline = Date.now() + timeoutMs;
  let last = "";
  while (Date.now() < deadline) {
    last = psqlQuery(
      `SELECT status || '|' || retry_count || '|' || COALESCE(last_error, '') FROM outbox_events WHERE aggregate_id = '${paymentId}' LIMIT 1`
    );
    if (last) {
      const [st, retriesStr, err] = last.split("|");
      const row = { status: st, retryCount: Number(retriesStr), lastError: err };
      if (predicate(row)) return row;
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error(`Timed out waiting for outbox ${desc} on ${paymentId}; last=${last}`);
}

async function fetchHookmendEvents(sourceSlug) {
  const { status, json } = await httpJson(
    `${HOOKMEND_URL}/api/events?sourceSlug=${encodeURIComponent(sourceSlug)}&limit=100`,
    { headers: { Authorization: `Bearer ${HOOKMEND_ADMIN_TOKEN}` } }
  );
  assert.equal(status, 200, `GET /api/events failed: ${status}`);
  return Array.isArray(json?.items) ? json.items : [];
}

async function main() {
  const proxy = await startProxy();
  console.log(`PASS: proxy listening on 0.0.0.0:${PROXY_PORT} -> ${HOOKMEND_URL}`);

  try {
    // 1. Happy path: create merchant, register receiver URL (provisions source + 5 draft-07 schemas)
    const m = await createMerchant(`HM E2E ${randomUUID()}`);
    const slug = `m-${m.merchantId}`;

    const reg = await httpJson(`${PAYMENTS_URL}/v1/webhook-endpoints`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${m.apiKey}`,
        "Idempotency-Key": `hm-ep-${randomUUID()}`
      },
      body: JSON.stringify({ url: `${RECEIVER_URL}/receive` })
    });
    assert.equal(reg.status, 201, `register webhook endpoint expected 201 got ${reg.status}`);
    assert.equal(reg.json.hookmendSlug, slug);
    console.log("PASS: registered merchant webhook endpoint and provisioned source + schemas");

    // 2. Payment lifecycle: create -> confirm(success) -> capture -> refund
    const p1 = await createPayment(m.apiKey, 10_000);
    const c1 = await httpJson(`${PAYMENTS_URL}/v1/payments/${p1}/confirm`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${m.apiKey}`,
        "Idempotency-Key": `hm-c1-${randomUUID()}`
      },
      body: JSON.stringify({ testScenario: "success" })
    });
    assert.equal(c1.status, 202);
    await waitForPaymentStatus(m.apiKey, p1, "authorized");

    const cap = await httpJson(`${PAYMENTS_URL}/v1/payments/${p1}/capture`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${m.apiKey}`,
        "Idempotency-Key": `hm-cap-${randomUUID()}`
      },
      body: "{}"
    });
    assert.equal(cap.status, 200);

    const ref = await httpJson(`${PAYMENTS_URL}/v1/payments/${p1}/refunds`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${m.apiKey}`,
        "Idempotency-Key": `hm-ref-${randomUUID()}`
      },
      body: "{}"
    });
    assert.equal(ref.status, 201);

    // Also run a declined payment so all 5 event types (including payment.failed) are verified
    const p2 = await createPayment(m.apiKey, 5_000);
    const c2 = await httpJson(`${PAYMENTS_URL}/v1/payments/${p2}/confirm`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${m.apiKey}`,
        "Idempotency-Key": `hm-c2-${randomUUID()}`
      },
      body: JSON.stringify({ testScenario: "insufficient_funds" })
    });
    assert.equal(c2.status, 202);
    await waitForPaymentStatus(m.apiKey, p2, "failed");

    const expectedTypes = new Set([
      "payment.created",
      "payment.authorized",
      "payment.failed",
      "payment.captured",
      "payment.refunded"
    ]);
    const deadline = Date.now() + 30_000;
    let events = [];
    while (Date.now() < deadline) {
      events = await fetchHookmendEvents(slug);
      const deliveredTypes = new Set(events.filter((e) => e.status === "delivered").map((e) => e.eventType));
      if (events.length === 6 && events.every((e) => e.status === "delivered") &&
          [...expectedTypes].every((t) => deliveredTypes.has(t))) {
        break;
      }
      await new Promise((r) => setTimeout(r, 300));
    }

    assert.equal(events.length, 6, `expected 6 Hookmend events got ${events.length}`);
    for (const ev of events) {
      assert.equal(ev.status, "delivered", `event ${ev.eventType} (${ev.eventId}) status=${ev.status}`);
    }
    const seenEventIds = new Set(events.map((e) => e.eventId));
    assert.equal(seenEventIds.size, 6, "duplicate eventId stored in Hookmend");

    // Verify receiver saw each delivery id exactly once
    const statsRes = await httpJson(`${RECEIVER_URL}/__stats`);
    assert.equal(statsRes.status, 200);
    for (const ev of events) {
      assert.equal(
        statsRes.json.stats[ev.eventId],
        1,
        `receiver count for ${ev.eventId} expected 1 got ${statsRes.json.stats[ev.eventId]}`
      );
    }
    console.log("PASS: all 5 event types (6 events) delivered exactly once via Hookmend v2.0.0");

    // 3. Direct negative cases against real Hookmend v2.0.0
    const countBefore = events.length;
    const negTs = String(Date.now());
    const negDelId = randomUUID();
    const negBody = Buffer.from(JSON.stringify({
      event: "payment.created",
      eventId: negDelId,
      paymentId: randomUUID(),
      merchantId: m.merchantId,
      amountPaise: 1000,
      feePaise: 20,
      totalPaise: 1000,
      netToMerchantPaise: 980,
      feePayer: "merchant",
      currency: "INR",
      status: "created",
      occurredAt: new Date().toISOString(),
      createdAt: new Date().toISOString()
    }), "utf8");
    const negSig = signHookmend(INGEST_SECRET, negTs, negDelId, negBody);

    // 3a. Accept baseline valid event
    const okIngest = await httpJson(`${HOOKMEND_URL}/ingest/${slug}`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-gateway-timestamp": negTs,
        "x-gateway-delivery-id": negDelId,
        "x-gateway-signature": negSig
      },
      body: negBody
    });
    assert.equal(okIngest.status, 200, `baseline ingest expected 200 got ${okIngest.status}`);

    // 3b. Byte-identical replay -> 200 deduplicated:true
    const dupIngest = await httpJson(`${HOOKMEND_URL}/ingest/${slug}`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-gateway-timestamp": negTs,
        "x-gateway-delivery-id": negDelId,
        "x-gateway-signature": negSig
      },
      body: negBody
    });
    assert.equal(dupIngest.status, 200, `duplicate replay expected 200 got ${dupIngest.status}`);
    assert.equal(dupIngest.json?.deduplicated, true, "duplicate replay must return deduplicated:true");

    // 3c. Tampered body -> 401
    const tamperedBody = Buffer.from(negBody.toString("utf8").replace("1000", "9999"), "utf8");
    const badBodyRes = await httpJson(`${HOOKMEND_URL}/ingest/${slug}`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-gateway-timestamp": negTs,
        "x-gateway-delivery-id": negDelId,
        "x-gateway-signature": negSig
      },
      body: tamperedBody
    });
    assert.equal(badBodyRes.status, 401, `tampered body expected 401 got ${badBodyRes.status}`);

    // 3d. Replayed with DIFFERENT delivery id -> 401 and no new event stored
    const replayDelId = randomUUID();
    const replayRes = await httpJson(`${HOOKMEND_URL}/ingest/${slug}`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-gateway-timestamp": negTs,
        "x-gateway-delivery-id": replayDelId,
        "x-gateway-signature": negSig
      },
      body: negBody
    });
    assert.equal(replayRes.status, 401, `different delivery-id replay expected 401 got ${replayRes.status}`);

    // 3e. Timestamp 301 s in the past -> 401
    const staleTs = String(Date.now() - 301_000);
    const staleDelId = randomUUID();
    const staleSig = signHookmend(INGEST_SECRET, staleTs, staleDelId, negBody);
    const staleRes = await httpJson(`${HOOKMEND_URL}/ingest/${slug}`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-gateway-timestamp": staleTs,
        "x-gateway-delivery-id": staleDelId,
        "x-gateway-signature": staleSig
      },
      body: negBody
    });
    assert.equal(staleRes.status, 401, `stale timestamp (-301s) expected 401 got ${staleRes.status}`);

    const afterNegEvents = await fetchHookmendEvents(slug);
    assert.equal(
      afterNegEvents.length,
      countBefore + 1,
      `expected only baseline event added (${countBefore + 1}), got ${afterNegEvents.length}`
    );
    console.log("PASS: negative ingest checks (dedup 200, tampered 401, changed deliveryId 401, stale -301s 401)");

    // 4. OutboxRelay error handling: 401 -> DEAD_LETTER immediately; 503 -> retried then PUBLISHED
    const m401 = await createMerchant(`HM 401 ${randomUUID()}`);
    psqlQuery(
      `INSERT INTO webhook_endpoints (id, merchant_id, url, hookmend_source_id, hookmend_slug, active) VALUES ('${randomUUID()}', '${m401.merchantId}', 'http://127.0.0.1:4001/receive', 'stub-401', 'm-ci-force-401', TRUE)`
    );
    const p401 = await createPayment(m401.apiKey, 1_000);
    const row401 = await waitForOutboxRow(
      p401,
      (r) => r.status === "DEAD_LETTER",
      "DEAD_LETTER on 401"
    );
    assert.equal(row401.retryCount, 1, `expected retry_count=1 on 401 got ${row401.retryCount}`);
    assert.equal(row401.lastError, "http_401", `expected last_error=http_401 got ${row401.lastError}`);
    console.log("PASS: outbox 401 -> DEAD_LETTER immediately (retry_count=1)");

    const m503 = await createMerchant(`HM 503 ${randomUUID()}`);
    psqlQuery(
      `INSERT INTO webhook_endpoints (id, merchant_id, url, hookmend_source_id, hookmend_slug, active) VALUES ('${randomUUID()}', '${m503.merchantId}', 'http://127.0.0.1:4001/receive', 'stub-503', 'm-ci-force-503', TRUE)`
    );
    const p503 = await createPayment(m503.apiKey, 1_000);
    const row503 = await waitForOutboxRow(
      p503,
      (r) => r.status === "PUBLISHED",
      "PUBLISHED after 503 retries"
    );
    assert.ok(row503.retryCount >= 2, `expected retry_count>=2 after 503 retries got ${row503.retryCount}`);
    assert.ok(proxy.getCounts().force503Count >= 3, "expected at least 3 calls to 503 stub");
    console.log(`PASS: outbox 503 retried (${row503.retryCount} retries) then PUBLISHED`);
  } finally {
    await proxy.close();
  }
}

main().catch((err) => {
  console.error("HOOKMEND_E2E_FAILED:", err?.message ?? err);
  process.exit(1);
});
