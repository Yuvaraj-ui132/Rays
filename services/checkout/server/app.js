import fs from "node:fs";
import path from "node:path";
import express from "express";
import { rateLimit } from "express-rate-limit";
import helmet from "helmet";
import QRCode from "qrcode";
import {
  ALLOWED_METHODS,
  ALLOWED_OUTCOMES,
  isValidPublicId,
  isValidToken,
  sanitizeRedirectUrl
} from "./signing.js";
import { UpstreamError } from "./paymentsClient.js";

function mapSessionDto(data, { qrDataUrl, sandboxUrl } = {}) {
  return {
    status: data?.status || "open",
    amount: Number(data?.amount || 0),
    fee: Number(data?.fee || 0),
    total: Number(data?.total || 0),
    feePayer: data?.feePayer === "customer" ? "customer" : "merchant",
    currency: "INR",
    merchantDisplayName: typeof data?.merchantDisplayName === "string" ? data.merchantDisplayName : "Test Merchant",
    expiresAt: data?.expiresAt || null,
    allowedMethods: Array.isArray(data?.allowedMethods) ? data.allowedMethods : ["card", "upi", "netbanking"],
    clientReference: typeof data?.clientReference === "string" ? data.clientReference : null,
    paymentStatus: typeof data?.paymentStatus === "string" ? data.paymentStatus : null,
    failureReason: typeof data?.failureReason === "string" ? data.failureReason : null,
    successUrl: sanitizeRedirectUrl(data?.successUrl),
    cancelUrl: sanitizeRedirectUrl(data?.cancelUrl),
    ...(qrDataUrl ? { qrDataUrl } : {}),
    ...(sandboxUrl ? { sandboxUrl } : {})
  };
}

function mapLinkDto(data) {
  return {
    status: typeof data?.status === "string" ? data.status : "active",
    amount: Number(data?.amount || 0),
    fee: Number(data?.fee || 0),
    total: Number(data?.total || 0),
    feePayer: data?.feePayer === "customer" ? "customer" : "merchant",
    currency: "INR",
    description: typeof data?.description === "string" ? data.description : "",
    merchantDisplayName: typeof data?.merchantDisplayName === "string" ? data.merchantDisplayName : "Test Merchant",
    expiresAt: data?.expiresAt || null
  };
}

export function createApp({ config, paymentsClient, distDir, qrGenerator = QRCode.toString }) {
  const app = express();
  app.disable("x-powered-by");

  app.use(
    helmet({
      contentSecurityPolicy: {
        useDefaults: false,
        directives: {
          defaultSrc: ["'self'"],
          scriptSrc: ["'self'"],
          styleSrc: ["'self'"],
          imgSrc: ["'self'", "data:"],
          connectSrc: ["'self'"],
          frameAncestors: ["'none'"],
          baseUri: ["'self'"],
          formAction: ["'self'"],
          objectSrc: ["'none'"]
        }
      },
      crossOriginEmbedderPolicy: false
    })
  );

  const ipLimiter = rateLimit({
    windowMs: 60_000,
    limit: config.ipRateLimitPerMinute ?? 120,
    standardHeaders: "draft-7",
    legacyHeaders: false,
    message: { code: "RATE_LIMITED", message: "Too many requests" }
  });

  const tokenLimiter = rateLimit({
    windowMs: 60_000,
    limit: config.tokenRateLimitPerMinute ?? 60,
    standardHeaders: "draft-7",
    legacyHeaders: false,
    keyGenerator: (req) => {
      const tok = typeof req.query?.token === "string" ? req.query.token : req.body?.token;
      return isValidToken(tok) ? `tok:${tok}` : "tok:invalid";
    },
    message: { code: "RATE_LIMITED", message: "Too many requests for this checkout session" }
  });

  const statusTokenLimiter = rateLimit({
    windowMs: 60_000,
    limit: config.statusRateLimitPerMinute ?? Math.max(config.tokenRateLimitPerMinute ?? 60, 120),
    standardHeaders: "draft-7",
    legacyHeaders: false,
    keyGenerator: (req) => {
      const tok = typeof req.query?.token === "string" ? req.query.token : req.body?.token;
      return isValidToken(tok) ? `status:${tok}` : "status:invalid";
    },
    message: { code: "RATE_LIMITED", message: "Too many status requests for this checkout session" }
  });

  const linkLimiter = rateLimit({
    windowMs: 60_000,
    limit: config.linkRateLimitPerMinute ?? 60,
    standardHeaders: "draft-7",
    legacyHeaders: false,
    keyGenerator: (req) => {
      const pid = typeof req.query?.publicId === "string" ? req.query.publicId : req.body?.publicId;
      return isValidPublicId(pid) ? `link:${pid}` : "link:invalid";
    },
    message: { code: "RATE_LIMITED", message: "Too many requests for this payment link" }
  });

  const linkStartLimiter = rateLimit({
    windowMs: 60_000,
    limit: config.linkStartRateLimitPerMinute ?? 20,
    standardHeaders: "draft-7",
    legacyHeaders: false,
    keyGenerator: (req) => {
      const pid = typeof req.body?.publicId === "string" ? req.body.publicId : "";
      return isValidPublicId(pid) ? `linkstart:${pid}` : "linkstart:invalid";
    },
    message: { code: "RATE_LIMITED", message: "Too many payment attempts for this link" }
  });

  let activePolls = 0;
  const maxConcurrentPolls = config.maxConcurrentPolls ?? 50;

  app.get("/health", (_req, res) => {
    res.json({ status: "UP", service: "rays-checkout" });
  });

  app.use("/api", express.json({ limit: config.bodyLimit || "8kb" }), ipLimiter);

  app.get("/api/session", tokenLimiter, async (req, res, next) => {
    try {
      const token = typeof req.query.token === "string" ? req.query.token.trim() : "";
      if (!isValidToken(token)) {
        return res.status(404).json({ code: "NOT_FOUND", message: "Checkout session not found" });
      }
      const { data } = await paymentsClient.lookup(token);
      const sandboxUrl = `${config.publicBaseUrl}/c/${token}/sandbox`;
      const svg = await qrGenerator(sandboxUrl, {
        type: "svg",
        errorCorrectionLevel: "M",
        margin: 1,
        width: 220
      });
      const qrDataUrl = `data:image/svg+xml;base64,${Buffer.from(svg, "utf8").toString("base64")}`;
      res.set("Cache-Control", "no-store");
      res.json(mapSessionDto(data, { qrDataUrl, sandboxUrl }));
    } catch (err) {
      next(err);
    }
  });

  app.post("/api/pay", tokenLimiter, async (req, res, next) => {
    try {
      const body = req.body;
      if (!body || typeof body !== "object" || Array.isArray(body)) {
        return res.status(400).json({ code: "INVALID_REQUEST", message: "Request body must be a JSON object" });
      }
      const token = typeof body.token === "string" ? body.token.trim() : "";
      if (!isValidToken(token)) {
        return res.status(404).json({ code: "NOT_FOUND", message: "Checkout session not found" });
      }
      const method = typeof body.method === "string" ? body.method.trim() : "";
      const outcome = typeof body.outcome === "string" ? body.outcome.trim() : "";
      if (!ALLOWED_METHODS.has(method)) {
        return res.status(400).json({ code: "INVALID_REQUEST", message: "Invalid payment method" });
      }
      if (!ALLOWED_OUTCOMES.has(outcome)) {
        return res.status(400).json({ code: "INVALID_REQUEST", message: "Invalid sandbox outcome" });
      }
      const { status, data } = await paymentsClient.pay({ token, method, outcome });
      res.set("Cache-Control", "no-store");
      res.status(status).json({
        status: data?.status || "processing",
        paymentStatus: data?.paymentStatus || "created",
        replayed: Boolean(data?.replayed)
      });
    } catch (err) {
      next(err);
    }
  });

  app.get("/api/status", statusTokenLimiter, async (req, res, next) => {
    const token = typeof req.query.token === "string" ? req.query.token.trim() : "";
    if (!isValidToken(token)) {
      return res.status(404).json({ code: "NOT_FOUND", message: "Checkout session not found" });
    }
    if (activePolls >= maxConcurrentPolls) {
      return res.status(429).json({ code: "RATE_LIMITED", message: "Too many concurrent status polls" });
    }
    activePolls++;
    try {
      const { data } = await paymentsClient.status(token);
      res.set("Cache-Control", "no-store");
      res.json({
        status: data?.status || "open",
        paymentStatus: typeof data?.paymentStatus === "string" ? data.paymentStatus : null,
        failureReason: typeof data?.failureReason === "string" ? data.failureReason : null,
        amount: Number(data?.amount || 0),
        fee: Number(data?.fee || 0),
        total: Number(data?.total || 0),
        feePayer: data?.feePayer === "customer" ? "customer" : "merchant",
        currency: "INR",
        expiresAt: data?.expiresAt || null,
        successUrl: sanitizeRedirectUrl(data?.successUrl),
        cancelUrl: sanitizeRedirectUrl(data?.cancelUrl)
      });
    } catch (err) {
      next(err);
    } finally {
      activePolls--;
    }
  });

  if (distDir) {
    app.use("/assets", express.static(path.join(distDir, "assets"), { fallthrough: false }));
  }

  function serveSpa(req, res) {
    const token = req.params.token;
    if (!isValidToken(token)) {
      return res.status(404).json({ code: "NOT_FOUND", message: "Checkout session not found" });
    }
    const indexPath = distDir ? path.join(distDir, "index.html") : null;
    if (!indexPath || !fs.existsSync(indexPath)) {
      return res.status(200).type("html").send("<!doctype html><html><body>Checkout UI not built</body></html>");
    }
    res.set("Cache-Control", "no-store");
    return res.sendFile(indexPath);
  }

  app.get("/api/link", linkLimiter, async (req, res, next) => {
    try {
      const publicId = typeof req.query.publicId === "string" ? req.query.publicId.trim() : "";
      if (!isValidPublicId(publicId)) {
        return res.status(404).json({ code: "NOT_FOUND", message: "Payment link not found" });
      }
      const { data } = await paymentsClient.lookupLink(publicId);
      res.set("Cache-Control", "no-store");
      res.json(mapLinkDto(data));
    } catch (err) {
      next(err);
    }
  });

  app.post("/api/link/start", linkStartLimiter, async (req, res, next) => {
    try {
      const body = req.body;
      if (!body || typeof body !== "object" || Array.isArray(body)) {
        return res.status(400).json({ code: "INVALID_REQUEST", message: "Request body must be a JSON object" });
      }
      const publicId = typeof body.publicId === "string" ? body.publicId.trim() : "";
      if (!isValidPublicId(publicId)) {
        return res.status(404).json({ code: "NOT_FOUND", message: "Payment link not found" });
      }
      const { data } = await paymentsClient.startLink(publicId);
      const token = typeof data?.token === "string" ? data.token.trim() : "";
      if (!isValidToken(token)) {
        return res.status(502).json({ code: "BAD_GATEWAY", message: "Payment service returned an invalid checkout session" });
      }
      res.set("Cache-Control", "no-store");
      res.status(201).json({ redirectPath: `/c/${token}` });
    } catch (err) {
      next(err);
    }
  });

  app.get("/c/:token", ipLimiter, serveSpa);
  app.get("/c/:token/sandbox", ipLimiter, serveSpa);

  app.get("/p/:publicId", ipLimiter, (req, res) => {
    if (!isValidPublicId(req.params.publicId)) {
      return res.status(404).json({ code: "NOT_FOUND", message: "Payment link not found" });
    }
    const indexPath = distDir ? path.join(distDir, "index.html") : null;
    if (!indexPath || !fs.existsSync(indexPath)) {
      return res.status(200).type("html").send("<!doctype html><html><body>Checkout UI not built</body></html>");
    }
    res.set("Cache-Control", "no-store");
    return res.sendFile(indexPath);
  });

  app.use((_req, res) => {
    res.status(404).json({ code: "NOT_FOUND", message: "Not found" });
  });

  // eslint-disable-next-line no-unused-vars
  app.use((err, _req, res, _next) => {
    if (err?.type === "entity.too.large") {
      return res.status(413).json({ code: "PAYLOAD_TOO_LARGE", message: "Request body too large" });
    }
    if (err instanceof SyntaxError && err.status === 400) {
      return res.status(400).json({ code: "INVALID_JSON", message: "Malformed JSON request body" });
    }
    if (err instanceof UpstreamError) {
      return res.status(err.status).json({ code: err.code, message: err.message });
    }
    res.status(500).json({ code: "INTERNAL_ERROR", message: "Internal server error" });
  });

  return app;
}
