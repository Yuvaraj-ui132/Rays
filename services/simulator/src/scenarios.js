import { createHash } from "node:crypto";

export const ALLOWED_SCENARIOS = Object.freeze([
  "success",
  "insufficient_funds",
  "bank_timeout",
  "late_callback",
  "duplicate_callback",
  "out_of_order",
  "random"
]);

export const RANDOM_SCENARIO_ORDER = Object.freeze([
  "success",
  "insufficient_funds",
  "bank_timeout",
  "duplicate_callback"
]);

/**
 * Derives a deterministic RFC 4122-shaped v5 UUID from paymentId and eventType.
 * Retries and duplicate_callback events therefore carry the exact same eventId.
 */
export function deriveEventId(paymentId, eventType) {
  const hash = createHash("sha256")
    .update(`rayspay:processor-event:${paymentId}:${eventType}`, "utf8")
    .digest();
  const bytes = Buffer.from(hash.subarray(0, 16));
  bytes[6] = (bytes[6] & 0x0f) | 0x50;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20, 32)}`;
}

/**
 * Pure seeded scenario picker depending only on (seed, paymentId).
 * Order of requests and simulator history have zero effect.
 */
export function pickRandomScenario(seed, paymentId, weights) {
  const entries = RANDOM_SCENARIO_ORDER.map((name) => [name, weights[name] ?? 0]);
  const total = entries.reduce((sum, [, w]) => sum + w, 0);
  if (total <= 0) {
    throw new Error("Total random scenario weight must be positive");
  }
  const digest = createHash("sha256").update(`${seed}:${paymentId}`, "utf8").digest();
  const bucket = digest.readUInt32BE(0) % total;
  let cumulative = 0;
  for (const [name, weight] of entries) {
    cumulative += weight;
    if (bucket < cumulative) {
      return name;
    }
  }
  return entries[entries.length - 1][0];
}

export function resolveScenario(requestedScenario, seed, paymentId, weights) {
  if (requestedScenario === "random") {
    return pickRandomScenario(seed, paymentId, weights);
  }
  return requestedScenario;
}

/**
 * Builds the exact scheduled processor callbacks for a resolved scenario.
 * Returns array of { delayMs, payload: { eventId, paymentId, type, reason? } }.
 */
export function buildScenarioPlan(resolvedScenario, paymentId, delays) {
  const okEventId = deriveEventId(paymentId, "authorization_succeeded");
  const failEventId = deriveEventId(paymentId, "authorization_failed");

  switch (resolvedScenario) {
    case "success":
      return [
        {
          delayMs: delays.successMs,
          payload: { eventId: okEventId, paymentId, type: "authorization_succeeded" }
        }
      ];
    case "insufficient_funds":
      return [
        {
          delayMs: delays.insufficientFundsMs,
          payload: {
            eventId: failEventId,
            paymentId,
            type: "authorization_failed",
            reason: "insufficient_funds"
          }
        }
      ];
    case "bank_timeout":
      return [
        {
          delayMs: delays.bankTimeoutMs,
          payload: {
            eventId: failEventId,
            paymentId,
            type: "authorization_failed",
            reason: "bank_timeout"
          }
        }
      ];
    case "late_callback":
      return [
        {
          delayMs: delays.lateCallbackMs,
          payload: { eventId: okEventId, paymentId, type: "authorization_succeeded" }
        }
      ];
    case "duplicate_callback":
      return [
        {
          delayMs: delays.successMs,
          payload: { eventId: okEventId, paymentId, type: "authorization_succeeded" }
        },
        {
          delayMs: delays.successMs + delays.duplicateGapMs,
          payload: { eventId: okEventId, paymentId, type: "authorization_succeeded" }
        }
      ];
    case "out_of_order":
      return [
        {
          delayMs: delays.successMs,
          payload: { eventId: okEventId, paymentId, type: "authorization_succeeded" }
        },
        {
          delayMs: delays.successMs + delays.outOfOrderGapMs,
          payload: {
            eventId: failEventId,
            paymentId,
            type: "authorization_failed",
            reason: "out_of_order_failure"
          }
        }
      ];
    default:
      throw new Error(`Unsupported scenario: ${resolvedScenario}`);
  }
}
