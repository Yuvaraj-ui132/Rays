import { createHmac } from "node:crypto";

export const TOKEN_RE = /^[A-Za-z0-9_-]{43}$/;
export const PUBLIC_ID_RE = /^pl_[A-Za-z0-9_-]{43}$/;
export const ALLOWED_METHODS = new Set(["card", "upi", "netbanking"]);
export const ALLOWED_OUTCOMES = new Set(["approve", "decline", "timeout"]);

export function isValidToken(token) {
  return typeof token === "string" && TOKEN_RE.test(token);
}

export function isValidPublicId(publicId) {
  return typeof publicId === "string" && PUBLIC_ID_RE.test(publicId);
}

export function signInternalRequest(secret, timestampSeconds, requestId, rawBody) {
  return createHmac("sha256", secret)
    .update(`${timestampSeconds}.${requestId}.`, "utf8")
    .update(rawBody)
    .digest("hex");
}

export function sanitizeRedirectUrl(raw) {
  if (typeof raw !== "string" || !raw.trim()) return null;
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== "http:" && u.protocol !== "https:") return null;
    if (u.username || u.password) return null;
    return u.toString();
  } catch {
    return null;
  }
}
