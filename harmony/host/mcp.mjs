/**
 * MCP over Streamable HTTP (JSON answers, no SSE) for one HarmonyOS phone, the same as the Android
 * app's server/McpServer.kt: bearer token or a sealed body, one tool call at a time, `request_id`
 * replays, and the error code both in the text and in structuredContent.
 */
import crypto from "node:crypto";
import * as Sealed from "./sealed.mjs";
import { ToolError } from "./tools.mjs";
import * as Script from "./script.mjs";

const PROTOCOL_VERSION = "2025-06-18";
const REMEMBER_MS = 10 * 60_000;
const REMEMBERED = 64;

const same = (a, b) => {
  const x = Buffer.from(a), y = Buffer.from(b);
  return x.length === y.length && crypto.timingSafeEqual(x, y);
};

export class McpHandler {
  /** [tools] is a PhoneTools; [token]() the phone's current access token. */
  constructor({ tools, token, version, log = () => {} }) {
    this.tools = tools;
    this.token = token;
    this.version = version;
    this.log = log;
    this.lock = Promise.resolve();
    this.answered = new Map();
  }

  specs() { return { ...this.tools.specs(), [Script.TOOL]: Script.SPEC }; }

  /** One request: {method, authorization, body: string} -> {status, body: string|null, ms}. */
  async handle(method, authorization, raw) {
    const start = Date.now();
    let reply;
    if (Sealed.isSealed(raw)) reply = await this.sealed(method, raw);
    else if (!this.authorized(authorization)) reply = { status: 401, body: JSON.stringify({ error: "unauthorized" }) };
    else reply = await this.answer(method, raw);
    return { ...reply, ms: Date.now() - start };
  }

  authorized(header) {
    const given = String(header ?? "").replace(/^Bearer /, "").trim();
    const want = this.token();
    return Boolean(given && want && same(given, want));
  }

  async sealed(method, raw) {
    const token = this.token();
    let request;
    try {
      request = token ? Sealed.open(token, raw) : null;
    } catch (e) {
      if (e instanceof Sealed.Stale) {
        return { status: 400, body: JSON.stringify({ error: "this request was sent too long ago or was already received; check that the clock is right on both ends", code: "stale_request" }) };
      }
      throw e;
    }
    if (!request) return { status: 401, body: JSON.stringify({ error: "unauthorized" }) };
    const reply = await this.answer(method, request.body);
    return { status: reply.status, body: reply.body === null ? null : Sealed.seal(token, reply.body, request.nonce) };
  }

  async answer(method, raw) {
    if (method === "DELETE") return { status: 200, body: null };
    if (method !== "POST") return { status: 405, body: null };
    let body;
    try { body = JSON.parse(raw); } catch { return { status: 400, body: JSON.stringify(rpcError(null, -32700, "parse error")) }; }
    if (!body || typeof body !== "object" || !("id" in body)) return { status: 202, body: null };
    const { id } = body;
    const params = body.params ?? {};
    let reply;
    switch (body.method) {
      case "initialize":
        reply = rpcResult(id, {
          protocolVersion: params.protocolVersion || PROTOCOL_VERSION,
          capabilities: { tools: {} },
          serverInfo: { name: "miu-bridge", version: this.version },
          instructions: this.tools.guide() + Script.GUIDE,
        });
        break;
      case "ping": reply = rpcResult(id, {}); break;
      case "tools/list":
        reply = rpcResult(id, { tools: Object.entries(this.specs()).map(([name, spec]) => toolJson(name, spec)) });
        break;
      case "tools/call": reply = rpcResult(id, await this.callTool(params)); break;
      default: reply = rpcError(id, -32601, "method not found");
    }
    return { status: 200, body: JSON.stringify(reply) };
  }

  async callTool(params) {
    const name = String(params.name ?? "");
    const spec = this.specs()[name];
    if (!spec) return toolError(`unknown tool: ${name}`, "unknown_tool");
    const args = { ...(params.arguments ?? {}) };
    const rid = typeof args.request_id === "string" && args.request_id && args.request_id.length <= 100 ? `${name}:${args.request_id}` : null;
    delete args.request_id;
    const missing = Object.keys(spec.required ?? {}).find((k) => !(k in args));
    if (missing) return toolError(`missing argument: ${missing}`, "bad_request");
    const asked = Date.now();
    // One call at a time: the phone has one screen and its daemon runs one command at a time.
    const run = async () => {
      const now = Date.now();
      const old = rid ? this.answered.get(rid) : null;
      if (old && now - old.at < REMEMBER_MS) return { ...old.answer, _meta: { replayed: true } };
      const answer = await this.run(name, spec, args);
      if (rid) {
        this.answered.set(rid, { at: now, answer });
        if (this.answered.size > REMEMBERED) this.answered.delete(this.answered.keys().next().value);
      }
      return { ...answer, _meta: { timing: { queued_ms: now - asked, tool_ms: Date.now() - now } } };
    };
    const p = this.lock.then(run, run);
    this.lock = p.catch(() => {});
    return p;
  }

  async run(name, spec, args) {
    const timeoutMs = spec.timeoutMs ?? 20_000;
    let timer;
    const timeout = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new ToolError(`timed out after ${timeoutMs} ms; the action may or may not have happened, take a phone_snapshot before retrying`, "timeout")), timeoutMs);
    });
    try {
      const result = await Promise.race([name === Script.TOOL ? this.script(args) : this.tools.invoke(name, args), timeout]);
      this.log(`tool ${name} ok`);
      return okResult(result);
    } catch (e) {
      const code = e.code ?? (e instanceof ToolError ? "failed" : "internal");
      this.log(`tool ${name} error ${code}${code === "internal" ? `: ${e.stack ?? e}` : ""}`);
      return toolError(code === "internal" ? "internal error" : e.message, code);
    } finally {
      clearTimeout(timer);
    }
  }

  async script(args) {
    const r = await Script.runScript(String(args.code ?? ""), (n, a) => {
      if (!this.tools.specs()[n]) return Promise.reject(new ToolError(`${n} cannot be called from a script`, "failed"));
      return this.tools.invoke(n, a);
    });
    if (r.error) {
      const e = new ToolError(`${r.error} (after ${r.calls} successful tool calls)` + (r.output ? `\nprinted before it stopped:\n${r.output}` : ""), r.code ?? "script_error");
      throw e;
    }
    return { payload: { output: r.output, calls: r.calls }, images: r.images };
  }
}

function okResult(result) {
  const content = [{ type: "text", text: JSON.stringify(result.payload) }];
  for (const img of result.images ?? []) content.push({ type: "image", mimeType: "image/jpeg", data: img.toString("base64") });
  return { content };
}

function toolJson(name, spec) {
  const properties = {};
  for (const [k, p] of Object.entries({ ...(spec.required ?? {}), ...(spec.optional ?? {}) })) properties[k] = { type: p.type, description: p.description };
  return { name, description: spec.description, inputSchema: { type: "object", properties, required: Object.keys(spec.required ?? {}) } };
}

const toolError = (message, code) => ({ isError: true, content: [{ type: "text", text: `${message} [code: ${code}]` }], structuredContent: { code, message } });
const rpcResult = (id, result) => ({ jsonrpc: "2.0", id, result });
const rpcError = (id, code, message) => ({ jsonrpc: "2.0", id: id ?? null, error: { code, message } });
