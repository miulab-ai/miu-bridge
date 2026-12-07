// Minimal HDC client: connect to the phone's own hdcd over loopback, authenticate, run one command.
// Wire format: see harmony-poc/tools/hdc_mini.py (the Mac reference client) and README.md.
import { socket } from '@kit.NetworkKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';

const CMD_KERNEL_HANDSHAKE = 1;
const CMD_KERNEL_CHANNEL_CLOSE = 2;
const CMD_KERNEL_ECHO = 9;
const CMD_KERNEL_ECHO_RAW = 10;
const CMD_UNITY_EXECUTE = 1001;
const AUTH_NONE = 0;
const AUTH_SIGNATURE = 2;
const AUTH_PUBLICKEY = 3;
const AUTH_OK = 4;
const AUTH_NAMES: string[] = ['NONE', 'TOKEN', 'SIGNATURE', 'PUBLICKEY', 'OK', 'FAIL', 'SSL_TLS_PSK'];

// ---------- byte helpers ----------
class Bytes {
  private parts: number[] = [];

  varint(n: number): Bytes {
    // n fits in 32 bits for everything we send
    let v = n >>> 0;
    do {
      let b = v & 0x7f;
      v = v >>> 7;
      if (v !== 0) {
        b |= 0x80;
      }
      this.parts.push(b);
    } while (v !== 0);
    return this;
  }

  raw(b: Uint8Array): Bytes {
    for (let i = 0; i < b.length; i++) {
      this.parts.push(b[i]);
    }
    return this;
  }

  fInt(tag: number, v: number): Bytes {
    return this.varint(tag << 3).varint(v);
  }

  fBytes(tag: number, b: Uint8Array): Bytes {
    return this.varint((tag << 3) | 2).varint(b.length).raw(b);
  }

  fStr(tag: number, s: string): Bytes {
    return this.fBytes(tag, utf8(s));
  }

  build(): Uint8Array {
    return new Uint8Array(this.parts);
  }
}

const enc = new util.TextEncoder();
const dec = util.TextDecoder.create('utf-8', { ignoreBOM: true });

function utf8(s: string): Uint8Array {
  return enc.encodeInto(s);
}

function str(b: Uint8Array): string {
  return dec.decodeToString(b, { stream: false });
}

function concat(a: Uint8Array, b: Uint8Array): Uint8Array {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}

interface Field {
  num: number;
  bytes: Uint8Array;
}

// Decode a protobuf-style message into tag -> (number | bytes)
function parseMsg(b: Uint8Array): Map<number, Field> {
  const out = new Map<number, Field>();
  let i = 0;
  const readVarint = (): number => {
    let n = 0;
    let mul = 1;
    while (true) {
      const c = b[i++];
      n += (c & 0x7f) * mul;
      mul *= 128;
      if ((c & 0x80) === 0) {
        return n;
      }
    }
  };
  while (i < b.length) {
    const key = readVarint();
    const tag = key >>> 3;
    const wt = key & 7;
    if (wt === 0) {
      out.set(tag, { num: readVarint(), bytes: new Uint8Array(0) });
    } else if (wt === 2) {
      const n = readVarint();
      out.set(tag, { num: 0, bytes: b.slice(i, i + n) });
      i += n;
    } else if (wt === 5) {
      i += 4;
    } else if (wt === 1) {
      i += 8;
    } else {
      throw new Error('bad wire type ' + wt);
    }
  }
  return out;
}

function tlv(k: string, v: string): Uint8Array {
  const pad = (s: string): string => {
    let r = s;
    while (r.length < 16) {
      r += ' ';
    }
    return r;
  };
  const vb = utf8(v);
  return concat(utf8(pad(k) + pad(String(vb.length))), vb);
}

function parseTlv(b: Uint8Array): Map<string, string> {
  const out = new Map<string, string>();
  let i = 0;
  while (b.length - i >= 32) {
    const k = str(b.slice(i, i + 16)).trim();
    const n = parseInt(str(b.slice(i + 16, i + 32)).trim());
    out.set(k, str(b.slice(i + 32, i + 32 + n)));
    i += 32 + n;
  }
  return out;
}

function packet(channel: number, cmd: number, data: Uint8Array): Uint8Array {
  const head = new Bytes().fInt(1, channel).fInt(2, cmd).fInt(3, 0).fInt(4, 0x09).build();
  const hdr = new Uint8Array(11);
  hdr[0] = 0x48; // 'H'
  hdr[1] = 0x57; // 'W'
  hdr[4] = 1;    // protocol version
  const dv = new DataView(hdr.buffer);
  dv.setUint16(5, head.length, false);
  dv.setUint32(7, data.length, false);
  return concat(concat(hdr, head), data);
}

function handshake(auth: number, sid: number, key: string, buf: Uint8Array): Uint8Array {
  return new Bytes().fStr(1, 'OHOS HDC').fInt(2, auth).fInt(3, sid).fStr(4, key)
    .fBytes(5, buf).fStr(6, 'Ver: 3.2.0f').build();
}

// OpenSSL PEM_write_bio_RSA_PUBKEY format: 64-char lines, trailing newline (625 bytes for RSA-3072)
function toPem(der: Uint8Array): string {
  const b64 = new util.Base64Helper().encodeToStringSync(der);
  let body = '';
  for (let i = 0; i < b64.length; i += 64) {
    body += b64.substring(i, i + 64) + '\n';
  }
  return '-----BEGIN PUBLIC KEY-----\n' + body + '-----END PUBLIC KEY-----\n';
}

export type Logger = (line: string) => void;

export class HdcClient {
  private sock: socket.TCPSocket = socket.constructTCPSocketInstance();
  private buf: Uint8Array = new Uint8Array(0);
  private waiters: Array<() => void> = [];
  private closed: boolean = false;
  private log: Logger;
  private keyPair: cryptoFramework.KeyPair;

  constructor(keyPair: cryptoFramework.KeyPair, log: Logger) {
    this.keyPair = keyPair;
    this.log = log;
  }

  static async loadOrCreateKey(saved: Uint8Array | undefined, savedPub: Uint8Array | undefined,
    log: Logger): Promise<cryptoFramework.KeyPair> {
    const gen = cryptoFramework.createAsyKeyGenerator('RSA3072');
    if (saved && savedPub) {
      log('using saved RSA-3072 key');
      return await gen.convertKey({ data: savedPub }, { data: saved });
    }
    log('generating RSA-3072 key (first run)...');
    return await gen.generateKeyPair();
  }

  private wake(): void {
    const w = this.waiters;
    this.waiters = [];
    w.forEach((f) => f());
  }

  private async waitData(): Promise<void> {
    if (this.closed) {
      throw new Error('connection closed by hdcd');
    }
    return new Promise<void>((resolve) => {
      this.waiters.push(resolve);
    });
  }

  async connect(port: number): Promise<void> {
    this.sock.on('message', (v: socket.SocketMessageInfo) => {
      this.buf = concat(this.buf, new Uint8Array(v.message));
      this.wake();
    });
    this.sock.on('close', () => {
      this.closed = true;
      this.log('socket closed');
      this.wake();
    });
    this.sock.on('error', (e: BusinessError) => {
      this.closed = true;
      this.log('socket error ' + JSON.stringify(e));
      this.wake();
    });
    await this.sock.bind({ address: '127.0.0.1', port: 0, family: 1 });
    await this.sock.connect({ address: { address: '127.0.0.1', port: port, family: 1 }, timeout: 8000 });
    this.log('TCP connected to 127.0.0.1:' + port);
  }

  private async send(channel: number, cmd: number, data: Uint8Array): Promise<void> {
    await this.sock.send({ data: packet(channel, cmd, data).buffer });
  }

  private async recv(): Promise<[number, number, Uint8Array]> {
    while (true) {
      if (this.buf.length >= 11) {
        if (this.buf[0] !== 0x48 || this.buf[1] !== 0x57) {
          throw new Error('bad packet flag');
        }
        const dv = new DataView(this.buf.buffer, this.buf.byteOffset, 11);
        const hs = dv.getUint16(5, false);
        const ds = dv.getUint32(7, false);
        if (this.buf.length >= 11 + hs + ds) {
          const head = parseMsg(this.buf.slice(11, 11 + hs));
          const data = this.buf.slice(11 + hs, 11 + hs + ds);
          this.buf = this.buf.slice(11 + hs + ds);
          return [head.get(1)?.num ?? 0, head.get(2)?.num ?? 0, data];
        }
      }
      await this.waitData();
    }
  }

  // Returns once hdcd says AUTH_OK + SUCCESS.
  async authenticate(hostname: string): Promise<void> {
    const sid = Math.floor(Math.random() * 0x7fffffff) + 1;
    const key = '127.0.0.1';
    await this.send(0, CMD_KERNEL_HANDSHAKE, handshake(AUTH_NONE, sid, key, tlv('authtype', '1')));
    this.log('> handshake AUTH_NONE');
    while (true) {
      const r = await this.recv();
      if (r[1] !== CMD_KERNEL_HANDSHAKE) {
        this.log('< cmd ' + r[1] + ' ch ' + r[0]);
        continue;
      }
      const hs = parseMsg(r[2]);
      const at = hs.get(2)?.num ?? -1;
      const buf = hs.get(5)?.bytes ?? new Uint8Array(0);
      this.log('< handshake ' + (AUTH_NAMES[at] ?? String(at)) + ' banner=' + str(hs.get(1)?.bytes ?? new Uint8Array(0)));
      if (at === AUTH_PUBLICKEY) {
        const pem = toPem(this.keyPair.pubKey.getEncoded().data);
        const payload = concat(utf8(hostname + '\x0c'), utf8(pem));
        await this.send(0, CMD_KERNEL_HANDSHAKE, handshake(AUTH_PUBLICKEY, sid, key, payload));
        this.log('> handshake AUTH_PUBLICKEY (' + pem.length + 'B PEM)');
      } else if (at === AUTH_SIGNATURE) {
        const signer = cryptoFramework.createSign('RSA3072|PSS|SHA512|MGF1_SHA512');
        await signer.init(this.keyPair.priKey);
        const sig = await signer.sign({ data: buf });
        const b64 = new util.Base64Helper().encodeToStringSync(sig.data);
        await this.send(0, CMD_KERNEL_HANDSHAKE, handshake(AUTH_SIGNATURE, sid, key, utf8(b64)));
        this.log('> handshake AUTH_SIGNATURE');
      } else if (at === AUTH_OK) {
        const t = parseTlv(buf);
        const status = t.get('daemonauthstatus') ?? '';
        this.log('  devname=' + (t.get('devname') ?? '?') + ' status=' + status);
        if (status === 'SUCCESS' || status === '') {
          return;
        }
        this.log('  ' + (t.get('emgmsg') ?? '') + '\n  -> waiting for the permit dialog...');
      } else {
        throw new Error('unexpected auth type ' + at);
      }
    }
  }

  async exec(cmd: string, onOut: (s: string) => void): Promise<void> {
    const ch = Math.floor(Math.random() * 0x7fffffff) + 1;
    await this.send(ch, CMD_UNITY_EXECUTE, utf8(cmd));
    this.log('> exec ' + cmd);
    while (true) {
      const r = await this.recv();
      if (r[1] === CMD_KERNEL_ECHO_RAW) {
        onOut(str(r[2]));
      } else if (r[1] === CMD_KERNEL_ECHO) {
        onOut(str(r[2].slice(1)));
      } else if (r[1] === CMD_KERNEL_CHANNEL_CLOSE && r[0] === ch) {
        this.log('< channel closed (done)');
        return;
      }
    }
  }

  async close(): Promise<void> {
    try {
      await this.sock.close();
    } catch (e) {
      // ignore
    }
  }
}
