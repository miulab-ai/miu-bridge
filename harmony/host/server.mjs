/**
 * Miu Bridge for HarmonyOS phones, on the relay's server.
 *
 * A HarmonyOS phone cannot keep a process of its own alive: an app is frozen seconds after it leaves the
 * screen. What lives on is a shell daemon the app starts through the phone's own debugging service
 * (harmony/daemon/miu_daemon.sh), and all it can do is run commands over one TLS connection made with
 * openssl. So the phone tools run here: this process holds each phone's daemon link, turns MCP tool
 * calls into uitest/aa/bm commands on it, and, to agents, looks like any other phone on the relay: it
 * registers with the relay and keeps the relay's phone WebSocket open while the daemon is connected.
 *
 *   POST /hm/api/phones               {name, hardware}  -> {deviceId, mcpUrl, linkKey, token}   (the app pairs)
 *   GET  /hm/api/phones/<id>          X-Link-Key        -> {online, daemon, since, blocked}
 *   POST /hm/api/phones/<id>/token    X-Link-Key        -> {token}       a new access token, the old one stops working
 *   PUT  /hm/api/phones/<id>/blocked  X-Link-Key, {blocked: [bundle]}   apps closed to agents
 *   GET  /hm/link  Upgrade: miu-line, X-Phone-Id, X-Link-Key           the daemon's link (see link.mjs)
 *
 * It listens on 127.0.0.1 behind Caddy, which proxies the upgraded link as a plain byte stream. For
 * development DEV_TLS_PORT also serves everything over TLS directly (DEV_TLS_CERT, DEV_TLS_KEY).
 */
import http from "node:http";
import https from "node:https";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { DatabaseSync } from "node:sqlite";
import WebSocket from "ws";
import { Link } from "./link.mjs";
import { PhoneTools } from "./tools.mjs";
import { McpHandler } from "./mcp.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const VERSION = JSON.parse(fs.readFileSync(path.join(HERE, "package.json"), "utf8")).version ?? "0.1.0";
const PORT = Number(process.env.PORT ?? 8789);
const DATA_DIR = process.env.DATA_DIR ?? HERE;
/** The relay this registers phones with, on the same machine. */
const RELAY_URL = (process.env.RELAY_URL ?? "http://127.0.0.1:8787").replace(/\/$/, "");
/** The relay's public address, which MCP URLs are given under; by default the address the app used. */
const PUBLIC_ORIGIN = process.env.PUBLIC_ORIGIN ?? "";
/** The daemon version the app's copy should match; reported in status so the app knows to restart an old one. */
const DAEMON_VERSION = process.env.DAEMON_VERSION ?? "";

const HARDWARE_ID = /^[A-Za-z0-9_-]{32,64}$/;
const DEVICE_ID = /^[A-Za-z0-9_-]{22,64}$/;
const REGISTERS_PER_MINUTE = 10;

fs.mkdirSync(DATA_DIR, { recursive: true, mode: 0o700 });
const db = new DatabaseSync(path.join(DATA_DIR, "harmony.db"));
db.exec(`
  PRAGMA journal_mode = WAL;
  CREATE TABLE IF NOT EXISTS phones (
    id TEXT PRIMARY KEY,          -- the relay's device id
    device_key TEXT NOT NULL,     -- what this process attaches to the relay with
    link_key_hash TEXT NOT NULL,  -- sha256 of the key the phone's daemon and app use here
    token TEXT NOT NULL,          -- the agents' access token; kept whole because sealed requests are keyed by it
    name TEXT NOT NULL,
    blocked TEXT NOT NULL DEFAULT '[]',
    created_at INTEGER NOT NULL,
    last_link_at INTEGER
  );
`);

const log = (...a) => console.log(new Date().toISOString(), ...a);
const sha256 = (s) => crypto.createHash("sha256").update(s).digest("hex");
const randomB64 = (n) => crypto.randomBytes(n).toString("base64url");
const newToken = () => "pb_" + randomB64(32);
const same = (a, b) => a.length === b.length && crypto.timingSafeEqual(Buffer.from(a), Buffer.from(b));
const addressOf = (req) => String(req.headers["x-forwarded-for"] ?? "").split(",").pop().trim() || req.socket.remoteAddress || "unknown";

class HttpError extends Error { constructor(status, code, message) { super(message); this.status = status; this.code = code; } }

const row = (id) => db.prepare("SELECT * FROM phones WHERE id = ?").get(id);

function checkKey(req, id) {
  if (!DEVICE_ID.test(id ?? "")) throw new HttpError(404, "unknown_device", "unknown phone");
  const r = row(id);
  if (!r) throw new HttpError(404, "unknown_device", "unknown phone");
  const key = String(req.headers["x-link-key"] ?? "");
  if (!key || !same(sha256(key), r.link_key_hash)) throw new HttpError(403, "key_mismatch", "link key mismatch");
  return r;
}

// ---- connected phones ----

/** id -> {link, tools, mcp, ws, since} for phones whose daemon is connected. */
const live = new Map();

function attachLink(id, link) {
  const r = row(id);
  const old = live.get(id);
  if (old) { old.closing = true; old.link.close("replaced by a newer connection"); old.ws?.close(1000); clearTimeout(old.retry); }
  const phone = { id, link, since: Date.now(), ws: null, retry: null, backoff: 1000, closing: false };
  phone.tools = old?.tools ?? new PhoneTools({ getLink: () => phone.link, version: VERSION, blocked: () => JSON.parse(row(id)?.blocked ?? "[]") });
  phone.tools.getLink = () => phone.link;
  phone.mcp = old?.mcp ?? new McpHandler({ tools: phone.tools, token: () => row(id)?.token ?? "", version: VERSION, log: (m) => log(id.slice(0, 6), m) });
  live.set(id, phone);
  db.prepare("UPDATE phones SET last_link_at = ? WHERE id = ?").run(Date.now(), id);
  log(id.slice(0, 6), `daemon linked (${r.name})`);
  link.on("hello", () => log(id.slice(0, 6), `daemon ${link.version} pid ${link.pid}`));
  link.on("close", (reason) => {
    log(id.slice(0, 6), `daemon gone${reason ? `: ${reason}` : ""}`);
    if (live.get(id) !== phone) return;
    phone.closing = true;
    clearTimeout(phone.retry);
    phone.ws?.close(1000);
    live.delete(id);
  });
  connectRelay(phone);
}

/** Keeps the relay's phone socket open while the daemon is linked: agents reach this phone through it. */
function connectRelay(phone) {
  if (phone.closing) return;
  const r = row(phone.id);
  if (!r) return;
  const url = RELAY_URL.replace(/^http/, "ws") + `/d/${phone.id}/connect?k=30`;
  const ws = new WebSocket(url, { headers: { "X-Device-Key": r.device_key }, maxPayload: 8 << 20 });
  phone.ws = ws;
  ws.on("open", () => { phone.backoff = 1000; log(phone.id.slice(0, 6), "on the relay"); });
  ws.on("message", async (data, binary) => {
    if (binary) return;
    const text = data.toString("utf8");
    if (text === "k" || text === "pong") return;
    let req;
    try { req = JSON.parse(text); } catch { return; }
    if (!req?.id) return;
    let reply;
    try {
      reply = await phone.mcp.handle(req.method, req.authorization, req.body ?? "");
    } catch (e) {
      log(phone.id.slice(0, 6), "request failed", e);
      reply = { status: 500, body: JSON.stringify({ error: "internal error" }), ms: 0 };
    }
    if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ id: req.id, status: reply.status, body: reply.body, ms: reply.ms }));
  });
  ws.on("unexpected-response", (_req, res) => {
    log(phone.id.slice(0, 6), `relay refused: ${res.statusCode}`);
    if (res.statusCode === 403 || res.statusCode === 404) phone.closing = true; // re-registered elsewhere, or removed
  });
  ws.on("error", () => {});
  ws.on("close", (code) => {
    if (phone.ws !== ws) return;
    phone.ws = null;
    if (code === 4001 || code === 4000) phone.closing = phone.closing || code === 4001;
    if (phone.closing || live.get(phone.id) !== phone) return;
    phone.retry = setTimeout(() => connectRelay(phone), phone.backoff);
    phone.backoff = Math.min(phone.backoff * 2, 30_000);
  });
}

// ---- HTTP ----

function send(res, status, body) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" });
  res.end(JSON.stringify(body));
}

function readBody(req, limit = 16 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (c) => { size += c.length; if (size > limit) { reject(new HttpError(413, "too_large", "request too large")); req.destroy(); } else chunks.push(c); });
    req.on("end", () => { try { resolve(chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {}); } catch { reject(new HttpError(400, "bad_request", "Bad request")); } });
    req.on("error", reject);
  });
}

const registers = new Map();

async function register(req, res) {
  const body = await readBody(req);
  const hardware = String(body?.hardware ?? "");
  if (!HARDWARE_ID.test(hardware)) throw new HttpError(400, "bad_request", "Bad request");
  const ip = addressOf(req);
  const now = Date.now();
  const recent = (registers.get(ip) ?? []).filter((t) => now - t < 60_000);
  if (recent.length >= REGISTERS_PER_MINUTE) throw new HttpError(429, "rate_limited", "Too many requests");
  registers.set(ip, [...recent, now]);
  const name = String(body.name ?? "").trim().slice(0, 60) || "HarmonyOS phone";
  const origin = PUBLIC_ORIGIN ? new URL(PUBLIC_ORIGIN) : null;
  const pubProto = origin ? origin.protocol.replace(":", "") : String(req.headers["x-forwarded-proto"] ?? "http").split(",")[0].trim();
  const pubHost = origin ? origin.host : String(req.headers["x-forwarded-host"] ?? req.headers.host ?? "localhost").split(",")[0].trim();
  const pubOrigin = `${pubProto}://${pubHost}`;
  // Node's fetch ignores the forbidden Host header and sends RELAY_URL's authority (127.0.0.1:8787),
  // so rewrite the returned MCP URL onto the public origin the app reached us on.
  const answer = await fetch(`${RELAY_URL}/api/phones`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Forwarded-For": ip,
      "X-Forwarded-Proto": pubProto,
      "X-Forwarded-Host": pubHost,
    },
    // Its own hardware space, so a phone's Android and HarmonyOS registrations never collide.
    body: JSON.stringify({ name, hardware: sha256(`harmony:${hardware}`).slice(0, 48) }),
    signal: AbortSignal.timeout(15_000),
  });
  const reg = await answer.json().catch(() => ({}));
  if (!answer.ok || !reg.deviceId) throw new HttpError(answer.status === 429 ? 429 : 502, reg.code ?? "relay_failed", reg.error ?? "the relay did not register the phone");
  const mcpUrl = reg.mcpUrl ? `${pubOrigin}${new URL(reg.mcpUrl).pathname}` : `${pubOrigin}/d/${reg.deviceId}/mcp`;
  const linkKey = randomB64(32);
  const token = newToken();
  db.prepare(`INSERT INTO phones (id, device_key, link_key_hash, token, name, created_at) VALUES (?, ?, ?, ?, ?, ?)
    ON CONFLICT(id) DO UPDATE SET device_key = excluded.device_key, link_key_hash = excluded.link_key_hash, token = excluded.token, name = excluded.name`)
    .run(reg.deviceId, reg.deviceKey, sha256(linkKey), token, name, now);
  // Registering again gave the relay a new device key: whatever was attached with the old one is stale.
  const was = live.get(reg.deviceId);
  if (was) was.link.close("the phone was paired again");
  log(reg.deviceId.slice(0, 6), `paired (${name})`);
  send(res, 200, { deviceId: reg.deviceId, mcpUrl, linkKey, token });
}

async function handle(req, res) {
  const url = new URL(req.url, "http://host");
  const p = url.pathname;
  if (req.method === "POST" && p === "/hm/api/phones") return register(req, res);
  const m = p.match(/^\/hm\/api\/phones\/([^/]+)(\/token|\/blocked)?$/);
  if (m) {
    const r = checkKey(req, m[1]);
    if (!m[2] && req.method === "GET") {
      const phone = live.get(r.id);
      return send(res, 200, {
        online: Boolean(phone && !phone.link.closed),
        relay: Boolean(phone?.ws && phone.ws.readyState === WebSocket.OPEN),
        daemon: phone?.link.version ?? null,
        wantDaemon: DAEMON_VERSION || null,
        since: phone?.since ?? null,
        lastLinkAt: r.last_link_at,
        blocked: JSON.parse(r.blocked),
        handedOff: phone?.tools.handedOff?.package ?? null,
      });
    }
    if (m[2] === "/token" && req.method === "POST") {
      const token = newToken();
      db.prepare("UPDATE phones SET token = ? WHERE id = ?").run(token, r.id);
      return send(res, 200, { token });
    }
    if (m[2] === "/blocked" && req.method === "PUT") {
      const body = await readBody(req, 64 * 1024);
      const list = Array.isArray(body.blocked) ? body.blocked.filter((b) => typeof b === "string" && /^[A-Za-z0-9_.]{1,200}$/.test(b)).slice(0, 500) : null;
      if (!list) throw new HttpError(400, "bad_request", "blocked is a list of bundle names");
      db.prepare("UPDATE phones SET blocked = ? WHERE id = ?").run(JSON.stringify(list), r.id);
      return send(res, 200, { blocked: list });
    }
  }
  if (p === "/hm/" || p === "/hm") return send(res, 200, { service: "miu-bridge-harmony", version: VERSION });
  send(res, 404, { error: "not found" });
}

function onRequest(req, res) {
  handle(req, res).catch((e) => {
    if (res.headersSent) return res.end();
    if (e instanceof HttpError) return send(res, e.status, { error: e.message, code: e.code });
    log("error", e);
    send(res, 500, { error: "Internal error", code: "internal" });
  });
}

function onUpgrade(req, socket, head) {
  const refuse = (status, text) => { socket.end(`HTTP/1.1 ${status} ${text}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`); };
  const url = new URL(req.url, "http://host");
  if (url.pathname !== "/hm/link" || String(req.headers.upgrade ?? "").toLowerCase() !== "miu-line") return refuse(404, "Not Found");
  const id = String(req.headers["x-phone-id"] ?? "");
  try { checkKey(req, id); } catch (e) { log(`link refused: ${e.code}`); return refuse(e.status ?? 403, "Forbidden"); }
  socket.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: miu-line\r\nConnection: Upgrade\r\n\r\n");
  attachLink(id, new Link(socket, head));
}

const server = http.createServer(onRequest);
server.on("upgrade", onUpgrade);
server.listen(PORT, process.env.LISTEN ?? "127.0.0.1", () => log(`miu-bridge-harmony ${VERSION} on ${process.env.LISTEN ?? "127.0.0.1"}:${PORT}, relay ${RELAY_URL}, data in ${DATA_DIR}`));

if (process.env.DEV_TLS_PORT) {
  const tls = https.createServer({ cert: fs.readFileSync(process.env.DEV_TLS_CERT), key: fs.readFileSync(process.env.DEV_TLS_KEY) }, onRequest);
  tls.on("upgrade", onUpgrade);
  tls.listen(Number(process.env.DEV_TLS_PORT), process.env.LISTEN ?? "127.0.0.1", () => log(`dev TLS on :${process.env.DEV_TLS_PORT}`));
}

for (const sig of ["SIGTERM", "SIGINT"]) process.on(sig, () => { for (const p of live.values()) { p.closing = true; p.ws?.close(1001); } process.exit(0); });
