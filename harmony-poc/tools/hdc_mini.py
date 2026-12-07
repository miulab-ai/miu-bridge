#!/usr/bin/env python3
"""A tiny HDC client that speaks the wire protocol directly (no hdc binary).

    python3 hdc_mini.py HOST:PORT [--key ~/.harmony/hdckey | --newkey FILE] [--name NAME] -- echo ok

Protocol (from openharmony/developtools_hdc, src/common/session.*, daemon/daemon.cpp):

  packet  = PayloadHead(11 bytes, packed) + head + data
  PayloadHead = "HW" | reserve[2]=0 | protocolVer u8 = 1 | headSize u16 BE | dataSize u32 BE
  head    = PayloadProtect, protobuf-style: 1:channelId varint, 2:commandFlag varint,
            3:checkSum varint(0), 4:vCode varint (must be 0x09)
  data    = command payload

  Handshake (CMD_KERNEL_HANDSHAKE = 1, payload = SessionHandShake, channel 0):
    SessionHandShake: 1:banner "OHOS HDC" | 2:authType | 3:sessionId | 4:connectKey | 5:buf | 6:version
    C>D authType=AUTH_NONE(0), buf=TLV(authtype=1), version="Ver: 3.2.0f"  (empty/old version is rejected)
    D>C authType=AUTH_PUBLICKEY(3), buf=TLV(authtype=1)  -> RSA_3072_SHA512 signing
    C>D authType=AUTH_PUBLICKEY, buf = hostname + "\\x0c" + PEM public key (625 bytes for RSA-3072)
        hdcd checks /data/service/el1/public/hdc/hdc_keys; unknown key -> runs hdcd_user_permit
        (the "allow debugging?" dialog) and meanwhile echoes AUTH_OK with an E000002 emgmsg.
    D>C authType=AUTH_SIGNATURE(2), buf = random token
    C>D authType=AUTH_SIGNATURE, buf = base64(RSA-PSS-SHA512 sign(token))
    D>C authType=AUTH_OK(4), buf=TLV(devname, emgmsg, daemonauthstatus=SUCCESS, ...), then CHANNEL_CLOSE
  Shell one-shot: C>D CMD_UNITY_EXECUTE(1001) on a fresh channelId, payload = command line.
    D>C CMD_KERNEL_ECHO_RAW(10) chunks of output, then CMD_KERNEL_CHANNEL_CLOSE(2).
"""
import argparse, base64, os, random, socket, struct, sys, time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

CMD_KERNEL_HANDSHAKE, CMD_KERNEL_CHANNEL_CLOSE = 1, 2
CMD_KERNEL_ECHO, CMD_KERNEL_ECHO_RAW = 9, 10
CMD_UNITY_EXECUTE = 1001
CMD_HEARTBEAT_MSG = 5000
AUTH = {0: "NONE", 1: "TOKEN", 2: "SIGNATURE", 3: "PUBLICKEY", 4: "OK", 5: "FAIL", 6: "SSL_TLS_PSK"}

# ---------- protobuf-ish helpers ----------
def varint(n):
    out = bytearray()
    while True:
        b = n & 0x7F; n >>= 7
        out.append(b | (0x80 if n else 0))
        if not n: return bytes(out)

def f_int(tag, v): return varint(tag << 3) + varint(v)
def f_str(tag, s):
    s = s if isinstance(s, bytes) else s.encode()
    return varint(tag << 3 | 2) + varint(len(s)) + s

def parse_msg(b):
    i, out = 0, {}
    while i < len(b):
        key, i = read_varint(b, i)
        tag, wt = key >> 3, key & 7
        if wt == 0:
            v, i = read_varint(b, i)
        elif wt == 2:
            n, i = read_varint(b, i); v = b[i:i+n]; i += n
        elif wt == 5:
            v = struct.unpack_from("<I", b, i)[0]; i += 4
        elif wt == 1:
            v = struct.unpack_from("<Q", b, i)[0]; i += 8
        else:
            raise ValueError(f"wire type {wt}")
        out[tag] = v
    return out

def read_varint(b, i):
    n = s = 0
    while True:
        c = b[i]; i += 1
        n |= (c & 0x7F) << s; s += 7
        if not c & 0x80: return n, i

def tlv(pairs):
    out = b""
    for k, v in pairs:
        v = v if isinstance(v, bytes) else v.encode()
        out += k.encode().ljust(16) + str(len(v)).encode().ljust(16) + v
    return out

def parse_tlv(b):
    out = {}
    while len(b) >= 32:
        k = b[:16].strip().decode(); n = int(b[16:32].strip()); out[k] = b[32:32+n]; b = b[32+n:]
    return out

# ---------- framing ----------
def packet(channel, cmd, data=b""):
    head = f_int(1, channel) + f_int(2, cmd) + f_int(3, 0) + f_int(4, 0x09)
    return b"HW\0\0\x01" + struct.pack(">HI", len(head), len(data)) + head + data

def handshake(auth, sid, key, buf=b"", version="Ver: 3.2.0f"):
    return (f_str(1, "OHOS HDC") + f_int(2, auth) + f_int(3, sid) + f_str(4, key)
            + f_str(5, buf) + f_str(6, version))

class Conn:
    def __init__(self, hostport, log=print):
        h, p = hostport.rsplit(":", 1)
        self.s = socket.create_connection((h, int(p)), timeout=15)
        self.buf = b""; self.log = log

    def send(self, channel, cmd, data=b""):
        self.s.sendall(packet(channel, cmd, data))

    def recv(self):
        while True:
            if len(self.buf) >= 11:
                if self.buf[:2] != b"HW": raise IOError(f"bad flag {self.buf[:8].hex()}")
                hs, ds = struct.unpack(">HI", self.buf[5:11])
                if len(self.buf) >= 11 + hs + ds:
                    head = parse_msg(self.buf[11:11+hs]); data = self.buf[11+hs:11+hs+ds]
                    self.buf = self.buf[11+hs+ds:]
                    return head.get(1, 0), head.get(2, 0), data
            b = self.s.recv(65536)
            if not b: raise EOFError("daemon closed the connection")
            self.buf += b

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("target")
    ap.add_argument("--key", default=os.path.expanduser("~/.harmony/hdckey"), help="PEM private key")
    ap.add_argument("--newkey", help="generate a fresh RSA-3072 key at this path if missing, and use it")
    ap.add_argument("--name", default="miu-bridge-poc", help="hostname shown in the permit dialog")
    ap.add_argument("cmd", nargs=argparse.REMAINDER)
    a = ap.parse_args()
    cmd = " ".join(c for c in a.cmd if c != "--") or "echo ok"

    keypath = a.newkey or a.key
    if a.newkey and not os.path.exists(keypath):
        k = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        open(keypath, "wb").write(k.private_bytes(serialization.Encoding.PEM,
            serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption()))
    priv = serialization.load_pem_private_key(open(keypath, "rb").read(), None)
    pub = priv.public_key().public_bytes(serialization.Encoding.PEM,
                                        serialization.PublicFormat.SubjectPublicKeyInfo)
    t0 = time.time()
    log = lambda m: print(f"[{time.time()-t0:6.2f}] {m}", file=sys.stderr, flush=True)

    c = Conn(a.target, log)
    sid = random.randint(1, 0x7FFFFFFF)
    key = a.target
    c.send(0, CMD_KERNEL_HANDSHAKE, handshake(0, sid, key, tlv([("authtype", "1")])))
    log(f"> HANDSHAKE AUTH_NONE sid={sid}")
    while True:
        ch, cm, data = c.recv()
        if cm != CMD_KERNEL_HANDSHAKE:
            log(f"< cmd={cm} ch={ch} {data[:80]!r}"); continue
        hs = parse_msg(data)
        at = hs.get(2, 0); buf = hs.get(5, b"")
        log(f"< HANDSHAKE {AUTH.get(at, at)} banner={hs.get(1)!r} ver={hs.get(6)!r} buf={len(buf)}B")
        if at == 3:  # PUBLICKEY: send hostname\x0cpubkey
            c.send(0, CMD_KERNEL_HANDSHAKE,
                   handshake(3, sid, key, a.name.encode() + b"\x0c" + pub))
            log(f"> HANDSHAKE AUTH_PUBLICKEY ({len(pub)}B PEM)")
        elif at == 2:  # SIGNATURE: sign token
            sig = priv.sign(buf, padding.PSS(mgf=padding.MGF1(hashes.SHA512()),
                                             salt_length=padding.PSS.DIGEST_LENGTH), hashes.SHA512())
            c.send(0, CMD_KERNEL_HANDSHAKE, handshake(2, sid, key, base64.b64encode(sig)))
            log("> HANDSHAKE AUTH_SIGNATURE")
        elif at == 4:
            t = parse_tlv(buf)
            log(f"  AUTH_OK tlv={ {k: v.decode(errors='replace') for k, v in t.items()} }")
            if t.get("daemonauthstatus", b"SUCCESS") != b"SUCCESS":
                log("  daemon says unauthorized; waiting for the user to answer the dialog...")
                continue
            break
        else:
            log("  unexpected auth type"); return 2

    ch = random.randint(1, 0x7FFFFFFF)
    c.send(ch, CMD_UNITY_EXECUTE, cmd.encode())
    log(f"> UNITY_EXECUTE ch={ch} {cmd!r}")
    while True:
        rch, cm, data = c.recv()
        if cm in (CMD_KERNEL_ECHO_RAW, CMD_KERNEL_ECHO):
            sys.stdout.buffer.write(data if cm == CMD_KERNEL_ECHO_RAW else data[1:]); sys.stdout.flush()
        elif cm == CMD_KERNEL_CHANNEL_CLOSE and rch == ch:
            log("< CHANNEL_CLOSE (command finished)"); break
        else:
            log(f"< cmd={cm} ch={rch} {data[:80]!r}")
    return 0

if __name__ == "__main__":
    sys.exit(main())
