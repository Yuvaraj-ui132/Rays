import express from "express";
import { rateLimit } from "express-rate-limit";
import { BoundedPaymentSet } from "./bounded-set.js";
import { deliverProcessorEvent } from "./delivery.js";
import { ALLOWED_SCENARIOS, buildScenarioPlan, resolveScenario } from "./scenarios.js";
import { CANONICAL_UUID, containsCardData, isTimestampFresh, verifyHmacSignature } from "./security.js";

const ALLOWED_FIELDS = new Set(["paymentId", "amountPaise", "scenario"]);

function hasDuplicateJsonKeys(rawText) {
  const seen = new Set();
  let i = 0;
  let depth = 0;
  const len = rawText.length;

  while (i < len) {
    const ch = rawText[i];
    if (ch === "{") {
      depth++;
      i++;
      continue;
    }
    if (ch === "}") {
      depth--;
      i++;
      continue;
    }
    if (ch === '"') {
      const start = i + 1;
      i++;
      while (i < len) {
        if (rawText[i] === "\\") {
          i += 2;
          continue;
        }
        if (rawText[i] === '"') {
          break;
        }
        i++;
      }
      const str = rawText.slice(start, i);
      i++; // skip closing quote
      if (depth === 1) {
        let j = i;
        while (j < len && (rawText[j] === " " || rawText[j] === "\t" || rawText[j] === "\n" || rawText[j] === "\r")) {
          j++;
        }
        if (rawText[j] === ":") {
          if (seen.has(str)) {
            return true;
          }
          seen.add(str);
        }
      }
      continue;
    }
    i++;
  }
  return false;
}

function sendError(res, status, code, message) {
  return res.status(status).json({ code, message });
}

export function createApp(config, deps = {}) {
  const app = express();
  app.disable("x-powered-by");

  const nowFn = deps.now ?? Date.now;
  const log = deps.log ?? console;
  const deliver = deps.deliver ?? ((payload) => deliverProcessorEvent(payload, config, deps));
  const requestedPayments = new BoundedPaymentSet(config.maxTrackedPayments ?? 100_000);
  const pendingTimers = new Set();

  app.get("/health", (_req, res) => {
    res.status(200).json({ status: "UP", service: "rayspay-simulator" });
  });

  const authorizeLimiter = rateLimit({
    windowMs: 60_000,
    max: config.rateLimitPerMinute ?? 600,
    standardHeaders: true,
    legacyHeaders: false,
    handler: (_req, res) => sendError(res, 429, "RATE_LIMIT_EXCEEDED", "Too many requests")
  });

  app.post(
    "/v1/authorize",
    authorizeLimiter,
    express.raw({ type: () => true, limit: config.maxBodyBytes }),
    (req, res) => {
      const timestamp = req.get("X-Rayspay-Timestamp");
      const requestId = req.get("X-Rayspay-Request-Id");
      const signature = req.get("X-Rayspay-Signature");

      if (!timestamp || !requestId || !signature) {
        return sendError(res, 401, "UNAUTHORIZED", "Missing simulator signature headers");
      }
      if (!isTimestampFresh(timestamp, config.maxClockSkewSeconds, nowFn())) {
        return sendError(res, 401, "UNAUTHORIZED", "Simulator timestamp out of range");
      }
      if (!Buffer.isBuffer(req.body) || req.body.length === 0) {
        return sendError(res, 401, "UNAUTHORIZED", "Invalid simulator signature");
      }
      if (!verifyHmacSignature(config.simulatorSharedSecret, timestamp, requestId, req.body, signature)) {
        return sendError(res, 401, "UNAUTHORIZED", "Invalid simulator signature");
      }

      const contentType = (req.get("Content-Type") ?? "").toLowerCase();
      if (!contentType.startsWith("application/json")) {
        return sendError(res, 415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json");
      }

      const rawText = req.body.toString("utf8");
      if (hasDuplicateJsonKeys(rawText)) {
        return sendError(res, 400, "INVALID_JSON", "Duplicate JSON keys are not permitted");
      }

      let parsed;
      try {
        parsed = JSON.parse(rawText);
      } catch {
        return sendError(res, 400, "INVALID_JSON", "Malformed JSON request body");
      }
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return sendError(res, 400, "INVALID_REQUEST", "Request body must be a JSON object");
      }

      // Check every string value except a strictly valid UUID paymentId for Luhn-valid card data.
      for (const [key, value] of Object.entries(parsed)) {
        if (key === "paymentId" && typeof value === "string" && CANONICAL_UUID.test(value)) {
          continue;
        }
        if (containsCardData(value)) {
          return sendError(res, 422, "REAL_CARD_DATA_REJECTED", "Real card numbers are not permitted in test mode");
        }
      }

      for (const key of Object.keys(parsed)) {
        if (!ALLOWED_FIELDS.has(key)) {
          return sendError(res, 400, "INVALID_REQUEST", "Unknown field in request body");
        }
      }

      const { paymentId, amountPaise, scenario } = parsed;
      if (typeof paymentId !== "string" || !CANONICAL_UUID.test(paymentId)) {
        return sendError(res, 400, "INVALID_REQUEST", "paymentId must be a valid UUID");
      }
      if (typeof amountPaise !== "number" || !Number.isSafeInteger(amountPaise) || amountPaise <= 0) {
        return sendError(res, 400, "INVALID_REQUEST", "amountPaise must be a positive integer");
      }
      if (typeof scenario !== "string" || !ALLOWED_SCENARIOS.includes(scenario)) {
        return sendError(res, 400, "INVALID_REQUEST", "Unknown scenario value");
      }

      const normalizedPaymentId = paymentId.toLowerCase();
      if (requestedPayments.has(normalizedPaymentId)) {
        return res.status(200).json({ result: "already_requested" });
      }
      requestedPayments.add(normalizedPaymentId);

      const resolvedScenario = resolveScenario(scenario, config.seed, normalizedPaymentId, config.weights);
      const plan = buildScenarioPlan(resolvedScenario, normalizedPaymentId, config.delays);

      for (const step of plan) {
        const timer = setTimeout(() => {
          pendingTimers.delete(timer);
          Promise.resolve(deliver(step.payload)).catch((err) => {
            log.warn(
              JSON.stringify({
                level: "warn",
                msg: "processor_callback_unhandled_error",
                errorName: err?.name ?? "Error",
                paymentId: normalizedPaymentId
              })
            );
          });
        }, step.delayMs);
        pendingTimers.add(timer);
      }

      return res.status(202).json({ result: "accepted", paymentId: normalizedPaymentId });
    }
  );

  // Express 5 error handler (maps body-size limit errors cleanly without stack traces)
  app.use((err, _req, res, _next) => {
    if (err && (err.type === "entity.too.large" || err.status === 413)) {
      return sendError(res, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds 16 KB limit");
    }
    if (err && (err.type === "entity.parse.failed" || err.status === 400)) {
      return sendError(res, 400, "INVALID_JSON", "Malformed JSON request body");
    }
    log.error(JSON.stringify({ level: "error", msg: "unhandled_simulator_error", errorName: err?.name ?? "Error" }));
    return sendError(res, 500, "INTERNAL_ERROR", "An unexpected internal error occurred");
  });

  function close() {
    for (const timer of pendingTimers) {
      clearTimeout(timer);
    }
    pendingTimers.clear();
  }

  return { app, close, requestedPayments, pendingTimers };
}
