// What the app does: get a shell through the phone's own hdcd, pair with the server, and keep the
// shell daemon (rawfile miu_daemon.sh) running. The phone tools themselves run on the server, over the
// daemon's link; the app is only needed to (re)start the daemon, which it does every time it is opened.
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { http } from '@kit.NetworkKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { util } from '@kit.ArkTS';
import { HdcClient, discoverPort } from '../hdc/HdcClient';
import { KeepAlive } from './KeepAlive';

// The same preferences file and key names as the proof of concept, so its hdcd authorization still holds.
const PREF = 'hdcpoc';
const HOSTNAME = 'miu-bridge-poc';
export const DEFAULT_SERVER = 'https://hk.jinshang.ai';
const WD = '/data/local/tmp/miu-bridge';

export enum Step { IDLE, WORKING, DONE, FAILED }

export class StepState {
  step: Step = Step.IDLE;
  detail: string = '';
}

export interface AppInfo {
  bundleName: string;
  label: string;
}

interface Pairing {
  deviceId: string;
  mcpUrl: string;
  linkKey: string;
  token: string;
}

interface TokenAnswer {
  token: string;
}

export interface ServerStatus {
  online: boolean;
  relay: boolean;
  daemon: string | null;
  since: number | null;
  lastLinkAt: number | null;
  blocked: string[];
  handedOff: string | null;
}

interface ErrorAnswer {
  error?: string;
  code?: string;
}

class HttpAnswer {
  code: number = 0;
  body: string = '';
}

export class Bridge {
  debugging: StepState = new StepState();
  permit: StepState = new StepState();
  pairing: StepState = new StepState();
  daemon: StepState = new StepState();
  status: ServerStatus | null = null;
  busy: boolean = false;
  keepAliveEnabled: boolean = false;
  keepAliveActive: boolean = false;
  keepAliveError: string = '';
  logText: string = '';
  onChange: () => void = () => {};

  server: string = DEFAULT_SERVER;
  // Development: "host:port:verify" for the daemon's link instead of the server's HTTPS port.
  linkOverride: string = '';
  deviceId: string = '';
  mcpUrl: string = '';
  token: string = '';
  private linkKey: string = '';
  private keepAlive: KeepAlive = new KeepAlive();
  private ctx: common.UIAbilityContext;
  private b64: util.Base64Helper = new util.Base64Helper();
  private startedAt: number = Date.now();

  constructor(ctx: common.UIAbilityContext) {
    this.ctx = ctx;
    const p = this.prefs();
    this.server = (p.getSync('server', DEFAULT_SERVER) as string) || DEFAULT_SERVER;
    this.linkOverride = p.getSync('link', '') as string;
    this.deviceId = p.getSync('deviceId', '') as string;
    const rawMcpUrl = p.getSync('mcpUrl', '') as string;
    this.mcpUrl = this.fixMcpUrl(rawMcpUrl);
    if (this.mcpUrl && this.mcpUrl !== rawMcpUrl) {
      p.putSync('mcpUrl', this.mcpUrl);
      p.flushSync();
    }
    this.token = p.getSync('agentToken', '') as string;
    this.linkKey = p.getSync('linkKey', '') as string;
    this.keepAliveEnabled = (p.getSync('keepAlive', false) as boolean) === true;
    if (this.deviceId) {
      this.pairing.step = Step.DONE;
    }
  }

  get paired(): boolean {
    return this.deviceId.length > 0 && this.linkKey.length > 0;
  }

  private prefs(): preferences.Preferences {
    return preferences.getPreferencesSync(this.ctx, { name: PREF });
  }

  log(line: string): void {
    const t = ((Date.now() - this.startedAt) / 1000).toFixed(1);
    this.logText = (this.logText + '[' + t + '] ' + line + '\n').slice(-20000);
    console.info('MIUBRIDGE ' + line);
    this.onChange();
  }

  private set(s: StepState, step: Step, detail: string): void {
    s.step = step;
    s.detail = detail;
    this.onChange();
  }

  /** Sets the server (and, for development, the link) from launch parameters; a new server means pairing again. */
  configure(server: string, link: string): void {
    const p = this.prefs();
    if (server && server !== this.server) {
      this.server = server.replace(/\/+$/, '');
      p.putSync('server', this.server);
      this.forget();
    }
    if (link !== this.linkOverride) {
      this.linkOverride = link;
      p.putSync('link', link);
    }
    p.flushSync();
  }

  private forget(): void {
    const p = this.prefs();
    this.deviceId = '';
    this.mcpUrl = '';
    this.token = '';
    this.linkKey = '';
    for (const k of ['deviceId', 'mcpUrl', 'agentToken', 'linkKey']) {
      p.deleteSync(k);
    }
    this.pairing.step = Step.IDLE;
  }

  // ---- hdcd ----

  private async shell(): Promise<HdcClient> {
    const p = this.prefs();
    const priS = p.getSync('pri', '') as string;
    const pubS = p.getSync('pub', '') as string;
    const log = (s: string) => this.log(s);
    const kp = await HdcClient.loadOrCreateKey(
      priS ? this.b64.decodeSync(priS) : undefined, pubS ? this.b64.decodeSync(pubS) : undefined, log);
    if (!priS) {
      p.putSync('pri', this.b64.encodeToStringSync(kp.priKey.getEncoded().data));
      p.putSync('pub', this.b64.encodeToStringSync(kp.pubKey.getEncoded().data));
      p.flushSync();
    }
    this.set(this.debugging, Step.WORKING, '');
    const saved = parseInt(p.getSync('port', '') as string);
    let client = new HdcClient(kp, log);
    let connected = false;
    if (saved > 0) {
      try {
        await client.connect(saved);
        connected = true;
      } catch (e) {
        this.log('saved port ' + saved + ' did not answer');
        client = new HdcClient(kp, log);
      }
    }
    if (!connected) {
      const found = await discoverPort(log);
      if (found < 0) {
        this.set(this.debugging, Step.FAILED, 'not_found');
        throw new Error('wireless debugging is off');
      }
      p.putSync('port', String(found));
      p.flushSync();
      await client.connect(found);
    }
    this.set(this.debugging, Step.DONE, '');
    this.set(this.permit, Step.WORKING, '');
    await client.authenticate(HOSTNAME, () => this.set(this.permit, Step.WORKING, 'dialog'));
    this.set(this.permit, Step.DONE, '');
    return client;
  }

  private async run(client: HdcClient, cmd: string, label?: string): Promise<string> {
    let out = '';
    await client.exec(cmd, (s: string) => {
      out += s;
    }, label);
    return out;
  }

  // ---- the server ----

  private async request(method: http.RequestMethod, path: string, body?: string): Promise<HttpAnswer> {
    const req = http.createHttp();
    try {
      const header: Record<string, string> = { 'Content-Type': 'application/json' };
      if (this.linkKey) {
        header['X-Link-Key'] = this.linkKey;
      }
      const r = await req.request(this.server + path, {
        method: method,
        header: header,
        extraData: body,
        expectDataType: http.HttpDataType.STRING,
        connectTimeout: 15000,
        readTimeout: 20000,
      });
      const a = new HttpAnswer();
      a.code = r.responseCode;
      a.body = r.result as string;
      return a;
    } finally {
      req.destroy();
    }
  }

  private static errorOf(a: HttpAnswer): string {
    try {
      const e = JSON.parse(a.body) as ErrorAnswer;
      return (e.error ?? 'HTTP ' + a.code) + (e.code ? ' (' + e.code + ')' : '');
    } catch (e) {
      return 'HTTP ' + a.code;
    }
  }

  private async hardwareId(client: HdcClient): Promise<string> {
    const out = await this.run(client, 'bm get --udid 2>/dev/null | tail -1', 'read device id');
    let id = out.trim();
    if (id.length < 16) {
      // No udid for the shell user: a random id, kept, so pairing again keeps the same address.
      const p = this.prefs();
      id = p.getSync('hw', '') as string;
      if (!id) {
        id = util.generateRandomUUID(false);
        p.putSync('hw', id);
        p.flushSync();
      }
    }
    const md = cryptoFramework.createMd('SHA256');
    await md.update({ data: new util.TextEncoder().encodeInto('miu-bridge:' + id) });
    const digest = await md.digest();
    let hex = '';
    digest.data.forEach((b: number) => {
      hex += (b < 16 ? '0' : '') + b.toString(16);
    });
    return hex;
  }

  private async pair(client: HdcClient): Promise<void> {
    this.set(this.pairing, Step.WORKING, '');
    const hw = await this.hardwareId(client);
    const name = (await this.run(client, 'param get const.product.name 2>/dev/null', 'read model')).trim() || 'HarmonyOS phone';
    this.linkKey = '';
    const a = await this.request(http.RequestMethod.POST, '/hm/api/phones', JSON.stringify({ name: name.slice(0, 60), hardware: hw } as PairRequest));
    if (a.code !== 200) {
      this.set(this.pairing, Step.FAILED, Bridge.errorOf(a));
      throw new Error('pairing failed: ' + Bridge.errorOf(a));
    }
    const r = JSON.parse(a.body) as Pairing;
    this.deviceId = r.deviceId;
    this.mcpUrl = this.fixMcpUrl(r.mcpUrl);
    this.token = r.token;
    this.linkKey = r.linkKey;
    const p = this.prefs();
    p.putSync('deviceId', r.deviceId);
    p.putSync('mcpUrl', this.mcpUrl);
    p.putSync('agentToken', r.token);
    p.putSync('linkKey', r.linkKey);
    p.flushSync();
    this.set(this.pairing, Step.DONE, '');
    this.log('paired: ' + r.deviceId.slice(0, 6));
  }

  private fixMcpUrl(url: string): string {
    if (!url) {
      return '';
    }
    // Older host versions returned the relay's loopback origin (127.0.0.1:8787) instead of the public server.
    const isLoopback = /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?(\/|$)/.test(url);
    const serverIsLoopback = /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?(\/|$)/.test(this.server);
    if (isLoopback && !serverIsLoopback) {
      const m = url.match(/^https?:\/\/[^/]+(\/.*)$/);
      if (m) {
        return this.server.replace(/\/+$/, '') + m[1];
      }
    }
    return url;
  }

  private linkTarget(): string {
    if (this.linkOverride) {
      const parts = this.linkOverride.split(':');
      return parts[0] + ' ' + (parts[1] ?? '443') + ' ' + this.deviceId + ' ' + this.linkKey + ' ' + (parts[2] ?? 'ca');
    }
    const host = this.server.replace(/^https?:\/\//, '').split('/')[0];
    const hp = host.split(':');
    return hp[0] + ' ' + (hp[1] ?? '443') + ' ' + this.deviceId + ' ' + this.linkKey + ' ca';
  }

  private async ensureDaemon(client: HdcClient): Promise<void> {
    this.set(this.daemon, Step.WORKING, '');
    const rm = this.ctx.resourceManager;
    const script = this.b64.encodeToStringSync(rm.getRawFileContentSync('miu_daemon.sh'));
    const ca = this.b64.encodeToStringSync(rm.getRawFileContentSync('ca.pem'));
    const cmd = 'mkdir -p ' + WD + ' && cd ' + WD +
      " && printf %s '" + script + "' | base64 -d > miu_daemon.sh" +
      " && printf %s '" + ca + "' | base64 -d > ca.pem" +
      " && printf '%s\\n' '" + this.linkTarget() + "' > config.new && chmod 600 config.new" +
      ' && sh miu_daemon.sh ensure';
    const out = (await this.run(client, cmd, 'start the daemon')).trim();
    this.log('daemon: ' + out.split('\n')[0]);
    if (out.startsWith('RUNNING') || out.startsWith('STARTED')) {
      this.set(this.daemon, Step.WORKING, 'linking');
    } else {
      this.set(this.daemon, Step.FAILED, out.slice(0, 200));
      throw new Error('the daemon did not start');
    }
  }

  /** Everything, in order; safe to run every time the app comes to the front. */
  async start(): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.onChange();
    let client: HdcClient | undefined;
    try {
      client = await this.shell();
      if (!this.paired) {
        await this.pair(client);
      }
      await this.ensureDaemon(client);
      await this.refresh();
      if (this.keepAliveEnabled && !this.keepAlive.active) {
        await this.startKeepAlive(false);
      }
    } catch (e) {
      this.log('error: ' + (e instanceof Error ? e.message : JSON.stringify(e)));
      if (this.permit.step === Step.WORKING) {
        this.set(this.permit, Step.FAILED, '');
      }
    } finally {
      await client?.close();
      this.busy = false;
      this.onChange();
    }
  }

  /** Asks the server whether the daemon is linked. */
  async refresh(): Promise<void> {
    if (!this.paired) {
      return;
    }
    try {
      const a = await this.request(http.RequestMethod.GET, '/hm/api/phones/' + this.deviceId);
      if (a.code === 403 || a.code === 404) {
        this.log('the server no longer knows this phone; pairing again');
        this.forget();
        this.prefs().flushSync();
        this.status = null;
        this.onChange();
        return;
      }
      if (a.code !== 200) {
        return;
      }
      this.status = JSON.parse(a.body) as ServerStatus;
      if (this.status.online) {
        this.set(this.daemon, Step.DONE, '');
      } else if (this.daemon.step === Step.DONE) {
        this.set(this.daemon, Step.FAILED, 'offline');
      }
      this.onChange();
    } catch (e) {
      // offline for the moment; the next refresh tries again
    }
  }

  async newToken(): Promise<boolean> {
    const a = await this.request(http.RequestMethod.POST, '/hm/api/phones/' + this.deviceId + '/token');
    if (a.code !== 200) {
      this.log('new token failed: ' + Bridge.errorOf(a));
      return false;
    }
    this.token = (JSON.parse(a.body) as TokenAnswer).token;
    const p = this.prefs();
    p.putSync('agentToken', this.token);
    p.flushSync();
    this.onChange();
    return true;
  }

  async setBlocked(list: string[]): Promise<boolean> {
    const a = await this.request(http.RequestMethod.PUT, '/hm/api/phones/' + this.deviceId + '/blocked',
      JSON.stringify({ blocked: list } as BlockedRequest));
    if (a.code !== 200) {
      this.log('saving blocked apps failed: ' + Bridge.errorOf(a));
      return false;
    }
    if (this.status) {
      this.status.blocked = list;
    }
    this.onChange();
    return true;
  }

  /** The phone's apps, read through the shell (an app may not list other apps itself). */
  async listApps(): Promise<AppInfo[]> {
    let client: HdcClient | undefined;
    try {
      client = await this.shell();
      const out = await this.run(client, 'bm dump -a -l 2>/dev/null | cat', 'list apps');
      const list = JSON.parse(out.slice(out.indexOf('['))) as AppInfo[];
      return list.filter((a: AppInfo) => a.label && a.label !== a.bundleName)
        .sort((a: AppInfo, b: AppInfo) => a.label.localeCompare(b.label));
    } finally {
      await client?.close();
    }
  }

  private async startKeepAlive(promptPerms: boolean): Promise<boolean> {
    const ok = await this.keepAlive.start(
      this.ctx,
      () => {
        this.watchdogTick();
      },
      (s: string) => this.log(s),
      promptPerms,
    );
    this.keepAliveActive = this.keepAlive.active;
    this.keepAliveError = ok ? '' : this.keepAlive.lastError;
    this.onChange();
    return ok;
  }

  async setKeepAlive(on: boolean): Promise<boolean> {
    const p = this.prefs();
    if (!on) {
      this.keepAliveEnabled = false;
      p.putSync('keepAlive', false);
      p.flushSync();
      await this.keepAlive.stop(this.ctx, (s: string) => this.log(s));
      this.keepAliveActive = false;
      this.keepAliveError = '';
      this.onChange();
      return true;
    }
    const ok = await this.startKeepAlive(true);
    this.keepAliveEnabled = ok;
    p.putSync('keepAlive', ok);
    p.flushSync();
    this.onChange();
    return ok;
  }

  private async watchdogTick(): Promise<void> {
    this.keepAliveActive = this.keepAlive.active;
    if (!this.paired || this.busy) {
      return;
    }
    await this.refresh();
    if (this.status && !this.status.online && !this.busy) {
      this.log('watchdog: daemon offline, restarting via hdcd');
      await this.start();
    }
  }

  /** Stops the daemon: the phone goes offline until the app is opened again. */
  async stopDaemon(): Promise<void> {
    if (this.keepAlive.active || this.keepAliveEnabled) {
      await this.setKeepAlive(false);
    }
    let client: HdcClient | undefined;
    try {
      client = await this.shell();
      this.log('daemon: ' + (await this.run(client, 'sh ' + WD + '/miu_daemon.sh stop', 'stop the daemon')).trim());
      this.set(this.daemon, Step.IDLE, '');
      await this.refresh();
    } catch (e) {
      this.log('stop failed: ' + (e instanceof Error ? e.message : JSON.stringify(e)));
    } finally {
      await client?.close();
    }
  }

  /** The text an owner gives an agent: where the phone is, the token, and how to connect. */
  guideText(): string {
    const url = this.mcpUrl;
    const t = this.token;
    return 'Miu Bridge: operate apps on my HarmonyOS phone. There is no background display on this phone: you work on ' +
      'my own screen while it is on and unlocked, and I can see what you do.\n\n' +
      'Address: ' + url + '\n' +
      'Token: ' + t + '\n' +
      'The token is the key to the phone. Keep it secret.\n\n' +
      'Prefer scripts over one-action-per-turn calls: batching planned steps in a script (via the SDK, or via ' +
      'phone_script over MCP) is much faster and keeps long snapshots out of your context.\n\n' +
      'Connect either way; the tools are the same:\n' +
      '1. From scripts in your own sandbox (recommended when you have a shell), with the SDK (Python or JavaScript). Guide: ' + this.server + '/sdk/\n' +
      '   export MIU_BRIDGE_URL="' + url + '"\n' +
      '   export MIU_BRIDGE_TOKEN="' + t + '"\n' +
      '2. As an MCP server (Streamable HTTP) at the address, with the header "Authorization: Bearer <token>" — prefer phone_script to run planned steps in one call.\n' +
      '   Claude Code: claude mcp add --transport http phone "' + url + '" --header "Authorization: Bearer ' + t + '"\n' +
      'If you call the address with your own HTTP client, send a User-Agent header that names it.';
  }
}

interface PairRequest {
  name: string;
  hardware: string;
}

interface BlockedRequest {
  blocked: string[];
}
