import { createHmac, timingSafeEqual } from "node:crypto";

const CANDIDATE_PAN = /(?<![\p{L}\p{N}])\d(?:[ -]?\d){12,18}(?![\p{L}\p{N}])/gu;
export const CANONICAL_UUID =
  /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

export function computeHmacHex(secret, timestamp, identifier, rawBodyBuffer) {
  const mac = createHmac("sha256", secret);
  mac.update(`${timestamp}.${identifier}.`, "utf8");
  mac.update(rawBodyBuffer);
  return mac.digest("hex");
}

export function verifyHmacSignature(secret, timestamp, identifier, rawBodyBuffer, presentedHex) {
  if (
    typeof timestamp !== "string" ||
    typeof identifier !== "string" ||
    typeof presentedHex !== "string" ||
    !Buffer.isBuffer(rawBodyBuffer)
  ) {
    return false;
  }
  const trimmed = presentedHex.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(trimmed)) {
    return false;
  }
  const expectedBuf = Buffer.from(computeHmacHex(secret, timestamp.trim(), identifier.trim(), rawBodyBuffer), "hex");
  const presentedBuf = Buffer.from(trimmed, "hex");
  if (expectedBuf.length !== presentedBuf.length) {
    return false;
  }
  return timingSafeEqual(expectedBuf, presentedBuf);
}

export function isTimestampFresh(timestampHeader, maxSkewSeconds = 300, nowMs = Date.now()) {
  if (typeof timestampHeader !== "string" || !/^\d+$/.test(timestampHeader.trim())) {
    return false;
  }
  const tsSeconds = Number(timestampHeader.trim());
  if (!Number.isSafeInteger(tsSeconds)) {
    return false;
  }
  const nowSeconds = Math.floor(nowMs / 1000);
  return Math.abs(nowSeconds - tsSeconds) <= maxSkewSeconds;
}

export function passesLuhn(digits) {
  let sum = 0;
  let dbl = false;
  for (let i = digits.length - 1; i >= 0; i--) {
    let d = digits.charCodeAt(i) - 48;
    if (dbl) {
      d *= 2;
      if (d > 9) d -= 9;
    }
    sum += d;
    dbl = !dbl;
  }
  return sum % 10 === 0;
}

export function containsCardData(value) {
  if (typeof value === "string") {
    if (value.length < 13) return false;
    CANDIDATE_PAN.lastIndex = 0;
    let match;
    while ((match = CANDIDATE_PAN.exec(value)) !== null) {
      const digits = match[0].replace(/[ -]/g, "");
      if (digits.length >= 13 && digits.length <= 19 && passesLuhn(digits)) {
        return true;
      }
    }
    return false;
  }
  if (Array.isArray(value)) {
    return value.some(containsCardData);
  }
  if (value && typeof value === "object") {
    return Object.values(value).some(containsCardData);
  }
  return false;
}
