/**
 * The line link to one phone's shell daemon (harmony/daemon/miu_daemon.sh), after the HTTP upgrade.
 *
 *   phone -> host   HELLO <daemon-version> <pid>      once, first
 *   host  -> phone  CMD <id> <timeout-s> <base64-cmd>  one shell command (run with sh -c)
 *   phone -> host   CHUNK <id> <base64>                part of its output (stdout and stderr)
 *   phone -> host   END <id> <exit-code>               the command finished
 *   host  -> phone  PING                               keepalive; the phone answers ALIVE
 *   phone -> host   ALIVE <epoch>
 *
 * The daemon runs one command at a time, so commands are queued here.
 */
import { EventEmitter } from "node:events";

const PING_MS = 15_000;
const DEAD_MS = 60_000;
const MAX_OUTPUT = 32 * 1024 * 1024;

export class LinkClosed extends Error {
  constructor(message = "the phone's daemon disconnected") { super(message); this.code = "phone_offline"; }
}

export class Link extends EventEmitter {
  constructor(socket, head = Buffer.alloc(0)) {
    super();
    this.socket = socket;
    this.version = null;
    this.pid = null;
    this.closed = false;
    this.lastSeen = Date.now();
    this.connectedAt = Date.now();
    this.nextId = 1;
    this.current = null; // {id, parts, size, resolve, reject, timer}
    this.queue = Promise.resolve();
    this.buffer = "";
    socket.setNoDelay(true);
    socket.setKeepAlive(true, 30_000);
    socket.on("data", (d) => this.onData(d));
    socket.on("close", () => this.close());
    socket.on("error", () => this.close());
    this.pinger = setInterval(() => {
      if (Date.now() - this.lastSeen > DEAD_MS) return this.close("the phone's daemon stopped answering");
      this.write("PING");
    }, PING_MS);
    if (head.length) this.onData(head);
  }

  write(line) {
    if (!this.closed) this.socket.write(line + "\n");
  }

  onData(data) {
    this.lastSeen = Date.now();
    this.buffer += data.toString("latin1");
    let i;
    while ((i = this.buffer.indexOf("\n")) >= 0) {
      const line = this.buffer.slice(0, i).replace(/\r$/, "");
      this.buffer = this.buffer.slice(i + 1);
      this.onLine(line);
    }
    if (this.buffer.length > 1 << 20) this.close("the phone sent a line that is too long");
  }

  onLine(line) {
    const sp = line.indexOf(" ");
    const verb = sp < 0 ? line : line.slice(0, sp);
    const rest = sp < 0 ? "" : line.slice(sp + 1);
    if (verb === "HELLO") {
      const [version, pid] = rest.split(" ");
      this.version = version ?? null;
      this.pid = pid ?? null;
      this.emit("hello");
      return;
    }
    if (verb === "ALIVE") return;
    const c = this.current;
    if (verb === "CHUNK") {
      const [id, b64 = ""] = rest.split(" ");
      if (!c || String(c.id) !== id) return;
      c.parts.push(b64);
      c.size += b64.length;
      if (c.size > MAX_OUTPUT * 1.4) this.finish(c, new Error("the command's output is too large"));
      return;
    }
    if (verb === "END") {
      const [id, rc] = rest.split(" ");
      if (!c || String(c.id) !== id) return;
      const out = Buffer.from(c.parts.join(""), "base64");
      this.finish(c, null, { out, rc: rc === undefined || rc === "" ? null : Number(rc) });
    }
  }

  finish(c, error, value) {
    if (this.current !== c) return;
    this.current = null;
    clearTimeout(c.timer);
    if (error) c.reject(error); else c.resolve(value);
  }

  /**
   * Runs [cmd] with sh -c on the phone as the shell user. Resolves {out: Buffer, rc} once it ends.
   * [timeoutS] bounds it on the phone; the host waits a little longer for the answer to arrive.
   */
  exec(cmd, { timeoutS = 30 } = {}) {
    const run = () => new Promise((resolve, reject) => {
      if (this.closed) return reject(new LinkClosed());
      const id = this.nextId++;
      const c = { id, parts: [], size: 0, resolve, reject, timer: null };
      // Large outputs stream slowly over a far link; the phone bounds the command itself.
      c.timer = setTimeout(() => this.finish(c, Object.assign(new Error("the phone did not finish the command in time"), { code: "timeout" })),
        timeoutS * 1000 + 60_000);
      this.current = c;
      this.write(`CMD ${id} ${Math.max(1, Math.round(timeoutS))} ${Buffer.from(cmd, "utf8").toString("base64")}`);
    });
    const p = this.queue.then(run, run);
    this.queue = p.catch(() => {});
    return p;
  }

  close(reason) {
    if (this.closed) return;
    this.closed = true;
    clearInterval(this.pinger);
    try { this.socket.destroy(); } catch { /* gone */ }
    if (this.current) this.finish(this.current, new LinkClosed(reason ? `${reason}; the action may or may not have happened` : undefined));
    this.emit("close", reason);
  }
}
