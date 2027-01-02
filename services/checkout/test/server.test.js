import { randomBytes } from "node:crypto";
import { describe, it, expect, vi } from "vitest";
import { loadConfig } from "../server/config.js";
import { createPaymentsClient, UpstreamError } from "../server/paymentsClient.js";
import { createApp } from "../server/app.js";

const SECRET = "test-checkout-internal-secret-32-bytes-ok!!";
const VALID_TOKEN = randomBytes(32).toString("base64url");

async function withServer(app, fn) {
  const server = await new Promise((resolve) => {
    const s = app.listen(0, "127.0.0.1", () => resolve(s));
  });
  try {
    const { port } = server.address();
    await fn(`http://127.0.0.1:${port}`);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

describe("checkout server config and BFF", () => {
  it("fails closed on missing, default, short, or placeholder CHECKOUT_INTERNAL_SECRET", () => {
    expect(() => loadConfig({})).toThrow();
    expect(() => loadConfig({ CHECKOUT_INTERNAL_SECRET: "change-me" })).toThrow();
    expect(() => loadConfig({ CHECKOUT_INTERNAL_SECRET: "CHANGE-ME" })).toThrow();
    expect(() => loadConfig({ CHECKOUT_INTERNAL_SECRET: "too-short" })).toThrow();
    expect(() =>
      loadConfig({ CHECKOUT_INTERNAL_SECRET: "replace_with_at_least_32_byte_random_checkout_internal_secret" })
    ).toThrow(/CHECKOUT_INTERNAL_SECRET/);
    expect(() =>
      loadConfig({ CHECKOUT_INTERNAL_SECRET: "this-is-an-example-secret-value-at-least-32-bytes" })
    ).toThrow(/CHECKOUT_INTERNAL_SECRET/);
    expect(() =>
      loadConfig({ CHECKOUT_INTERNAL_SECRET: "this-is-a-placeholder-secret-value-at-least-32-bytes" })
    ).toThrow(/CHECKOUT_INTERNAL_SECRET/);
    expect(loadConfig({ CHECKOUT_INTERNAL_SECRET: SECRET }).port).toBe(3002);
  });

  it("enforces strict CSP, validates tokens, and encodes only the sandbox URL in the QR (never upi://)", async () => {
    let capturedQrInput = "";
    const paymentsClient = {
      lookup: vi.fn().mockResolvedValue({
        status: 200,
        data: {
          status: "open",
          amount: 10000,
          fee: 200,
          total: 10200,
          feePayer: "customer",
          currency: "INR",
          merchantDisplayName: "Demo Shop",
          expiresAt: "2026-12-21T20:00:00Z",
          allowedMethods: ["card", "upi", "netbanking"],
          successUrl: "https://merchant.example/ok",
          cancelUrl: "javascript:alert(1)"
        }
      }),
      pay: vi.fn().mockResolvedValue({
        status: 202,
        data: { status: "processing", paymentStatus: "created", replayed: false }
      }),
      status: vi.fn().mockResolvedValue({
        status: 200,
        data: { status: "completed", paymentStatus: "captured", amount: 10000, fee: 200, total: 10200, feePayer: "customer" }
      })
    };

    const app = createApp({
      config: {
        internalSecret: SECRET,
        publicBaseUrl: "http://127.0.0.1:3002",
        ipRateLimitPerMinute: 100,
        tokenRateLimitPerMinute: 100,
        maxConcurrentPolls: 10
      },
      paymentsClient,
      qrGenerator: async (text) => {
        capturedQrInput = text;
        return "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>";
      }
    });

    await withServer(app, async (baseUrl) => {
      const health = await fetch(`${baseUrl}/health`);
      expect(health.status).toBe(200);
      expect(health.headers.get("content-security-policy")).toContain("default-src 'self'");
      expect(health.headers.get("content-security-policy")).toContain("script-src 'self'");
      expect(health.headers.get("content-security-policy")).toContain("style-src 'self'");

      // Invalid tokens -> generic 404
      expect((await fetch(`${baseUrl}/c/not-a-valid-token`)).status).toBe(404);
      expect((await fetch(`${baseUrl}/api/session?token=bad`)).status).toBe(404);
      expect((await fetch(`${baseUrl}/api/status?token=bad`)).status).toBe(404);

      const sessRes = await fetch(`${baseUrl}/api/session?token=${VALID_TOKEN}`);
      expect(sessRes.status).toBe(200);
      const sessJson = await sessRes.json();
      expect(capturedQrInput).toBe(`http://127.0.0.1:3002/c/${VALID_TOKEN}/sandbox`);
      expect(capturedQrInput).not.toMatch(/^upi:/i);
      expect(sessJson.qrDataUrl).toMatch(/^data:image\/svg\+xml;base64,/);
      expect(sessJson.cancelUrl).toBeNull();
      expect(sessJson.successUrl).toBe("https://merchant.example/ok");
      expect(JSON.stringify(sessJson)).not.toContain(SECRET);

      const badPay = await fetch(`${baseUrl}/api/pay`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ token: VALID_TOKEN, method: "crypto", outcome: "approve" })
      });
      expect(badPay.status).toBe(400);

      const okPay = await fetch(`${baseUrl}/api/pay`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ token: VALID_TOKEN, method: "upi", outcome: "approve" })
      });
      expect(okPay.status).toBe(202);
      expect(JSON.stringify(await okPay.json())).not.toContain(SECRET);
    });
  });

  it("applies rate limits, concurrent poll cap, and maps upstream errors without leaking bodies", async () => {
    let releasePoll;
    const pollGate = new Promise((resolve) => {
      releasePoll = resolve;
    });

    const app = createApp({
      config: {
        internalSecret: SECRET,
        publicBaseUrl: "http://127.0.0.1:3002",
        ipRateLimitPerMinute: 4,
        tokenRateLimitPerMinute: 4,
        maxConcurrentPolls: 1
      },
      paymentsClient: {
        lookup: vi.fn().mockRejectedValue(new UpstreamError(503, "SERVICE_UNAVAILABLE", "Payment service unavailable")),
        pay: vi.fn(),
        status: vi.fn().mockImplementation(async () => {
          await pollGate;
          return { status: 200, data: { status: "processing" } };
        })
      },
      qrGenerator: async () => "<svg></svg>"
    });

    await withServer(app, async (baseUrl) => {
      const p1 = fetch(`${baseUrl}/api/status?token=${VALID_TOKEN}`);
      await new Promise((r) => setTimeout(r, 30));
      const p2 = await fetch(`${baseUrl}/api/status?token=${VALID_TOKEN}`);
      expect(p2.status).toBe(429);
      releasePoll();
      expect((await p1).status).toBe(200);

      const errRes = await fetch(`${baseUrl}/api/session?token=${VALID_TOKEN}`);
      expect(errRes.status).toBe(503);
      const errBody = await errRes.json();
      expect(errBody.code).toBe("SERVICE_UNAVAILABLE");

      // Drain remaining allowed request (4th) then 5th exceeds per-IP limit (4)
      const fourthRes = await fetch(`${baseUrl}/api/session?token=${VALID_TOKEN}`);
      expect(fourthRes.status).toBe(503);
      const rlRes = await fetch(`${baseUrl}/api/session?token=${VALID_TOKEN}`);
      expect(rlRes.status).toBe(429);
    });
  });

  it("paymentsClient maps upstream 500 to generic 503 without leaking body", async () => {
    const client = createPaymentsClient({
      baseUrl: "http://payments.test",
      internalSecret: SECRET,
      fetchImpl: async () =>
        new Response(JSON.stringify({ secret: "SUPER_SENSITIVE_UPSTREAM_BODY" }), { status: 500 })
    });

    await expect(client.lookup(VALID_TOKEN)).rejects.toMatchObject({
      status: 503,
      code: "SERVICE_UNAVAILABLE",
      message: "Payment service unavailable"
    });
  });

  it("keeps /api/status polling rate limit separate from /api/pay", async () => {
    const paymentsClient = {
      lookup: vi.fn(),
      pay: vi.fn().mockResolvedValue({
        status: 202,
        data: { status: "processing", paymentStatus: "created", replayed: false }
      }),
      status: vi.fn().mockResolvedValue({
        status: 200,
        data: { status: "open", paymentStatus: null, amount: 1000, fee: 0, total: 1000, feePayer: "merchant" }
      })
    };

    const app = createApp({
      config: {
        internalSecret: SECRET,
        publicBaseUrl: "http://127.0.0.1:3002",
        ipRateLimitPerMinute: 100,
        tokenRateLimitPerMinute: 1,
        statusRateLimitPerMinute: 5,
        maxConcurrentPolls: 10
      },
      paymentsClient,
      qrGenerator: async () => "<svg></svg>"
    });

    await withServer(app, async (baseUrl) => {
      for (let i = 0; i < 4; i++) {
        expect((await fetch(`${baseUrl}/api/status?token=${VALID_TOKEN}`)).status).toBe(200);
      }
      const payRes = await fetch(`${baseUrl}/api/pay`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ token: VALID_TOKEN, method: "card", outcome: "approve" })
      });
      expect(payRes.status).toBe(202);
    });
  });

  it("paymentsClient maps 409 DUPLICATE_MERCHANT_REFERENCE cleanly", async () => {
    const client = createPaymentsClient({
      baseUrl: "http://payments.test",
      internalSecret: SECRET,
      fetchImpl: async () =>
        new Response(JSON.stringify({ code: "DUPLICATE_MERCHANT_REFERENCE", message: "dup" }), { status: 409 })
    });

    await expect(client.pay({ token: VALID_TOKEN, method: "card", outcome: "approve" })).rejects.toMatchObject({
      status: 409,
      code: "DUPLICATE_MERCHANT_REFERENCE"
    });
  });

  it("serves and rate-limits payment link endpoints and rejects malformed public IDs", async () => {
    const VALID_PUBLIC_ID = `pl_${"b".repeat(43)}`;
    const paymentsClient = {
      lookup: vi.fn(),
      pay: vi.fn(),
      status: vi.fn(),
      lookupLink: vi.fn().mockResolvedValue({
        status: 200,
        data: {
          status: "active",
          amount: 10000,
          fee: 200,
          total: 10200,
          feePayer: "customer",
          currency: "INR",
          description: "Invoice #42",
          merchantDisplayName: "Link Shop",
          expiresAt: "2027-02-01T00:00:00Z"
        }
      }),
      startLink: vi.fn().mockResolvedValue({
        status: 201,
        data: { token: VALID_TOKEN, url: `http://127.0.0.1:3002/c/${VALID_TOKEN}` }
      })
    };

    const app = createApp({
      config: {
        internalSecret: SECRET,
        publicBaseUrl: "http://127.0.0.1:3002",
        ipRateLimitPerMinute: 100,
        linkRateLimitPerMinute: 2,
        linkStartRateLimitPerMinute: 1
      },
      paymentsClient,
      qrGenerator: async () => "<svg></svg>"
    });

    await withServer(app, async (baseUrl) => {
      expect((await fetch(`${baseUrl}/p/not-a-valid-id`)).status).toBe(404);
      expect((await fetch(`${baseUrl}/api/link?publicId=bad`)).status).toBe(404);
      expect((await fetch(`${baseUrl}/p/${VALID_PUBLIC_ID}`)).status).toBe(200);

      const getRes = await fetch(`${baseUrl}/api/link?publicId=${VALID_PUBLIC_ID}`);
      expect(getRes.status).toBe(200);
      expect(await getRes.json()).toMatchObject({
        status: "active",
        description: "Invoice #42",
        total: 10200
      });

      const startRes = await fetch(`${baseUrl}/api/link/start`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ publicId: VALID_PUBLIC_ID })
      });
      expect(startRes.status).toBe(201);
      expect(await startRes.json()).toEqual({ redirectPath: `/c/${VALID_TOKEN}` });

      // linkStartRateLimitPerMinute = 1 -> second start gets 429
      const limitedStart = await fetch(`${baseUrl}/api/link/start`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ publicId: VALID_PUBLIC_ID })
      });
      expect(limitedStart.status).toBe(429);

      // linkRateLimitPerMinute = 2 -> 3rd lookup gets 429
      expect((await fetch(`${baseUrl}/api/link?publicId=${VALID_PUBLIC_ID}`)).status).toBe(200);
      expect((await fetch(`${baseUrl}/api/link?publicId=${VALID_PUBLIC_ID}`)).status).toBe(429);
    });
  });

  it("paymentsClient maps payment link 409 error codes cleanly", async () => {
    for (const code of [
      "PAYMENT_LINK_ALREADY_PAID",
      "PAYMENT_LINK_ATTEMPT_IN_PROGRESS",
      "PAYMENT_LINK_DEACTIVATED",
      "PAYMENT_LINK_EXPIRED"
    ]) {
      const client = createPaymentsClient({
        baseUrl: "http://payments.test",
        internalSecret: SECRET,
        fetchImpl: async () => new Response(JSON.stringify({ code, message: "msg" }), { status: 409 })
      });
      await expect(client.startLink(`pl_${"c".repeat(43)}`)).rejects.toMatchObject({ status: 409, code });
    }
  });
});
