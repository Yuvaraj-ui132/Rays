const MIN_SECRET_BYTES = 32;
const FORBIDDEN_DEFAULT = "change-me";

export function requireStrongSecret(env, name) {
  const raw = (env[name] ?? "").trim();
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

function parsePositiveInt(env, name, fallback) {
  const raw = env[name];
  if (raw === undefined || raw === null || String(raw).trim() === "") {
    return fallback;
  }
  const n = Number(raw);
  if (!Number.isInteger(n) || n < 0) {
    throw new Error(`Invalid integer config ${name}`);
  }
  return n;
}

export function loadConfig(env = process.env) {
  const simulatorSharedSecret = requireStrongSecret(env, "SIMULATOR_SHARED_SECRET");
  const hasRaysProc = env.RAYS_PROCESSOR_SECRET !== undefined && String(env.RAYS_PROCESSOR_SECRET).trim() !== "";
  const processorSecretVar = hasRaysProc ? "RAYS_PROCESSOR_SECRET" : "PAYMENTS_PROCESSOR_SECRET";
  const paymentsProcessorSecret = requireStrongSecret(env, processorSecretVar);
  const paymentsBaseUrl = (env.PAYMENTS_BASE_URL ?? "http://127.0.0.1:8080").trim().replace(/\/+$/, "");

  const weights = {
    success: parsePositiveInt(env, "SIMULATOR_WEIGHT_SUCCESS", 85),
    insufficient_funds: parsePositiveInt(env, "SIMULATOR_WEIGHT_INSUFFICIENT_FUNDS", 8),
    bank_timeout: parsePositiveInt(env, "SIMULATOR_WEIGHT_BANK_TIMEOUT", 4),
    duplicate_callback: parsePositiveInt(env, "SIMULATOR_WEIGHT_DUPLICATE_CALLBACK", 3)
  };
  const totalWeight = Object.values(weights).reduce((a, b) => a + b, 0);
  if (totalWeight <= 0) {
    throw new Error("At least one SIMULATOR_WEIGHT_* value must be > 0");
  }

  const maxTrackedPayments = parsePositiveInt(env, "SIMULATOR_MAX_TRACKED_PAYMENTS", 100_000);
  if (maxTrackedPayments < 1) {
    throw new Error("SIMULATOR_MAX_TRACKED_PAYMENTS must be >= 1");
  }

  return {
    port: parsePositiveInt(env, "PORT", 8082),
    simulatorSharedSecret,
    paymentsProcessorSecret,
    paymentsBaseUrl,
    seed: (env.SIMULATOR_SEED ?? "rayspay-default-seed").trim(),
    delays: {
      successMs: parsePositiveInt(env, "SIMULATOR_DELAY_SUCCESS_MS", 300),
      insufficientFundsMs: parsePositiveInt(env, "SIMULATOR_DELAY_INSUFFICIENT_FUNDS_MS", 300),
      bankTimeoutMs: parsePositiveInt(env, "SIMULATOR_DELAY_BANK_TIMEOUT_MS", 30_000),
      lateCallbackMs: parsePositiveInt(env, "SIMULATOR_DELAY_LATE_CALLBACK_MS", 8_000),
      duplicateGapMs: parsePositiveInt(env, "SIMULATOR_DELAY_DUPLICATE_GAP_MS", 200),
      outOfOrderGapMs: parsePositiveInt(env, "SIMULATOR_DELAY_OUT_OF_ORDER_GAP_MS", 250)
    },
    weights,
    maxBodyBytes: 16 * 1024,
    maxClockSkewSeconds: 300,
    maxTrackedPayments,
    rateLimitPerMinute: parsePositiveInt(env, "SIMULATOR_RATE_LIMIT_PER_MINUTE", 600),
    maxDeliveryAttempts: parsePositiveInt(env, "SIMULATOR_MAX_DELIVERY_ATTEMPTS", 6),
    baseBackoffMs: parsePositiveInt(env, "SIMULATOR_BASE_BACKOFF_MS", 200),
    deliveryTimeoutMs: parsePositiveInt(env, "SIMULATOR_DELIVERY_TIMEOUT_MS", 5_000)
  };
}
