export const MIN_SECRET_BYTES = 32;
const FORBIDDEN_DEFAULT = "change-me";

export function loadConfig(env = process.env) {
  const port = parseInt(env.PORT || "3002", 10);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("PORT must be an integer between 1 and 65535");
  }

  const internalSecret = String(env.CHECKOUT_INTERNAL_SECRET || "").trim();
  if (!internalSecret || internalSecret.toLowerCase() === FORBIDDEN_DEFAULT) {
    throw new Error("CHECKOUT_INTERNAL_SECRET must be set and not 'change-me'");
  }
  if (Buffer.byteLength(internalSecret, "utf8") < MIN_SECRET_BYTES) {
    throw new Error(`CHECKOUT_INTERNAL_SECRET must be at least ${MIN_SECRET_BYTES} bytes`);
  }

  const paymentsBaseUrl = String(env.PAYMENTS_BASE_URL || "http://127.0.0.1:8080")
    .trim()
    .replace(/\/+$/, "");
  const publicBaseUrl = String(env.CHECKOUT_PUBLIC_BASE_URL || `http://127.0.0.1:${port}`)
    .trim()
    .replace(/\/+$/, "");

  const parsePositive = (raw, fallback) => {
    const n = parseInt(raw ?? "", 10);
    return Number.isInteger(n) && n > 0 ? n : fallback;
  };

  return {
    port,
    internalSecret,
    paymentsBaseUrl,
    publicBaseUrl,
    ipRateLimitPerMinute: parsePositive(env.CHECKOUT_RATE_LIMIT_IP_PER_MINUTE, 120),
    tokenRateLimitPerMinute: parsePositive(env.CHECKOUT_RATE_LIMIT_TOKEN_PER_MINUTE, 60),
    maxConcurrentPolls: parsePositive(env.CHECKOUT_MAX_CONCURRENT_POLLS, 50),
    upstreamTimeoutMs: parsePositive(env.CHECKOUT_UPSTREAM_TIMEOUT_MS, 5000),
    bodyLimit: "8kb"
  };
}
