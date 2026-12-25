import { afterEach, describe, expect, it, vi } from "vitest";
import { createApp } from "../src/app.js";
import { BoundedPaymentSet } from "../src/bounded-set.js";
import { loadConfig } from "../src/config.js";
import { computeBackoffMs, deliverProcessorEvent, isRetryableStatus } from "../src/delivery.js";
import { buildScenarioPlan, deriveEventId, pickRandomScenario } from "../src/scenarios.js";
import { computeHmacHex, containsCardData } from "../src/security.js";

const SIM_SECRET = "sim-unit-test-shared-secret-at-least-32-bytes!";
const PROC_SECRET = "sim-unit-test-processor-secret-at-least-32-b!";

function makeConfig(overrides = {}) {
  return {
    port: 0,
    simulatorSharedSecret: SIM_SECRET,
    paymentsProcessorSecret: PROC_SECRET,
    paymentsBaseUrl: "http://127.0.0.1:9999",
    seed: "seed-fixed-42",
    delays: {
      successMs: 300,
      insufficientFundsMs: 300,
      bankTimeoutMs: 30_000,
      lateCallbackMs: 8_000,
      duplicateGapMs: 200,
      outOfOrderGapMs: 250
    },
    weights: {
      success: 85,
      insufficient_funds: 8,
      bank_timeout: 4,
      duplicate_callback: 3
    },
    maxBodyBytes: 16 * 1024,
    maxClockSkewSeconds: 300,
    maxDeliveryAttempts: 6,
    baseBackoffMs: 200,
    deliveryTimeoutMs: 5_000,
    ...overrides
  };
}

function makeLuhnValid(prefixDigits) {
  for (let check = 0; check <= 9; check++) {
    const candidate = prefixDigits + check;
    let sum = 0;
    let dbl = false;
    for (let i = candidate.length - 1; i >= 0; i--) {
      let d = candidate.charCodeAt(i) - 48;
      if (dbl) {
        d *= 2;
        if (d > 9) d -= 9;
      }
      sum += d;
      dbl = !dbl;
    }
    if (sum % 10 === 0) return candidate;
  }
  throw new Error("no check digit");
}

async function startServer(config, deps = {}) {
  const ctx = createApp(config, deps);
  const server = await new Promise((resolve) => {
    const s = ctx.app.listen(0, "127.0.0.1", () => resolve(s));
  });
  const addr = server.address();
  return {
    url: `http://127.0.0.1:${addr.port}`,
    ...ctx,
    stop: async () => {
      ctx.close();
      await new Promise((resolve) => server.close(resolve));
    }
  };
}

function signedHeaders(rawBody, { secret = SIM_SECRET, timestamp = String(Math.floor(Date.now() / 1000)), requestId = "req-1", sigOverride } = {}) {
  const sig = sigOverride ?? computeHmacHex(secret, timestamp, requestId, Buffer.from(rawBody, "utf8"));
  return {
    "Content-Type": "application/json",
    "X-Rayspay-Timestamp": timestamp,
    "X-Rayspay-Request-Id": requestId,
    "X-Rayspay-Signature": sig
  };
}

describe("config fail-closed rules", () => {
  it("fails when secrets are missing, short, or change-me", () => {
    expect(() => loadConfig({})).toThrow(/SIMULATOR_SHARED_SECRET/);
    expect(() =>
      loadConfig({ SIMULATOR_SHARED_SECRET: "change-me", PAYMENTS_PROCESSOR_SECRET: PROC_SECRET })
    ).toThrow(/change-me/);
    expect(() =>
      loadConfig({ SIMULATOR_SHARED_SECRET: "short", PAYMENTS_PROCESSOR_SECRET: PROC_SECRET })
    ).toThrow(/32 bytes/);
    expect(() =>
      loadConfig({ SIMULATOR_SHARED_SECRET: SIM_SECRET, PAYMENTS_PROCESSOR_SECRET: "too-short" })
    ).toThrow(/PAYMENTS_PROCESSOR_SECRET/);
    expect(() =>
      loadConfig({
        SIMULATOR_SHARED_SECRET: "replace_with_at_least_32_byte_random_simulator_secret",
        PAYMENTS_PROCESSOR_SECRET: PROC_SECRET
      })
    ).toThrow(/SIMULATOR_SHARED_SECRET/);
    expect(() =>
      loadConfig({
        SIMULATOR_SHARED_SECRET: SIM_SECRET,
        PAYMENTS_PROCESSOR_SECRET: "replace_with_at_least_32_byte_random_processor_secret"
      })
    ).toThrow(/PAYMENTS_PROCESSOR_SECRET/);
    expect(() =>
      loadConfig({
        SIMULATOR_SHARED_SECRET: "this-is-an-example-secret-value-at-least-32-bytes",
        PAYMENTS_PROCESSOR_SECRET: PROC_SECRET
      })
    ).toThrow(/SIMULATOR_SHARED_SECRET/);
    expect(() =>
      loadConfig({
        SIMULATOR_SHARED_SECRET: SIM_SECRET,
        PAYMENTS_PROCESSOR_SECRET: "this-is-a-placeholder-secret-value-at-least-32-bytes"
      })
    ).toThrow(/PAYMENTS_PROCESSOR_SECRET/);
    expect(
      loadConfig({ SIMULATOR_SHARED_SECRET: SIM_SECRET, RAYS_PROCESSOR_SECRET: PROC_SECRET }).paymentsProcessorSecret
    ).toBe(PROC_SECRET);
  });
});

describe("HTTP /health and /v1/authorize validation & signatures", () => {
  let srv;

  afterEach(async () => {
    vi.useRealTimers();
    if (srv) {
      await srv.stop();
      srv = undefined;
    }
  });

  it("serves /health", async () => {
    srv = await startServer(makeConfig());
    const res = await fetch(`${srv.url}/health`);
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ status: "UP", service: "rayspay-simulator" });
  });

  it("rejects missing, bad, stale, and wrong-secret signatures", async () => {
    srv = await startServer(makeConfig());
    const body = JSON.stringify({
      paymentId: "11111111-1111-4111-8111-111111111111",
      amountPaise: 1000,
      scenario: "success"
    });

    // missing headers
    expect((await fetch(`${srv.url}/v1/authorize`, { method: "POST", body })).status).toBe(401);
    // bad sig
    expect(
      (await fetch(`${srv.url}/v1/authorize`, {
        method: "POST",
        headers: signedHeaders(body, { sigOverride: "ab".repeat(32) }),
        body
      })).status
    ).toBe(401);
    // stale timestamp
    const staleTs = String(Math.floor(Date.now() / 1000) - 600);
    expect(
      (await fetch(`${srv.url}/v1/authorize`, {
        method: "POST",
        headers: signedHeaders(body, { timestamp: staleTs }),
        body
      })).status
    ).toBe(401);
    // wrong secret
    expect(
      (await fetch(`${srv.url}/v1/authorize`, {
        method: "POST",
        headers: signedHeaders(body, { secret: "wrong-secret-at-least-32-bytes-long-000000" }),
        body
      })).status
    ).toBe(401);
  });

  it("enforces strict parsing, payload size limit, and Luhn card rejection", async () => {
    srv = await startServer(makeConfig());
    const pid = "11111111-1111-4111-8111-111111111112";

    // unknown field
    const extra = JSON.stringify({ paymentId: pid, amountPaise: 1000, scenario: "success", extra: 1 });
    expect((await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(extra), body: extra })).status).toBe(400);

    // bad amount
    const neg = JSON.stringify({ paymentId: pid, amountPaise: 0, scenario: "success" });
    expect((await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(neg), body: neg })).status).toBe(400);

    // bad scenario
    const badSc = JSON.stringify({ paymentId: pid, amountPaise: 100, scenario: "unknown" });
    expect((await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(badSc), body: badSc })).status).toBe(400);

    // oversized body > 16 KB
    const big = JSON.stringify({ paymentId: pid, amountPaise: 100, scenario: "success", pad: "x".repeat(17_000) });
    expect((await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(big), body: big })).status).toBe(413);

    // card-like string rejected with 422 without echoing
    const pan = makeLuhnValid("453914880343646");
    const withCard = JSON.stringify({ paymentId: pid, amountPaise: 100, scenario: `${pan.slice(0, 4)}-${pan.slice(4, 8)}-${pan.slice(8, 12)}-${pan.slice(12)}` });
    const cardRes = await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(withCard), body: withCard });
    expect(cardRes.status).toBe(422);
    expect(await cardRes.text()).not.toContain(pan);

    // Luhn-passing UUID paymentId is accepted
    const luhnUuid = `00000000-0000-0000-${pan.slice(0, 4)}-${pan.slice(4)}`;
    expect(containsCardData(luhnUuid)).toBe(true);
    const okUuidBody = JSON.stringify({ paymentId: luhnUuid, amountPaise: 100, scenario: "success" });
    const okRes = await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(okUuidBody), body: okUuidBody });
    expect(okRes.status).toBe(202);
  });

  it("deduplicates by paymentId and schedules nothing on duplicate", async () => {
    const delivered = [];
    srv = await startServer(makeConfig({ delays: { successMs: 50, insufficientFundsMs: 50, bankTimeoutMs: 50, lateCallbackMs: 50, duplicateGapMs: 50, outOfOrderGapMs: 50 } }), {
      deliver: async (payload) => {
        delivered.push(payload);
      }
    });
    const body = JSON.stringify({
      paymentId: "22222222-2222-4222-8222-222222222222",
      amountPaise: 5000,
      scenario: "success"
    });
    const first = await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(body), body });
    expect(first.status).toBe(202);

    const second = await fetch(`${srv.url}/v1/authorize`, { method: "POST", headers: signedHeaders(body), body });
    expect(second.status).toBe(200);
    expect(await second.json()).toEqual({ result: "already_requested" });

    await new Promise((r) => setTimeout(r, 120));
    expect(delivered).toHaveLength(1);
  });

  it("fires every scenario callback sequence on fake timers", async () => {
    vi.useFakeTimers();
    const config = makeConfig();
    const pid = "33333333-3333-4333-8333-333333333333";

    const runScenario = async (scenario, advanceMs) => {
      const events = [];
      const ctx = createApp(config, { deliver: async (p) => events.push({ t: Date.now(), ...p }) });
      const plan = buildScenarioPlan(scenario, pid, config.delays);
      for (const step of plan) {
        setTimeout(() => events.push(step.payload), step.delayMs);
      }
      await vi.advanceTimersByTimeAsync(advanceMs);
      ctx.close();
      return events;
    };

    const okEv = await runScenario("success", 300);
    expect(okEv).toHaveLength(1);
    expect(okEv[0].type).toBe("authorization_succeeded");
    expect(okEv[0].eventId).toBe(deriveEventId(pid, "authorization_succeeded"));

    const insEv = await runScenario("insufficient_funds", 300);
    expect(insEv).toHaveLength(1);
    expect(insEv[0].type).toBe("authorization_failed");
    expect(insEv[0].reason).toBe("insufficient_funds");

    const toEventsEarly = await runScenario("bank_timeout", 29_999);
    expect(toEventsEarly).toHaveLength(0);
    const toEv = await runScenario("bank_timeout", 30_000);
    expect(toEv).toHaveLength(1);
    expect(toEv[0].reason).toBe("bank_timeout");

    const lateEarly = await runScenario("late_callback", 7_999);
    expect(lateEarly).toHaveLength(0);
    const lateEv = await runScenario("late_callback", 8_000);
    expect(lateEv).toHaveLength(1);
    expect(lateEv[0].type).toBe("authorization_succeeded");

    const dupEv = await runScenario("duplicate_callback", 600);
    expect(dupEv).toHaveLength(2);
    expect(dupEv[0].eventId).toBe(dupEv[1].eventId);
    expect(dupEv[0].type).toBe("authorization_succeeded");

    const oooEv = await runScenario("out_of_order", 600);
    expect(oooEv).toHaveLength(2);
    expect(oooEv[0].type).toBe("authorization_succeeded");
    expect(oooEv[1].type).toBe("authorization_failed");
    expect(oooEv[0].eventId).not.toBe(oooEv[1].eventId);
  });
});

describe("seeded random determinism across 10,000 IDs and shuffled order", () => {
  it("always returns identical scenario for (seed, paymentId)", () => {
    const weights = { success: 85, insufficient_funds: 8, bank_timeout: 4, duplicate_callback: 3 };
    const seed = "determinism-seed-v1";
    const ids = Array.from({ length: 10_000 }, (_, i) => {
      const hex = i.toString(16).padStart(12, "0");
      return `00000000-0000-4000-8000-${hex}`;
    });

    const firstRun = new Map(ids.map((id) => [id, pickRandomScenario(seed, id, weights)]));
    // Shuffle deterministically (reverse + stride)
    const shuffled = [...ids].reverse();
    for (const id of shuffled) {
      expect(pickRandomScenario(seed, id, weights)).toBe(firstRun.get(id));
    }

    const counts = { success: 0, insufficient_funds: 0, bank_timeout: 0, duplicate_callback: 0 };
    for (const val of firstRun.values()) {
      counts[val]++;
    }
    expect(counts.success).toBeGreaterThan(8000);
    expect(counts.insufficient_funds).toBeGreaterThan(500);
    expect(counts.bank_timeout).toBeGreaterThan(200);
    expect(counts.duplicate_callback).toBeGreaterThan(150);
  });
});

describe("callback delivery retry, backoff, and permanent-failure rules", () => {
  const payload = {
    eventId: deriveEventId("44444444-4444-4444-8444-444444444444", "authorization_succeeded"),
    paymentId: "44444444-4444-4444-8444-444444444444",
    type: "authorization_succeeded"
  };

  it("retries network errors, 429, and 5xx up to max attempts with exponential backoff", async () => {
    expect(isRetryableStatus(429)).toBe(true);
    expect(isRetryableStatus(500)).toBe(true);
    expect(isRetryableStatus(503)).toBe(true);
    expect(isRetryableStatus(401)).toBe(false);
    expect(isRetryableStatus(404)).toBe(false);
    expect(computeBackoffMs(1, 200, () => 1)).toBe(200);
    expect(computeBackoffMs(2, 200, () => 1)).toBe(400);
    expect(computeBackoffMs(3, 200, () => 0)).toBe(400);

    const sleeps = [];
    const statuses = [500, 429, "net", 200];
    let calls = 0;
    const result = await deliverProcessorEvent(payload, makeConfig(), {
      fetch: async () => {
        const next = statuses[calls++];
        if (next === "net") throw new TypeError("fetch failed");
        return { ok: next >= 200 && next < 300, status: next };
      },
      sleep: async (ms) => sleeps.push(ms),
      random: () => 0.5,
      log: { warn: () => {} }
    });
    expect(result).toEqual({ delivered: true, status: 200, attempts: 4 });
    expect(sleeps).toHaveLength(3);
    expect(sleeps[1]).toBeGreaterThan(sleeps[0]);
    expect(sleeps[2]).toBeGreaterThan(sleeps[1]);
  });

  it("stops at max 6 attempts on persistent 5xx", async () => {
    let calls = 0;
    const logs = [];
    const result = await deliverProcessorEvent(payload, makeConfig(), {
      fetch: async () => {
        calls++;
        return { ok: false, status: 502 };
      },
      sleep: async () => {},
      log: { warn: (m) => logs.push(m) }
    });
    expect(result).toEqual({ delivered: false, permanent: false, status: 502, attempts: 6 });
    expect(calls).toBe(6);
    expect(logs.join("\n")).not.toContain(PROC_SECRET);
  });

  it("drops permanent 4xx (401, 404) immediately without retrying or logging secrets", async () => {
    for (const status of [401, 404]) {
      let calls = 0;
      const logs = [];
      const result = await deliverProcessorEvent(payload, makeConfig(), {
        fetch: async () => {
          calls++;
          return { ok: false, status };
        },
        sleep: async () => {
          throw new Error("should not sleep");
        },
        log: { warn: (m) => logs.push(m) }
      });
      expect(result).toEqual({ delivered: false, permanent: true, status, attempts: 1 });
      expect(calls).toBe(1);
      expect(logs[0]).toContain(String(status));
      expect(logs[0]).not.toContain(PROC_SECRET);
    }
  });
});

describe("BoundedPaymentSet eviction and cap guarantees", () => {
  it("enforces capacity and evicts oldest entries first", () => {
    const set = new BoundedPaymentSet(3);
    expect(set.add("p1")).toBe(true);
    expect(set.add("p2")).toBe(true);
    expect(set.add("p3")).toBe(true);
    expect(set.size).toBe(3);

    // Re-adding an existing entry does not evict anything
    expect(set.add("p1")).toBe(false);
    expect(set.has("p1")).toBe(true);
    expect(set.has("p2")).toBe(true);
    expect(set.has("p3")).toBe(true);

    // Adding a 4th evicts oldest (p1)
    expect(set.add("p4")).toBe(true);
    expect(set.size).toBe(3);
    expect(set.has("p1")).toBe(false);
    expect(set.has("p2")).toBe(true);
    expect(set.has("p3")).toBe(true);
    expect(set.has("p4")).toBe(true);

    // Adding a 5th evicts p2
    expect(set.add("p5")).toBe(true);
    expect(set.size).toBe(3);
    expect(set.has("p2")).toBe(false);
    expect(set.has("p3")).toBe(true);
    expect(set.has("p4")).toBe(true);
    expect(set.has("p5")).toBe(true);
  });

  it("never grows beyond cap after 200,000 inserts", () => {
    const cap = 100_000;
    const set = new BoundedPaymentSet(cap);
    for (let i = 0; i < 200_000; i++) {
      set.add(`pay-${i}`);
    }
    expect(set.size).toBe(cap);
    expect(set.has("pay-0")).toBe(false);
    expect(set.has("pay-99999")).toBe(false);
    expect(set.has("pay-100000")).toBe(true);
    expect(set.has("pay-199999")).toBe(true);
  });

  it("rejects non-positive cap in config", () => {
    expect(() =>
      loadConfig({
        SIMULATOR_SHARED_SECRET: SIM_SECRET,
        PAYMENTS_PROCESSOR_SECRET: PROC_SECRET,
        SIMULATOR_MAX_TRACKED_PAYMENTS: "0"
      })
    ).toThrow(/SIMULATOR_MAX_TRACKED_PAYMENTS/);
  });
});
