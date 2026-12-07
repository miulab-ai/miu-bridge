// Minimal TLS rendezvous relay for the HarmonyOS shell daemon.
//
// One TLS connection carries both directions ("BIDI"): the phone reads commands
// from it and writes results back on the same socket.  This matters because on
// the phone's network a *new* TLS connection takes 8-12 s, while data on an
// established one is immediate.
//
//   BIDI <token>            phone -> relay, first line
//   CMD <id> <b64>          relay -> phone
//   PING                    relay -> phone (keepalive)
//   OUT <id> <b64>          phone -> relay -> controller
//   ALIVE <epoch>           phone -> relay (heartbeat)
//   CTRL <token>            controller -> relay, first line
//   READY / SENT / QUEUED / NOAGENT   relay -> controller
//   EVENT agent-online|agent-offline  relay -> controller
//
// Commands sent while no agent is connected are queued for a short while and
// flushed when one connects, so a reconnect does not lose a request.
//
// Env: PORT (default 9443), RELAY_TOKEN, TLS_CERT/TLS_KEY (default ./cert.pem,
// ./key.pem).  Run it behind a public TCP proxy (Railway tcp-proxy, a VPS, ...).
//
//   node tls_relay.js
//   python3 relay_client.py --host <host> --port <port> --token <token> --cmd 'id'
const tls = require('tls');
const fs = require('fs');
const path = require('path');

const PORT = Number(process.env.PORT || 9443);
const TOKEN = process.env.RELAY_TOKEN || 'dev-token';
// Point these at a self-signed cert/key (openssl req -x509 ...).  The phone's
// s_client does not verify the certificate, so a self-signed one is enough.
const CERT = fs.readFileSync(process.env.TLS_CERT || path.join(__dirname, 'cert.pem'));
const KEY = fs.readFileSync(process.env.TLS_KEY || path.join(__dirname, 'key.pem'));
const AGENT_STALE_MS = 75 * 1000;
const QUEUE_TTL_MS = 120 * 1000;
const MAX_QUEUE = 50;

const agents = new Map(); // socket -> { lastSeen }
const ctrls = new Set();
const pending = []; // { line, ts }
const log = (...a) => console.log(new Date().toISOString(), ...a);

function ctrl(line) {
  for (const c of ctrls) {
    try { c.write(line + '\n'); } catch (_) {}
  }
}

function agentSend(line) {
  let n = 0;
  for (const s of agents.keys()) {
    try { s.write(line + '\n'); n++; } catch (_) {}
  }
  return n;
}

const server = tls.createServer({ cert: CERT, key: KEY }, (sock) => {
  let role = null;
  let buf = '';
  sock.setEncoding('utf8');
  sock.setNoDelay(true);
  sock.setKeepAlive(true, 10000);
  log('connection');

  function addAgent() {
    for (const old of agents.keys()) { try { old.destroy(); } catch (_) {} }
    agents.clear();
    agents.set(sock, { lastSeen: Date.now() });
    sock.write('OK\n');
    ctrl('EVENT agent-online');
    log('agent online');
    const now = Date.now();
    while (pending.length) {
      const item = pending.shift();
      if (now - item.ts > QUEUE_TTL_MS) continue;
      try { sock.write(item.line + '\n'); } catch (_) {}
      log('flushed queued cmd', item.line.slice(4, 32));
    }
  }

  function handle(line) {
    if (!role) {
      const i = line.indexOf(' ');
      const r = i < 0 ? line : line.slice(0, i);
      const t = i < 0 ? '' : line.slice(i + 1);
      if (t !== TOKEN) { sock.end('ERR bad-token\n'); return; }
      role = r;
      if (r === 'BIDI' || r === 'DOWN') {
        addAgent();
      } else if (r === 'UP') {
        log('uplink open');
      } else if (r === 'CTRL') {
        ctrls.add(sock);
        sock.write('READY\n');
        log('controller online');
      } else {
        sock.end('ERR bad-role\n');
      }
      return;
    }

    if (role === 'CTRL') {
      if (line.startsWith('CMD ')) {
        if (agents.size === 0) {
          pending.push({ line, ts: Date.now() });
          while (pending.length > MAX_QUEUE) pending.shift();
          sock.write('QUEUED\n');
          log('cmd queued', line.slice(4, 32));
        } else {
          const n = agentSend(line);
          sock.write(n ? 'SENT\n' : 'QUEUED\n');
          log('cmd', line.slice(4, 36), '->', n);
        }
      } else if (line === 'PING') {
        sock.write('PONG\n');
      }
    } else if (role === 'UP') {
      if (line.startsWith('OUT ')) {
        ctrl(line);
        log('result', line.length, 'bytes');
      }
      sock.end();
    } else if (role === 'BIDI' || role === 'DOWN') {
      const a = agents.get(sock);
      if (a) a.lastSeen = Date.now();
      if (line.startsWith('OUT ') || line.startsWith('CHUNK ') || line.startsWith('END ')) {
        ctrl(line);
        if (!line.startsWith('CHUNK ')) log('result', line.slice(0, 24), line.length, 'bytes');
      } else if (line.startsWith('ALIVE')) {
        // heartbeat, lastSeen already updated
      } else if (line.startsWith('HELLO')) {
        log('hello', line.slice(0, 80));
        ctrl('EVENT ' + line);
      } else {
        ctrl('EVENT ' + line);
      }
    }
  }

  sock.on('data', (d) => {
    // Any byte counts as liveness: a large CHUNK line may take a while to
    // complete, and the old line-based check dropped the agent mid-transfer.
    if (role === 'BIDI' || role === 'DOWN') {
      const a = agents.get(sock);
      if (a) a.lastSeen = Date.now();
    }
    buf += d;
    if (buf.length > 4 * 1024 * 1024) { sock.destroy(); return; }
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i).replace(/\r$/, '');
      buf = buf.slice(i + 1);
      try { handle(line); } catch (e) { log('handle error', e.message); }
    }
  });
  const drop = () => {
    const had = agents.delete(sock);
    ctrls.delete(sock);
    if (had) { ctrl('EVENT agent-offline'); log('agent offline'); }
    if (role === 'CTRL') log('controller offline');
  };
  sock.on('close', drop);
  sock.on('error', (e) => { log('socket error', e.message); drop(); });
});

setInterval(() => {
  const now = Date.now();
  for (const [s, a] of agents) {
    if (now - a.lastSeen > AGENT_STALE_MS) {
      log('agent stale, dropping');
      try { s.destroy(); } catch (_) {}
      continue;
    }
    try { s.write('PING\n'); } catch (_) {}
  }
}, 5000);

server.listen(PORT, '0.0.0.0', () => log('listening on', PORT));
process.on('SIGTERM', () => { server.close(() => process.exit(0)); });
