import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHmac, randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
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
const LEDGER_URL = `http://127.0.0.1:${env.LEDGER_PORT || 8081}`;
const ADMIN_TOKEN = env.PAYMENTS_ADMIN_TOKEN;
const LEDGER_JWT_SECRET = env.JWT_SECRET;
const LEDGER_JWT_ISSUER = env.LEDGERGUARD_SECURITY_JWT_ISSUER || "ledgerguard";
const DB_USER = env.PAYMENTS_DB_USER;
const DB_NAME = env.PAYMENTS_DB;

function mintLedgerJwt(sub, roles) {
  const b64 = (obj) => Buffer.from(JSON.stringify(obj)).toString("base64url");
  const now = Math.floor(Date.now() / 1000);
  const header = b64({ alg: "HS256", typ: "JWT" });
  const payload = b64({ sub, roles, iss: LEDGER_JWT_ISSUER, iat: now, exp: now + 60 });
  const sig = createHmac("sha256", LEDGER_JWT_SECRET).update(`${header}.${payload}`).digest("base64url");
  return `${header}.${payload}.${sig}`;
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
  return { status: res.status, json };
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

async function findLedgerAccountByCode(code) {
  const token = mintLedgerJwt("rayspay-payments", ["OPS_MAKER"]);
  for (let page = 0; page < 20; page++) {
    const { status, json } = await httpJson(`${LEDGER_URL}/api/v1/accounts?page=${page}&size=100`, {
      headers: { Authorization: `Bearer ${token}` }
    });
    assert.equal(status, 200, `GET /api/v1/accounts failed with ${status}`);
    for (const acct of json.content || []) {
      if (acct.code === code) return acct;
    }
    if (json.last) return null;
  }
  return null;
}

async function createMerchant() {
  const { status, json } = await httpJson(`${PAYMENTS_URL}/internal/merchants`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Admin-Token": ADMIN_TOKEN
    },
    body: JSON.stringify({ name: `E2E Merchant ${randomUUID()}` })
  });
  assert.equal(status, 201, `bootstrap merchant expected 201 got ${status}`);
  return { merchantId: json.merchantId, apiKey: json.apiKey };
}

async function createPayment(apiKey, amountPaise) {
  const { status, json } = await httpJson(`${PAYMENTS_URL}/v1/payments`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${apiKey}`,
      "Idempotency-Key": `e2e-create-${randomUUID()}`
    },
    body: JSON.stringify({ amountPaise, currency: "INR" })
  });
  assert.equal(status, 201, `create payment expected 201 got ${status}`);
  return json.id;
}

async function confirmPayment(apiKey, paymentId, testScenario) {
  const { status, json } = await httpJson(`${PAYMENTS_URL}/v1/payments/${paymentId}/confirm`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${apiKey}`,
      "Idempotency-Key": `e2e-confirm-${randomUUID()}`
    },
    body: JSON.stringify({ testScenario })
  });
  assert.equal(status, 202, `confirm (${testScenario}) expected 202 got ${status}`);
  assert.equal(json.status, "created");
}

async function waitForStatus(apiKey, paymentId, expectedStatus, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  let lastStatus = "unknown";
  while (Date.now() < deadline) {
    const { status, json } = await httpJson(`${PAYMENTS_URL}/v1/payments/${paymentId}`, {
      headers: { Authorization: `Bearer ${apiKey}` }
    });
    assert.equal(status, 200);
    lastStatus = json.status;
    if (lastStatus === expectedStatus) return json;
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error(`Payment ${paymentId} stayed in '${lastStatus}', expected '${expectedStatus}'`);
}

function readRandomPicksInSimulator(seed, ids) {
  const script = `
    import { pickRandomScenario } from './src/scenarios.js';
    const weights = { success: 85, insufficient_funds: 8, bank_timeout: 4, duplicate_callback: 3 };
    const ids = ${JSON.stringify(ids)};
    console.log(JSON.stringify(ids.map(id => pickRandomScenario(${JSON.stringify(seed)}, id, weights))));
  `;
  const out = execFileSync(
    "docker",
    [
      "compose",
      "--env-file",
      ".env",
      "-f",
      "infra/docker-compose.yml",
      "exec",
      "-T",
      "simulator",
      "node",
      "--input-type=module",
      "-e",
      script
    ],
    { encoding: "utf8" }
  ).trim();
  return JSON.parse(out);
}

async function main() {
  const { merchantId, apiKey } = await createMerchant();
  console.log(`PASS: created merchant ${merchantId}`);

  // 1. success -> confirm -> signed callback -> authorized -> capture -> check 3 balances -> refund -> check 0/0/0
  const clearingBefore = (await findLedgerAccountByCode("RAYSPAY-CLEARING")).balancePaise;
  const feesBefore = (await findLedgerAccountByCode("RAYSPAY-FEES")).balancePaise;

  const pSuccess = await createPayment(apiKey, 10_000);
  await confirmPayment(apiKey, pSuccess, "success");
  await waitForStatus(apiKey, pSuccess, "authorized");

  const capRes = await httpJson(`${PAYMENTS_URL}/v1/payments/${pSuccess}/capture`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiKey}`,
      "Idempotency-Key": `e2e-cap-${randomUUID()}`
    }
  });
  assert.equal(capRes.status, 200, `capture expected 200 got ${capRes.status}`);
  assert.equal(capRes.json.feePaise, 200);
  assert.equal(capRes.json.netPaise, 9_800);

  const clearingAfterCap = (await findLedgerAccountByCode("RAYSPAY-CLEARING")).balancePaise;
  const feesAfterCap = (await findLedgerAccountByCode("RAYSPAY-FEES")).balancePaise;
  const merchantAcctAfterCap = await findLedgerAccountByCode(`RAYSPAY-MERCHANT-${merchantId}`);
  assert.equal(clearingAfterCap - clearingBefore, 10_000);
  assert.equal(merchantAcctAfterCap.balancePaise, 9_800);
  assert.equal(feesAfterCap - feesBefore, 200);

  const refRes = await httpJson(`${PAYMENTS_URL}/v1/payments/${pSuccess}/refunds`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiKey}`,
      "Idempotency-Key": `e2e-ref-${randomUUID()}`
    }
  });
  assert.equal(refRes.status, 201, `refund expected 201 got ${refRes.status}`);

  const clearingAfterRef = (await findLedgerAccountByCode("RAYSPAY-CLEARING")).balancePaise;
  const feesAfterRef = (await findLedgerAccountByCode("RAYSPAY-FEES")).balancePaise;
  const merchantAcctAfterRef = await findLedgerAccountByCode(`RAYSPAY-MERCHANT-${merchantId}`);
  assert.equal(clearingAfterRef, clearingBefore);
  assert.equal(merchantAcctAfterRef.balancePaise, 0);
  assert.equal(feesAfterRef, feesBefore);
  console.log("PASS: success -> authorized -> capture -> balances -> refund -> zero");

  // Confirm outbox holds events as PENDING without Hookmend
  const pendingOutboxCount = Number(
    psqlQuery(`SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = '${pSuccess}' AND status = 'PENDING'`)
  );
  assert.equal(pendingOutboxCount, 4, `expected 4 PENDING outbox events without Hookmend, got ${pendingOutboxCount}`);
  console.log("PASS: outbox holds 4 lifecycle events as PENDING without Hookmend");

  // 2. insufficient_funds -> failed
  const pIns = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pIns, "insufficient_funds");
  await waitForStatus(apiKey, pIns, "failed");
  console.log("PASS: insufficient_funds -> failed");

  // 3. bank_timeout -> failed
  const pTimeout = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pTimeout, "bank_timeout");
  await waitForStatus(apiKey, pTimeout, "failed", 15_000);
  console.log("PASS: bank_timeout -> failed");

  // 4. late_callback -> authorized
  const pLate = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pLate, "late_callback");
  await waitForStatus(apiKey, pLate, "authorized", 15_000);
  console.log("PASS: late_callback -> authorized");

  // 5. duplicate_callback -> exactly one state change and one audit row to authorized
  const pDup = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pDup, "duplicate_callback");
  await waitForStatus(apiKey, pDup, "authorized");
  await new Promise((r) => setTimeout(r, 1_000));
  const dupTransitions = Number(
    psqlQuery(`SELECT COUNT(*) FROM payment_events WHERE payment_id = '${pDup}' AND to_status = 'authorized'`)
  );
  assert.equal(dupTransitions, 1, `duplicate_callback expected 1 authorized audit row, got ${dupTransitions}`);
  console.log("PASS: duplicate_callback -> 1 state change & 1 audit row");

  // 6. out_of_order -> ends authorized and later failed event is recorded as ignored
  const pOoo = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pOoo, "out_of_order");
  await waitForStatus(apiKey, pOoo, "authorized");
  await new Promise((r) => setTimeout(r, 1_000));
  const oooFinal = await httpJson(`${PAYMENTS_URL}/v1/payments/${pOoo}`, {
    headers: { Authorization: `Bearer ${apiKey}` }
  });
  assert.equal(oooFinal.json.status, "authorized");
  const ignoredCount = Number(
    psqlQuery(`SELECT COUNT(*) FROM processor_events WHERE payment_id = '${pOoo}' AND result = 'ignored'`)
  );
  assert.equal(ignoredCount, 1, `out_of_order expected 1 ignored processor event, got ${ignoredCount}`);
  console.log("PASS: out_of_order -> authorized, later failed event ignored");

  // 7. random scenario: fixed seed gives identical picks across simulator restarts + live flow works
  const seed = env.SIMULATOR_SEED || "rayspay-default-seed";
  const fixedIds = Array.from({ length: 20 }, (_, i) => `00000000-0000-4000-8000-${String(i).padStart(12, "0")}`);
  const run1 = readRandomPicksInSimulator(seed, fixedIds);
  execFileSync("docker", ["compose", "--env-file", ".env", "-f", "infra/docker-compose.yml", "restart", "simulator"], {
    stdio: "inherit"
  });
  await new Promise((r) => setTimeout(r, 2_000));
  const run2 = readRandomPicksInSimulator(seed, fixedIds);
  assert.deepEqual(run1, run2, "seeded random outcomes must match across restarts");

  const pRnd = await createPayment(apiKey, 5_000);
  await confirmPayment(apiKey, pRnd, "random");
  const deadline = Date.now() + 15_000;
  let rndStatus = "created";
  while (Date.now() < deadline && rndStatus === "created") {
    const res = await httpJson(`${PAYMENTS_URL}/v1/payments/${pRnd}`, {
      headers: { Authorization: `Bearer ${apiKey}` }
    });
    rndStatus = res.json.status;
    if (rndStatus === "created") await new Promise((r) => setTimeout(r, 150));
  }
  assert.ok(rndStatus === "authorized" || rndStatus === "failed", `unexpected random status: ${rndStatus}`);
  console.log(`PASS: random scenario deterministic across restarts; live payment -> ${rndStatus}`);

  // 8. Hosted checkout e2e flow (invalid token 404, merchant-paid 100/98/2, customer-paid 102/100/2, decline, expired)
  // Create a dedicated merchant via /v1/admin/merchants so checkout requests do not share the first merchant's 60/min key bucket.
  const coMerchantRes = await httpJson(`${PAYMENTS_URL}/v1/admin/merchants`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Admin-Token": ADMIN_TOKEN
    },
    body: JSON.stringify({ name: `e2e-checkout-${randomUUID()}`, displayName: "E2E Checkout Merchant" })
  });
  assert.equal(coMerchantRes.status, 201, `create checkout merchant expected 201 got ${coMerchantRes.status}`);
  const coMerchantId = coMerchantRes.json.merchantId;
  const coApiKey = coMerchantRes.json.apiKey;

  async function ledgerBalanceOrZero(code) {
    const found = await findLedgerAccountByCode(code);
    return found ? Number(found.balancePaise) : 0;
  }

  const CHECKOUT_URL = `http://127.0.0.1:${env.CHECKOUT_PORT || 3002}`;
  const badPage = await fetch(`${CHECKOUT_URL}/c/not-a-valid-token`);
  assert.equal(badPage.status, 404, `invalid checkout page token expected 404 got ${badPage.status}`);
  const badApi = await httpJson(`${CHECKOUT_URL}/api/session?token=not-a-valid-token`);
  assert.equal(badApi.status, 404, `invalid checkout api token expected 404 got ${badApi.status}`);
  console.log("PASS: checkout invalid token returns 404");

  async function pollCheckoutStatus(token, expectedStatus, timeoutMs = 15_000) {
    const end = Date.now() + timeoutMs;
    let last = "unknown";
    while (Date.now() < end) {
      const res = await httpJson(`${CHECKOUT_URL}/api/status?token=${encodeURIComponent(token)}`);
      assert.equal(res.status, 200);
      last = res.json.status;
      if (last === expectedStatus) return res.json;
      await new Promise((r) => setTimeout(r, 200));
    }
    throw new Error(`Checkout session stayed in '${last}', expected '${expectedStatus}'`);
  }

  async function createCheckoutSession(amount, feePayer) {
    const res = await httpJson(`${PAYMENTS_URL}/v1/checkout/sessions`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${coApiKey}`,
        "Idempotency-Key": `e2e-co-${randomUUID()}`
      },
      body: JSON.stringify({ amount, currency: "INR", fee_payer: feePayer })
    });
    assert.equal(res.status, 201, `create checkout session expected 201 got ${res.status}`);
    const token = res.json.url.slice(res.json.url.lastIndexOf("/") + 1);
    return { id: res.json.id, token };
  }

  // 8a. Merchant-paid checkout (10000 -> clearing +10000, merchant +9800, fees +200)
  const clrM0 = await ledgerBalanceOrZero("RAYSPAY-CLEARING");
  const feesM0 = await ledgerBalanceOrZero("RAYSPAY-FEES");
  const merchM0 = await ledgerBalanceOrZero(`RAYSPAY-MERCHANT-${coMerchantId}`);

  const coMerch = await createCheckoutSession(10_000, "merchant");
  const coMerchLook = await httpJson(`${CHECKOUT_URL}/api/session?token=${encodeURIComponent(coMerch.token)}`);
  assert.equal(coMerchLook.status, 200);
  assert.equal(coMerchLook.json.total, 10_000);
  assert.equal(coMerchLook.json.fee, 0);
  const coMerchPay = await httpJson(`${CHECKOUT_URL}/api/pay`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: coMerch.token, method: "card", outcome: "approve" })
  });
  assert.equal(coMerchPay.status, 202);
  const coMerchDone = await pollCheckoutStatus(coMerch.token, "completed");
  assert.equal(coMerchDone.paymentStatus, "captured");
  assert.equal((await ledgerBalanceOrZero("RAYSPAY-CLEARING")) - clrM0, 10_000);
  assert.equal((await ledgerBalanceOrZero(`RAYSPAY-MERCHANT-${coMerchantId}`)) - merchM0, 9_800);
  assert.equal((await ledgerBalanceOrZero("RAYSPAY-FEES")) - feesM0, 200);
  console.log("PASS: checkout merchant-paid approve -> captured, ledger +100/+98/+2");

  // 8b. Customer-paid checkout (10000 + 200 -> clearing +10200, merchant +10000, fees +200)
  const clrC0 = await ledgerBalanceOrZero("RAYSPAY-CLEARING");
  const feesC0 = await ledgerBalanceOrZero("RAYSPAY-FEES");
  const merchC0 = await ledgerBalanceOrZero(`RAYSPAY-MERCHANT-${coMerchantId}`);

  const coCust = await createCheckoutSession(10_000, "customer");
  const coCustLook = await httpJson(`${CHECKOUT_URL}/api/session?token=${encodeURIComponent(coCust.token)}`);
  assert.equal(coCustLook.status, 200);
  assert.equal(coCustLook.json.total, 10_200);
  assert.equal(coCustLook.json.fee, 200);
  const coCustPay = await httpJson(`${CHECKOUT_URL}/api/pay`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: coCust.token, method: "upi", outcome: "approve" })
  });
  assert.equal(coCustPay.status, 202);
  const coCustDone = await pollCheckoutStatus(coCust.token, "completed");
  assert.equal(coCustDone.paymentStatus, "captured");
  assert.equal((await ledgerBalanceOrZero("RAYSPAY-CLEARING")) - clrC0, 10_200);
  assert.equal((await ledgerBalanceOrZero(`RAYSPAY-MERCHANT-${coMerchantId}`)) - merchC0, 10_000);
  assert.equal((await ledgerBalanceOrZero("RAYSPAY-FEES")) - feesC0, 200);
  console.log("PASS: checkout customer-paid approve -> captured, ledger +102/+100/+2");

  // 8c. Checkout decline -> failed
  const coDec = await createCheckoutSession(5_000, "merchant");
  const coDecPay = await httpJson(`${CHECKOUT_URL}/api/pay`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: coDec.token, method: "netbanking", outcome: "decline" })
  });
  assert.equal(coDecPay.status, 202);
  const coDecDone = await pollCheckoutStatus(coDec.token, "failed");
  assert.equal(coDecDone.paymentStatus, "failed");
  console.log("PASS: checkout decline -> failed");

  // 8d. Expired checkout session rejected with 409
  const coExp = await createCheckoutSession(5_000, "merchant");
  psqlQuery(`UPDATE checkout_sessions SET expires_at = NOW() - INTERVAL '5 minutes' WHERE id = '${coExp.id}'`);
  const coExpPay = await httpJson(`${CHECKOUT_URL}/api/pay`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: coExp.token, method: "card", outcome: "approve" })
  });
  assert.equal(coExpPay.status, 409, `expired checkout pay expected 409 got ${coExpPay.status}`);
  console.log("PASS: expired checkout session rejected with 409");
}

main().catch((err) => {
  console.error("E2E_FAILED:", err?.message ?? err);
  process.exit(1);
});
