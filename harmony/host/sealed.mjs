/**
 * End-to-end sealed bodies, the same format as the Android app's Sealed.kt and the SDKs:
 * `e1.` + base64url(nonce ‖ AES-256-GCM(key, nonce, aad, plain)), key = HMAC-SHA256(token, label).
 * A request's plain text is sending time (8 bytes, ms) ‖ packing ‖ body, with no aad; an answer's is
 * packing ‖ body with the request's nonce as aad. Packing 1 means the body is raw-deflated.
 */
import crypto from "node:crypto";
import zlib from "node:zlib";

const PREFIX = "e1.";
const LABEL = "miu-bridge e2e v1";
const NONCE = 12;
const TAG = 16;
const WINDOW_MS = 5 * 60_000;
const MAX_BODY = 4 * 1024 * 1024;

export class Stale extends Error {}

export const isSealed = (raw) => typeof raw === "string" && raw.startsWith(PREFIX) && raw.length > PREFIX.length;

const keyOf = (token) => crypto.createHmac("sha256", Buffer.from(token, "utf8")).update(LABEL).digest();

/** Nonces seen lately, per token, so a replayed request is refused. */
const seen = new Map();

/** {body, nonce} when [raw] was sealed with [token]'s key; null otherwise. Throws Stale for a replay. */
export function open(token, raw, now = Date.now()) {
  let packed;
  try { packed = Buffer.from(raw.slice(PREFIX.length), "base64url"); } catch { return null; }
  if (packed.length < NONCE + TAG + 9) return null;
  const nonce = packed.subarray(0, NONCE);
  const tag = packed.subarray(packed.length - TAG);
  let plain;
  try {
    const d = crypto.createDecipheriv("aes-256-gcm", keyOf(token), nonce);
    d.setAuthTag(tag);
    plain = Buffer.concat([d.update(packed.subarray(NONCE, packed.length - TAG)), d.final()]);
  } catch { return null; }
  const sentAt = Number(plain.readBigInt64BE(0));
  const mark = `${token.slice(0, 8)}:${nonce.toString("base64")}`;
  for (const [k, t] of seen) if (now - t > WINDOW_MS) seen.delete(k);
  if (Math.abs(now - sentAt) > WINDOW_MS || seen.has(mark)) throw new Stale();
  seen.set(mark, now);
  return { body: unpack(plain.subarray(8)).toString("utf8"), nonce: Buffer.from(nonce) };
}

export function seal(token, body, requestNonce) {
  const nonce = crypto.randomBytes(NONCE);
  const c = crypto.createCipheriv("aes-256-gcm", keyOf(token), nonce);
  c.setAAD(requestNonce);
  const sealed = Buffer.concat([c.update(pack(Buffer.from(body, "utf8"))), c.final(), c.getAuthTag()]);
  return PREFIX + Buffer.concat([nonce, sealed]).toString("base64url");
}

function pack(body) {
  if (body.length < 1024) return Buffer.concat([Buffer.from([0]), body]);
  return Buffer.concat([Buffer.from([1]), zlib.deflateRawSync(body, { level: 1 })]);
}

function unpack(plain) {
  if (plain[0] === 0) return plain.subarray(1);
  return zlib.inflateRawSync(plain.subarray(1), { maxOutputLength: MAX_BODY });
}
