#!/usr/bin/env python3
"""Logging TCP proxy: put it between the hdc client and a phone's hdcd to see the wire format.

    python3 tcp_tap.py 127.0.0.1:18710 192.168.71.26:33795 tap.log
    hdc tconn 127.0.0.1:18710 ; hdc -t 127.0.0.1:18710 shell echo ok
"""
import socket, sys, threading, time

def parse(hp):
    h, p = hp.rsplit(":", 1)
    return h, int(p)

listen, target, logpath = parse(sys.argv[1]), parse(sys.argv[2]), sys.argv[3]
log = open(logpath, "a", buffering=1)
t0 = time.time()

def pump(src, dst, tag, cid):
    while True:
        try:
            b = src.recv(65536)
        except OSError:
            b = b""
        if not b:
            log.write(f"[{time.time()-t0:8.3f}] #{cid} {tag} EOF\n")
            try: dst.shutdown(socket.SHUT_WR)
            except OSError: pass
            return
        log.write(f"[{time.time()-t0:8.3f}] #{cid} {tag} {len(b)} {b.hex()}\n")
        dst.sendall(b)

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(listen); srv.listen(8)
cid = 0
while True:
    c, _ = srv.accept(); cid += 1
    u = socket.create_connection(target)
    log.write(f"[{time.time()-t0:8.3f}] #{cid} open\n")
    threading.Thread(target=pump, args=(c, u, "C>D", cid), daemon=True).start()
    threading.Thread(target=pump, args=(u, c, "D>C", cid), daemon=True).start()
