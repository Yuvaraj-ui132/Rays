import { randomUUID } from "node:crypto";
import { signInternalRequest } from "./signing.js";

export class UpstreamError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export function createPaymentsClient({
  baseUrl,
  internalSecret,
  timeoutMs = 5000,
  fetchImpl = fetch,
  nowMs = () => Date.now()
}) {
  async function signedPost(path, payload) {
    const rawBody = Buffer.from(JSON.stringify(payload), "utf8");
    const ts = String(Math.floor(nowMs() / 1000));
    const reqId = randomUUID();
    const sig = signInternalRequest(internalSecret, ts, reqId, rawBody);

    let res;
    try {
      res = await fetchImpl(`${baseUrl}${path}`, {
        method: "POST",
        headers: {
          "content-type": "application/json",
          accept: "application/json",
          "x-rayspay-timestamp": ts,
          "x-rayspay-request-id": reqId,
          "x-rayspay-signature": sig
        },
        body: rawBody,
        signal: AbortSignal.timeout(timeoutMs)
      });
    } catch {
      throw new UpstreamError(503, "SERVICE_UNAVAILABLE", "Payment service unavailable");
    }

    const text = await res.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }

    if (res.ok) {
      return { status: res.status, data: json };
    }

    if (res.status === 404) {
      throw new UpstreamError(404, "NOT_FOUND", "Checkout session not found");
    }
    if (res.status === 409) {
      const code = typeof json?.code === "string" ? json.code : "CONFLICT";
      if (code === "SESSION_EXPIRED") {
        throw new UpstreamError(409, "SESSION_EXPIRED", "Checkout session has expired");
      }
      if (code === "DUPLICATE_MERCHANT_REFERENCE") {
        throw new UpstreamError(409, "DUPLICATE_MERCHANT_REFERENCE", "Duplicate client reference for this merchant");
      }
      throw new UpstreamError(409, "SESSION_NOT_OPEN", "Checkout session is no longer open");
    }
    if (res.status === 400 || res.status === 422) {
      throw new UpstreamError(400, "INVALID_REQUEST", "Invalid payment request");
    }
    if (res.status >= 500) {
      throw new UpstreamError(503, "SERVICE_UNAVAILABLE", "Payment service unavailable");
    }
    throw new UpstreamError(502, "BAD_GATEWAY", "Payment service rejected the request");
  }

  return {
    lookup: (token) => signedPost("/internal/checkout/lookup", { token }),
    pay: ({ token, method, outcome }) => signedPost("/internal/checkout/pay", { token, method, outcome }),
    status: (token) => signedPost("/internal/checkout/status", { token })
  };
}
