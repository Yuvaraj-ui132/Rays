import { createHmac, randomUUID } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');

function loadDotEnvIfNeeded() {
  const envPath = path.join(rootDir, '.env');
  if (!fs.existsSync(envPath)) {
    return;
  }
  const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
  for (const rawLine of lines) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) {
      continue;
    }
    const eqIdx = line.indexOf('=');
    if (eqIdx <= 0) {
      continue;
    }
    const key = line.slice(0, eqIdx).trim();
    let val = line.slice(eqIdx + 1).trim();
    if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
      val = val.slice(1, -1);
    }
    if (!(key in process.env)) {
      process.env[key] = val;
    }
  }
}

loadDotEnvIfNeeded();

const BASE_URL = (process.env.LEDGER_BASE_URL || `http://127.0.0.1:${process.env.LEDGER_PORT || '8081'}`).replace(/\/+$/, '');
const JWT_SECRET = process.env.JWT_SECRET || '';
const JWT_ISSUER = process.env.LEDGERGUARD_SECURITY_JWT_ISSUER || 'ledgerguard';

if (Buffer.byteLength(JWT_SECRET, 'utf8') < 32) {
  console.error('FAIL: JWT_SECRET must be set (>= 32 bytes) in environment or .env');
  process.exit(1);
}

function signHs256Jwt(sub, roles, ttlSeconds = 300) {
  const now = Math.floor(Date.now() / 1000);
  const header = Buffer.from(JSON.stringify({ alg: 'HS256', typ: 'JWT' })).toString('base64url');
  const payload = Buffer.from(
    JSON.stringify({
      sub,
      roles,
      iss: JWT_ISSUER,
      iat: now,
      exp: now + ttlSeconds,
    })
  ).toString('base64url');
  const signingInput = `${header}.${payload}`;
  const signature = createHmac('sha256', JWT_SECRET).update(signingInput).digest('base64url');
  return `${signingInput}.${signature}`;
}

async function request(method, reqPath, { token, headers = {}, body } = {}) {
  const reqHeaders = { ...headers };
  if (token) {
    reqHeaders.Authorization = `Bearer ${token}`;
  }
  let payload;
  if (body !== undefined) {
    reqHeaders['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  const res = await fetch(`${BASE_URL}${reqPath}`, {
    method,
    headers: reqHeaders,
    body: payload,
  });
  const text = await res.text();
  let json = null;
  if (text) {
    try {
      json = JSON.parse(text);
    } catch {
      json = null;
    }
  }
  return { status: res.status, json, text };
}

function assert(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

function hasAllKeys(obj, keys) {
  return obj && typeof obj === 'object' && keys.every((k) => Object.prototype.hasOwnProperty.call(obj, k));
}

async function waitForHealth(timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await request('GET', '/actuator/health');
      if (res.status === 200 && res.json?.status === 'UP') {
        return;
      }
    } catch {
      // retry until deadline
    }
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(`Ledger did not become healthy at ${BASE_URL}/actuator/health within ${timeoutMs}ms`);
}

async function main() {
  const runId = randomUUID().slice(0, 8);
  const contractDiffs = [];

  await waitForHealth(30000);
  console.log(`[health] Ledger is UP at ${BASE_URL}`);

  // Confirm dev token endpoint is disabled
  const devRes = await request('POST', '/api/v1/dev/token', {
    body: { username: 'smoke', roles: ['ADMIN'] },
  });
  assert(devRes.status !== 200, `Expected /api/v1/dev/token to be disabled, got HTTP ${devRes.status}`);
  console.log(`[auth] dev token endpoint disabled check: PASS (HTTP ${devRes.status})`);

  // Auth checks: 401 without valid token, 403 on missing role
  const unauthRes = await request('GET', '/api/v1/accounts');
  assert(unauthRes.status === 401, `Expected 401 without token, got HTTP ${unauthRes.status}`);

  const badJwtRes = await request('GET', '/api/v1/accounts', {
    token: 'invalid.jwt.token',
  });
  assert(badJwtRes.status === 401, `Expected 401 with invalid token, got HTTP ${badJwtRes.status}`);

  const ingestionToken = signHs256Jwt('rayspay-payments', ['INGESTION']);
  const missingRoleRes = await request('POST', '/api/v1/accounts', {
    token: ingestionToken,
    body: {
      code: `FORBIDDEN_${runId}`,
      name: 'Forbidden Account',
      accountType: 'LIABILITY',
      currency: 'INR',
    },
  });
  assert(missingRoleRes.status === 403, `Expected 403 for INGESTION on POST /api/v1/accounts, got HTTP ${missingRoleRes.status}`);
  console.log('[f-auth] 401 unauthenticated/invalid token & 403 missing role: PASS');

  // a) Create 3 accounts: customer clearing (ASSET), merchant payable (LIABILITY), platform fees (REVENUE)
  const setupToken = signHs256Jwt('rayspay-setup', ['OPS_MAKER']);
  const accountSpecs = [
    { key: 'clearing', code: `CUST_CLR_${runId}`, name: 'Customer Clearing', accountType: 'ASSET' },
    { key: 'merchant', code: `MERCH_PAY_${runId}`, name: 'Merchant Payable', accountType: 'LIABILITY' },
    { key: 'fees', code: `PLAT_FEE_${runId}`, name: 'Platform Fees', accountType: 'REVENUE' },
  ];
  const accounts = {};
  const expectedAccountFields = ['id', 'code', 'name', 'accountType', 'currency', 'balancePaise', 'allowOverdraft', 'createdAt'];

  for (const spec of accountSpecs) {
    const res = await request('POST', '/api/v1/accounts', {
      token: setupToken,
      body: {
        code: spec.code,
        name: spec.name,
        accountType: spec.accountType,
        currency: 'INR',
      },
    });
    assert(res.status === 201, `Create ${spec.key} failed: HTTP ${res.status} ${res.text}`);
    if (!hasAllKeys(res.json, expectedAccountFields)) {
      contractDiffs.push(`POST /api/v1/accounts response keys (${Object.keys(res.json || {}).join(', ')}) differ from expected (${expectedAccountFields.join(', ')})`);
    }
    assert(res.json.currency === 'INR', `Expected currency INR, got ${res.json.currency}`);
    assert(res.json.balancePaise === 0, `Expected initial balance 0, got ${res.json.balancePaise}`);
    accounts[spec.key] = res.json;
  }
  console.log(`[a] Created 3 INR accounts (ASSET, LIABILITY, REVENUE): PASS`);

  // b) Capture: ONE 3-leg PAYMENT journal (debit clearing 10000, credit merchant 9800, credit fees 200)
  const captureIdemKey = `cap-${runId}`;
  const capturePayload = {
    referenceId: `PAY-${runId}`,
    description: `Rayspay 3-leg capture smoke test ${runId}`,
    entryType: 'PAYMENT',
    currency: 'INR',
    postings: [
      { accountId: accounts.clearing.id, direction: 'DEBIT', amountPaise: 10000 },
      { accountId: accounts.merchant.id, direction: 'CREDIT', amountPaise: 9800 },
      { accountId: accounts.fees.id, direction: 'CREDIT', amountPaise: 200 },
    ],
  };

  const captureRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': captureIdemKey },
    body: capturePayload,
  });
  assert(captureRes.status === 201, `Capture failed: HTTP ${captureRes.status} ${captureRes.text}`);
  const expectedCaptureFields = ['journalEntryId', 'referenceId', 'entryType', 'createdAt', 'postings'];
  if (!hasAllKeys(captureRes.json, expectedCaptureFields)) {
    contractDiffs.push(`POST /api/v1/journals response keys (${Object.keys(captureRes.json || {}).join(', ')}) differ from expected (${expectedCaptureFields.join(', ')})`);
  }
  assert(captureRes.json.entryType === 'PAYMENT', `Expected entryType PAYMENT, got ${captureRes.json.entryType}`);
  assert(Array.isArray(captureRes.json.postings) && captureRes.json.postings.length === 3, 'Expected 3 postings in capture response');
  const journalEntryId = captureRes.json.journalEntryId;
  console.log(`[b] 3-leg PAYMENT capture posted (${journalEntryId}): PASS`);

  // c) Read the three balances and check they match
  async function readBalance(accountId) {
    const res = await request('GET', `/api/v1/accounts/${accountId}`, { token: ingestionToken });
    assert(res.status === 200, `GET /api/v1/accounts/${accountId} failed: HTTP ${res.status} ${res.text}`);
    if (!hasAllKeys(res.json, expectedAccountFields)) {
      contractDiffs.push(`GET /api/v1/accounts/{id} response keys (${Object.keys(res.json || {}).join(', ')}) differ from expected`);
    }
    return res.json.balancePaise;
  }

  const clearingBal1 = await readBalance(accounts.clearing.id);
  const merchantBal1 = await readBalance(accounts.merchant.id);
  const feesBal1 = await readBalance(accounts.fees.id);
  assert(clearingBal1 === 10000, `Expected clearing balance 10000, got ${clearingBal1}`);
  assert(merchantBal1 === 9800, `Expected merchant balance 9800, got ${merchantBal1}`);
  assert(feesBal1 === 200, `Expected fees balance 200, got ${feesBal1}`);
  console.log(`[c] Account balances match (clearing=${clearingBal1}, merchant=${merchantBal1}, fees=${feesBal1}): PASS`);

  // d) Replay same request and key: same journalEntryId, no second posting
  const replayRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': captureIdemKey },
    body: capturePayload,
  });
  assert(replayRes.status === 201, `Idempotency replay failed: HTTP ${replayRes.status} ${replayRes.text}`);
  assert(
    replayRes.json.journalEntryId === journalEntryId,
    `Idempotency replay returned different journalEntryId: ${replayRes.json.journalEntryId} vs ${journalEntryId}`
  );
  const clearingBal2 = await readBalance(accounts.clearing.id);
  const merchantBal2 = await readBalance(accounts.merchant.id);
  const feesBal2 = await readBalance(accounts.fees.id);
  assert(clearingBal2 === 10000 && merchantBal2 === 9800 && feesBal2 === 200, 'Balances changed after idempotent replay');
  console.log('[d] Idempotency replay returned same journalEntryId with no second posting: PASS');

  // e) Reject unbalanced journal, zero/negative amount, and DEBIT on LIABILITY
  const unbalancedRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': `unbal-${runId}` },
    body: {
      referenceId: `UNBAL-${runId}`,
      description: 'Unbalanced journal check',
      entryType: 'PAYMENT',
      currency: 'INR',
      postings: [
        { accountId: accounts.clearing.id, direction: 'DEBIT', amountPaise: 5000 },
        { accountId: accounts.merchant.id, direction: 'CREDIT', amountPaise: 4900 },
      ],
    },
  });
  assert(unbalancedRes.status >= 400 && unbalancedRes.status < 500, `Expected 4xx for unbalanced journal, got HTTP ${unbalancedRes.status}`);

  const zeroAmtRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': `zero-${runId}` },
    body: {
      referenceId: `ZERO-${runId}`,
      description: 'Zero amount check',
      entryType: 'PAYMENT',
      currency: 'INR',
      postings: [
        { accountId: accounts.clearing.id, direction: 'DEBIT', amountPaise: 0 },
        { accountId: accounts.merchant.id, direction: 'CREDIT', amountPaise: 0 },
      ],
    },
  });
  assert(zeroAmtRes.status >= 400 && zeroAmtRes.status < 500, `Expected 4xx for zero amount, got HTTP ${zeroAmtRes.status}`);

  const negAmtRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': `neg-${runId}` },
    body: {
      referenceId: `NEG-${runId}`,
      description: 'Negative amount check',
      entryType: 'PAYMENT',
      currency: 'INR',
      postings: [
        { accountId: accounts.clearing.id, direction: 'DEBIT', amountPaise: -100 },
        { accountId: accounts.merchant.id, direction: 'CREDIT', amountPaise: -100 },
      ],
    },
  });
  assert(negAmtRes.status >= 400 && negAmtRes.status < 500, `Expected 4xx for negative amount, got HTTP ${negAmtRes.status}`);

  const debitLiabilityRes = await request('POST', '/api/v1/journals', {
    token: ingestionToken,
    headers: { 'Idempotency-Key': `debliab-${runId}` },
    body: {
      referenceId: `DEBLIAB-${runId}`,
      description: 'Debit liability check',
      entryType: 'PAYMENT',
      currency: 'INR',
      postings: [
        { accountId: accounts.merchant.id, direction: 'DEBIT', amountPaise: 500 },
        { accountId: accounts.fees.id, direction: 'CREDIT', amountPaise: 500 },
      ],
    },
  });
  assert(
    debitLiabilityRes.status >= 400 && debitLiabilityRes.status < 500,
    `Expected 4xx for DEBIT on LIABILITY, got HTTP ${debitLiabilityRes.status}`
  );
  console.log(
    `[e] Invalid journal rejections: PASS (unbalanced=${unbalancedRes.status}, zero=${zeroAmtRes.status}, negative=${negAmtRes.status}, debit-liability=${debitLiabilityRes.status})`
  );

  // f) Refund: reversal request by identity A ("rayspay-payments"), reject approval by identity A, approve by identity B ("rayspay-sandbox-approver")
  const identityAMakerToken = signHs256Jwt('rayspay-payments', ['OPS_MAKER']);
  const revReqRes = await request('POST', `/api/v1/journals/${journalEntryId}/reversal-requests`, {
    token: identityAMakerToken,
    body: { reason: `Smoke test refund ${runId}` },
  });
  assert(revReqRes.status === 201, `Reversal request failed: HTTP ${revReqRes.status} ${revReqRes.text}`);
  const expectedRevReqFields = [
    'id',
    'journalEntryId',
    'journalReferenceId',
    'journalEntryType',
    'currency',
    'reason',
    'status',
    'requestedBy',
    'requestedAt',
    'approvedBy',
    'approvedAt',
    'reversalJournalId',
  ];
  if (!hasAllKeys(revReqRes.json, expectedRevReqFields)) {
    contractDiffs.push(`Reversal request response keys (${Object.keys(revReqRes.json || {}).join(', ')}) differ from expected`);
  }
  assert(revReqRes.json.status === 'PENDING', `Expected PENDING status, got ${revReqRes.json.status}`);
  const requestId = revReqRes.json.id;

  const identityACheckerToken = signHs256Jwt('rayspay-payments', ['OPS_CHECKER']);
  const sameIdApproveRes = await request('POST', `/api/v1/reversal-requests/${requestId}/approve`, {
    token: identityACheckerToken,
    headers: { 'Idempotency-Key': `same-id-${runId}` },
  });
  assert(
    sameIdApproveRes.status >= 400 && sameIdApproveRes.status < 500,
    `Expected same-identity approval to be rejected (4xx), got HTTP ${sameIdApproveRes.status}`
  );

  const identityBCheckerToken = signHs256Jwt('rayspay-sandbox-approver', ['OPS_CHECKER']);
  const approveRes = await request('POST', `/api/v1/reversal-requests/${requestId}/approve`, {
    token: identityBCheckerToken,
    headers: { 'Idempotency-Key': `rev-${runId}` },
  });
  assert(approveRes.status === 201, `Reversal approval failed: HTTP ${approveRes.status} ${approveRes.text}`);
  const expectedApproveFields = [
    'journalEntryId',
    'referenceId',
    'description',
    'entryType',
    'reversedJournalId',
    'reversalReason',
    'createdAt',
    'postings',
  ];
  if (!hasAllKeys(approveRes.json, expectedApproveFields)) {
    contractDiffs.push(`Reversal approval response keys (${Object.keys(approveRes.json || {}).join(', ')}) differ from expected`);
  }
  assert(approveRes.json.entryType === 'REVERSAL', `Expected REVERSAL entryType, got ${approveRes.json.entryType}`);
  assert(approveRes.json.reversedJournalId === journalEntryId, 'reversedJournalId mismatch');

  const clearingBal3 = await readBalance(accounts.clearing.id);
  const merchantBal3 = await readBalance(accounts.merchant.id);
  const feesBal3 = await readBalance(accounts.fees.id);
  assert(
    clearingBal3 === 0 && merchantBal3 === 0 && feesBal3 === 0,
    `Expected all balances to return to 0 after refund, got clearing=${clearingBal3}, merchant=${merchantBal3}, fees=${feesBal3}`
  );
  console.log(
    `[f] Refund & same-identity check: PASS (same-identity=${sameIdApproveRes.status}, reversal=${approveRes.json.journalEntryId}, balances=0/0/0)`
  );

  // g) Report any contract differences observed
  if (contractDiffs.length === 0) {
    console.log('[g] Contract check: 0 differences between observed LedgerGuard v1.0.1 behaviour and docs/LEDGER-CONTRACT.md');
  } else {
    console.log(`[g] Contract differences observed (${contractDiffs.length}):`);
    for (const diff of contractDiffs) {
      console.log(`  - ${diff}`);
    }
  }
}

main().catch((err) => {
  console.error(`FAIL: ${err.message}`);
  process.exit(1);
});
