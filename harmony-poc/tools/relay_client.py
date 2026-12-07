#!/usr/bin/env python3
"""Controller for the HarmonyOS shell daemon's TLS relay.

Connects to the relay as CTRL, sends CMD lines and prints the decoded OUT.
Uses only the standard library (ssl + socket), like hdc_mini.py.

  python3 relay_client.py --host HOST --port PORT --token TOK --cmd 'id; echo hi'
  python3 relay_client.py ... --repl          # interactive
  python3 relay_client.py ... --listen 120    # print events/results for 120s
"""
import argparse
import base64
import os
import socket
import ssl
import sys
import time

DEFAULT_HOST = os.environ.get("MIU_RELAY_HOST", "")
DEFAULT_PORT = int(os.environ.get("MIU_RELAY_PORT", "0") or 0)
DEFAULT_TOKEN = os.environ.get("MIU_RELAY_TOKEN", "")


class Relay:
    def __init__(self, host: str, port: int, token: str, timeout: float = 15.0):
        self.host, self.port, self.token = host, port, token
        self.timeout = timeout
        self.sock = None
        self.buf = b""
        self.seq = 0
        self.results = {}
        self.chunks = {}

    def connect(self):
        raw = socket.create_connection((self.host, self.port), timeout=self.timeout)
        ctx = ssl._create_unverified_context()
        self.sock = ctx.wrap_socket(raw, server_hostname=self.host)
        self.sock.settimeout(self.timeout)
        self.sock.sendall(f"CTRL {self.token}\n".encode())
        line = self.readline()
        if line != "READY":
            raise RuntimeError(f"relay refused: {line!r}")
        return self

    def close(self):
        if self.sock:
            try:
                # Send close_notify so the relay does not log a bad-record-mac error.
                self.sock = self.sock.unwrap()
            except Exception:
                pass
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None

    def readline(self) -> str:
        while b"\n" not in self.buf:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("relay closed")
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode("utf-8", "replace").rstrip("\r")

    def send_cmd(self, cmd: str) -> str:
        self.seq += 1
        cid = f"{int(time.time())}-{self.seq}"
        b64 = base64.b64encode(cmd.encode()).decode()
        self.sock.sendall(f"CMD {cid} {b64}\n".encode())
        return cid

    def wait_out(self, cid: str, timeout: float = 60.0):
        """Return (out, events) for cid, or (None, events) on timeout."""
        deadline = time.time() + timeout
        events = []
        while time.time() < deadline:
            self.sock.settimeout(max(0.5, deadline - time.time()))
            try:
                line = self.readline()
            except socket.timeout:
                return None, events
            if line.startswith("CHUNK "):
                parts = line.split(" ", 2)
                if len(parts) == 3:
                    self.chunks.setdefault(parts[1], []).append(parts[2])
                continue
            if line.startswith("END "):
                rid = line[4:].strip()
                out = base64.b64decode("".join(self.chunks.pop(rid, []))).decode("utf-8", "replace")
                self.results[rid] = out
                if rid == cid:
                    return out, events
                continue
            if line.startswith("OUT "):
                parts = line.split(" ", 2)
                if len(parts) == 3:
                    out = base64.b64decode(parts[2]).decode("utf-8", "replace")
                    self.results[parts[1]] = out
                    if parts[1] == cid:
                        return out, events
            elif line == "NOAGENT":
                raise RuntimeError("no agent connected to the relay")
            elif line in ("SENT", "PONG"):
                continue
            else:
                events.append(line)
        return None, events

    def run(self, cmd: str, timeout: float = 60.0) -> int:
        cid = self.send_cmd(cmd)
        out, events = self.wait_out(cid, timeout)
        for e in events:
            print(f"[event] {e}", file=sys.stderr)
        if out is None:
            print(f"timeout after {timeout}s", file=sys.stderr)
            return 1
        sys.stdout.write(out)
        if not out.endswith("\n"):
            sys.stdout.write("\n")
        return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=DEFAULT_HOST)
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--token", default=DEFAULT_TOKEN)
    ap.add_argument("--cmd")
    ap.add_argument("--repl", action="store_true")
    ap.add_argument("--listen", type=float, default=0)
    ap.add_argument("--timeout", type=float, default=60)
    a = ap.parse_args()
    if not (a.host and a.port and a.token):
        ap.error("--host/--port/--token (or MIU_RELAY_* env) are required")
    r = Relay(a.host, a.port, a.token).connect()
    try:
        if a.cmd:
            return r.run(a.cmd, a.timeout)
        if a.listen:
            deadline = time.time() + a.listen
            while time.time() < deadline:
                r.sock.settimeout(max(0.5, deadline - time.time()))
                try:
                    line = r.readline()
                except socket.timeout:
                    break
                if line.startswith("OUT "):
                    parts = line.split(" ", 2)
                    print(f"--- {parts[1]}")
                    print(base64.b64decode(parts[2]).decode("utf-8", "replace"))
                elif line.startswith("CHUNK "):
                    parts = line.split(" ", 2)
                    if len(parts) == 3:
                        r.chunks.setdefault(parts[1], []).append(parts[2])
                elif line.startswith("END "):
                    rid = line[4:].strip()
                    print(f"--- {rid}")
                    print(base64.b64decode("".join(r.chunks.pop(rid, []))).decode("utf-8", "replace"))
                else:
                    print(line)
            return 0
        if a.repl:
            while True:
                try:
                    cmd = input("phone> ")
                except EOFError:
                    break
                if not cmd.strip():
                    continue
                r.run(cmd, a.timeout)
            return 0
        ap.print_help()
        return 0
    finally:
        r.close()


if __name__ == "__main__":
    sys.exit(main())
