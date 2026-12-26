export const MIN_SECRET_BYTES = 32;
const FORBIDDEN_DEFAULT = "change-me";

export function requireStrongSecret(env, name) {
  const raw = String(env[name] || "").trim();
  if (!raw) {
    throw new Error(`Fail-closed security error: ${name} must be set`);
  }
  const lower = raw.toLowerCase();
  if (lower === FORBIDDEN_DEFAULT) {
    throw new Error(`Fail-closed security error: ${name} must not be '${FORBIDDEN_DEFAULT}'`);
  }
  if (lower.startsWith("replace_with_")) {
    throw new Error(`Fail-closed security error: ${name} must not use a 'replace_with_' placeholder`);
  }
  if (lower.includes("example") || lower.includes("placeholder")) {
    throw new Error(`Fail-closed security error: ${name} must not contain placeholder text`);
  }
  if (Buffer.byteLength(raw, "utf8") < MIN_SECRET_BYTES) {
    throw new Error(`Fail-closed security error: ${name} must be at least ${MIN_SECRET_BYTES} bytes`);
  }
  return raw;
}

export function loadConfig(env = process.env) {
  const port = parseInt(env.PORT || "3002", 10);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("PORT must be an integer between 1 and 65535");
  }

  const internalSecret = requireStrongSecret(env, "CHECKOUT_INTERNAL_SECRET");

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
