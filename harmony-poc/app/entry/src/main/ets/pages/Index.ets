import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { HdcClient } from '../hdc/HdcClient';

const PREF = 'hdcpoc';

@Entry
@Component
struct Index {
  @State port: string = '';
  @State cmd: string = 'echo ok; id; uitest dumpLayout -p /data/local/tmp/poc.json; ls -l /data/local/tmp/poc.json';
  @State logText: string = '';
  @State busy: boolean = false;
  private startedAt: number = Date.now();
  private scroller: Scroller = new Scroller();

  aboutToAppear(): void {
    const p = this.prefs();
    this.port = p.getSync('port', '') as string;
  }

  private prefs(): preferences.Preferences {
    const ctx = getContext(this) as common.UIAbilityContext;
    return preferences.getPreferencesSync(ctx, { name: PREF });
  }

  private log(line: string): void {
    const t = ((Date.now() - this.startedAt) / 1000).toFixed(2);
    this.logText += '[' + t + '] ' + line + '\n';
    console.info('HDCPOC ' + line);
    this.scroller.scrollEdge(Edge.Bottom);
  }

  private async run(): Promise<void> {
    this.busy = true;
    this.startedAt = Date.now();
    this.logText = '';
    const p = this.prefs();
    p.putSync('port', this.port);
    const b64 = new util.Base64Helper();
    const log = (s: string) => this.log(s);
    let client: HdcClient | undefined;
    try {
      const priS = p.getSync('pri', '') as string;
      const pubS = p.getSync('pub', '') as string;
      const kp = await HdcClient.loadOrCreateKey(
        priS ? b64.decodeSync(priS) : undefined, pubS ? b64.decodeSync(pubS) : undefined, log);
      if (!priS) {
        p.putSync('pri', b64.encodeToStringSync(kp.priKey.getEncoded().data));
        p.putSync('pub', b64.encodeToStringSync(kp.pubKey.getEncoded().data));
      }
      await p.flush();
      client = new HdcClient(kp, log);
      await client.connect(parseInt(this.port));
      await client.authenticate('miu-bridge-poc');
      this.log('AUTH OK');
      await client.exec(this.cmd, (s: string) => {
        this.logText += s;
      });
    } catch (e) {
      this.log('ERROR ' + (e instanceof Error ? e.message : JSON.stringify(e)));
    } finally {
      await client?.close();
      this.busy = false;
    }
  }

  build() {
    Column({ space: 8 }) {
      Text('HDC loopback PoC').fontSize(20).fontWeight(FontWeight.Bold)
      Row({ space: 8 }) {
        TextInput({ placeholder: 'hdcd port', text: this.port })
          .type(InputType.Number).width(140)
          .onChange((v: string) => {
            this.port = v;
          })
        Button(this.busy ? '...' : 'Connect + run')
          .enabled(!this.busy && this.port.length > 0)
          .onClick(() => {
            this.run();
          })
      }
      TextArea({ text: this.cmd })
        .height(80)
        .onChange((v: string) => {
          this.cmd = v;
        })
      Scroll(this.scroller) {
        Text(this.logText).fontSize(12).fontFamily('monospace').width('100%')
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.TopStart)
    }
    .padding(16)
    .width('100%')
    .height('100%')
  }
}
