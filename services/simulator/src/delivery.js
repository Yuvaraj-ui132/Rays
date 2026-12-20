import { computeHmacHex } from "./security.js";

function defaultSleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export function isRetryableStatus(status) {
  return status === 429 || (status >= 500 && status <= 599);
}

export function computeBackoffMs(attempt, baseBackoffMs, rng = Math.random) {
  const exp = baseBackoffMs * 2 ** (attempt - 1);
  const jitterFactor = 0.5 + rng() * 0.5;
  return Math.max(1, Math.round(exp * jitterFactor));
}

/**
 * Delivers a signed processor callback to POST /internal/processor-events with
 * exponential backoff + jitter (max 6 attempts by default) on network errors, 429, and 5xx.
 * Other 4xx responses (including 401 and 404) are treated as permanent and dropped immediately.
 * Never logs secrets, signatures, or full payloads.
 */
export async function deliverProcessorEvent(payload, config, deps = {}) {
  const fetchFn = deps.fetch ?? globalThis.fetch;
  const sleepFn = deps.sleep ?? defaultSleep;
  const nowFn = deps.now ?? Date.now;
  const rng = deps.random ?? Math.random;
  const log = deps.log ?? console;

  const rawBody = Buffer.from(JSON.stringify(payload), "utf8");
  const url = `${config.paymentsBaseUrl}/internal/processor-events`;
  const maxAttempts = config.maxDeliveryAttempts;

  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    const timestamp = String(Math.floor(nowFn() / 1000));
    const signature = computeHmacHex(config.paymentsProcessorSecret, timestamp, payload.eventId, rawBody);

    try {
      const controller = new AbortController();
      const timeoutId = setTimeout(() => controller.abort(), config.deliveryTimeoutMs);
      let response;
      try {
        response = await fetchFn(url, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-Rayspay-Timestamp": timestamp,
            "X-Rayspay-Signature": signature
          },
          body: rawBody,
          signal: controller.signal
        });
      } finally {
        clearTimeout(timeoutId);
      }

      if (response.ok) {
        return { delivered: true, status: response.status, attempts: attempt };
      }

      if (!isRetryableStatus(response.status)) {
        log.warn(
          JSON.stringify({
            level: "warn",
            msg: "processor_callback_dropped_permanent",
            status: response.status,
            paymentId: payload.paymentId,
            eventType: payload.type,
            attempt
          })
        );
        return { delivered: false, permanent: true, status: response.status, attempts: attempt };
      }

      log.warn(
        JSON.stringify({
          level: "warn",
          msg: "processor_callback_retryable_status",
          status: response.status,
          paymentId: payload.paymentId,
          eventType: payload.type,
          attempt
        })
      );
      if (attempt < maxAttempts) {
        await sleepFn(computeBackoffMs(attempt, config.baseBackoffMs, rng));
      } else {
        return { delivered: false, permanent: false, status: response.status, attempts: attempt };
      }
    } catch (err) {
      log.warn(
        JSON.stringify({
          level: "warn",
          msg: "processor_callback_network_error",
          errorName: err?.name ?? "Error",
          paymentId: payload.paymentId,
          eventType: payload.type,
          attempt
        })
      );
      if (attempt < maxAttempts) {
        await sleepFn(computeBackoffMs(attempt, config.baseBackoffMs, rng));
      } else {
        return { delivered: false, permanent: false, status: 0, attempts: attempt };
      }
    }
  }

  return { delivered: false, permanent: false, status: 0, attempts: maxAttempts };
}
