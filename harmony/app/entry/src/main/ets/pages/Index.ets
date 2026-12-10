import { common } from '@kit.AbilityKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { promptAction } from '@kit.ArkUI';
import { Bridge, Step, AppInfo } from '../bridge/Bridge';

/** What the page shows, copied from the Bridge on every change so the whole page re-renders. */
interface StepArgs {
  title: Resource;
  body: Resource | string;
  step: Step;
  last: boolean;
}

class View {
  debugging: Step = Step.IDLE;
  debuggingDetail: string = '';
  permit: Step = Step.IDLE;
  permitDetail: string = '';
  pairing: Step = Step.IDLE;
  pairingDetail: string = '';
  daemon: Step = Step.IDLE;
  daemonDetail: string = '';
  online: boolean = false;
  busy: boolean = false;
  keepAlive: boolean = false;
  keepAliveActive: boolean = false;
  keepAliveError: string = '';
  mcpUrl: string = '';
  token: string = '';
  server: string = '';
  handedOff: string = '';
  blocked: string[] = [];
  logText: string = '';
}

@Entry
@Component
struct Index {
  @State v: View = new View();
  @State showLog: boolean = false;
  @State showApps: boolean = false;
  @State apps: AppInfo[] = [];
  @State chosen: string[] = [];
  @State appsLoading: boolean = false;
  @StorageProp('foregroundSeq') @Watch('onForeground') foregroundSeq: number = 0;
  private bridge: Bridge = new Bridge(getContext(this) as common.UIAbilityContext);
  private poller: number = -1;

  aboutToAppear(): void {
    this.bridge.onChange = () => this.sync();
    this.sync();
    this.onForeground();
  }

  aboutToDisappear(): void {
    clearInterval(this.poller);
  }

  onForeground(): void {
    const server = AppStorage.get<string>('launchServer') ?? '';
    const link = AppStorage.get<string>('launchLink');
    if (server || link !== undefined) {
      this.bridge.configure(server, link ?? this.bridge.linkOverride);
    }
    this.bridge.start();
    clearInterval(this.poller);
    // While the app is in front, show whether the daemon is linked; it is frozen in the background anyway.
    this.poller = setInterval(() => {
      this.bridge.refresh();
    }, 4000);
  }

  private sync(): void {
    const b = this.bridge;
    const v = new View();
    v.debugging = b.debugging.step;
    v.debuggingDetail = b.debugging.detail;
    v.permit = b.permit.step;
    v.permitDetail = b.permit.detail;
    v.pairing = b.pairing.step;
    v.pairingDetail = b.pairing.detail;
    v.daemon = b.daemon.step;
    v.daemonDetail = b.daemon.detail;
    v.online = b.status?.online ?? false;
    v.busy = b.busy;
    v.keepAlive = b.keepAliveEnabled;
    v.keepAliveActive = b.keepAliveActive;
    v.keepAliveError = b.keepAliveError;
    v.mcpUrl = b.mcpUrl;
    v.token = b.token;
    v.server = b.server;
    v.handedOff = b.status?.handedOff ?? '';
    v.blocked = b.status?.blocked ?? [];
    v.logText = b.logText;
    this.v = v;
  }

  private str(r: Resource, n?: number): string {
    const rm = getContext(this).resourceManager;
    return n === undefined ? rm.getStringSync(r.id) : rm.getStringSync(r.id, n);
  }

  private copy(text: string): void {
    const data = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
    pasteboard.getSystemPasteboard().setData(data).then(() => {
      promptAction.showToast({ message: this.str($r('app.string.copied')) });
    });
  }

  private async openApps(): Promise<void> {
    this.showApps = true;
    this.appsLoading = true;
    this.chosen = [...this.v.blocked];
    try {
      this.apps = await this.bridge.listApps();
    } catch (e) {
      this.bridge.log('app list failed: ' + (e instanceof Error ? e.message : JSON.stringify(e)));
    } finally {
      this.appsLoading = false;
    }
  }

  // ---- pieces ----

  // One object literal: ArkUI then passes it by reference, so the row follows state changes.
  @Builder
  stepRow(a: StepArgs) {
    Row({ space: 12 }) {
      Stack() {
        if (a.step === Step.WORKING) {
          LoadingProgress().width(22).height(22).color($r('app.color.accent'))
        } else {
          Text(a.step === Step.DONE ? '✓' : a.step === Step.FAILED ? '!' : '')
            .fontSize(13).fontWeight(FontWeight.Bold)
            .fontColor(a.step === Step.FAILED ? $r('app.color.warn') : $r('app.color.accent'))
        }
      }
      .width(26).height(26).borderRadius(13)
      .backgroundColor(a.step === Step.DONE ? $r('app.color.accent_soft') : a.step === Step.FAILED ? $r('app.color.warn_soft') : $r('app.color.bg'))

      Column({ space: 2 }) {
        Text(a.title).fontSize(15).fontWeight(FontWeight.Medium).fontColor($r('app.color.text'))
        Text(a.body).fontSize(13).fontColor(a.step === Step.FAILED ? $r('app.color.warn') : $r('app.color.muted'))
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
    }
    .alignItems(VerticalAlign.Top)
    .padding({ top: 12, bottom: 12 })
    .border(a.last ? {} : { width: { bottom: 1 }, color: $r('app.color.line') })
  }

  @Styles
  cardBox() {
    .width('100%')
    .padding(16)
    .borderRadius(16)
    .backgroundColor($r('app.color.card'))
  }

  @Builder
  sectionTitle(title: Resource) {
    Text(title).fontSize(13).fontColor($r('app.color.muted')).fontWeight(FontWeight.Medium)
      .margin({ bottom: 4 })
  }

  private debuggingBody(): Resource | string {
    return this.v.debugging === Step.FAILED ? $r('app.string.step_debugging_fail') : $r('app.string.step_debugging_body');
  }

  private permitBody(): Resource | string {
    if (this.v.permit === Step.WORKING && this.v.permitDetail === 'dialog') {
      return $r('app.string.step_permit_wait');
    }
    return this.v.permit === Step.FAILED ? $r('app.string.step_permit_fail') : $r('app.string.step_permit_body');
  }

  private pairingBody(): Resource | string {
    return this.v.pairing === Step.FAILED ? this.v.pairingDetail : $r('app.string.step_pairing_body');
  }

  private daemonBody(): Resource | string {
    if (this.v.daemon === Step.WORKING && this.v.daemonDetail === 'linking') {
      return $r('app.string.step_daemon_linking');
    }
    if (this.v.daemon === Step.FAILED) {
      return this.v.daemonDetail === 'offline' ? $r('app.string.step_daemon_offline') : this.v.daemonDetail;
    }
    return $r('app.string.step_daemon_body');
  }

  @Builder
  appsSheet() {
    Column({ space: 12 }) {
      Row() {
        Text($r('app.string.section_apps')).fontSize(18).fontWeight(FontWeight.Medium).layoutWeight(1)
          .fontColor($r('app.color.text'))
        Button($r('app.string.apps_save'))
          .enabled(!this.appsLoading)
          .backgroundColor($r('app.color.accent'))
          .onClick(async () => {
            if (await this.bridge.setBlocked(this.chosen)) {
              this.showApps = false;
            }
          })
      }
      .width('100%')

      if (this.appsLoading) {
        Row({ space: 8 }) {
          LoadingProgress().width(20).height(20)
          Text($r('app.string.apps_loading')).fontColor($r('app.color.muted'))
        }
      } else {
        List() {
          ForEach(this.apps, (a: AppInfo) => {
            ListItem() {
              Row() {
                Column() {
                  Text(a.label).fontSize(15).fontColor($r('app.color.text'))
                  Text(a.bundleName).fontSize(11).fontColor($r('app.color.muted'))
                }
                .alignItems(HorizontalAlign.Start)
                .layoutWeight(1)

                Toggle({ type: ToggleType.Checkbox, isOn: this.chosen.includes(a.bundleName) })
                  .onChange((on: boolean) => {
                    const rest = this.chosen.filter((b: string) => b !== a.bundleName);
                    this.chosen = on ? [...rest, a.bundleName] : rest;
                  })
              }
              .padding({ top: 8, bottom: 8 })
            }
          }, (a: AppInfo) => a.bundleName)
        }
        .layoutWeight(1)
        .divider({ strokeWidth: 1, color: $r('app.color.line') })
      }
    }
    .padding(16)
    .height('100%')
    .backgroundColor($r('app.color.card'))
  }

  build() {
    Scroll() {
      Column({ space: 14 }) {
        // header
        Column({ space: 6 }) {
          Text($r('app.string.app_name')).fontSize(28).fontWeight(FontWeight.Bold).fontColor($r('app.color.text'))
          Text($r('app.string.tagline')).fontSize(14).fontColor($r('app.color.muted'))
          Row({ space: 8 }) {
            Circle().width(10).height(10)
              .fill(this.v.online ? $r('app.color.accent') : this.v.busy ? $r('app.color.muted') : $r('app.color.warn'))
            Text(this.v.online ? $r('app.string.status_online') :
              this.v.busy ? $r('app.string.status_working') : $r('app.string.status_setup'))
              .fontSize(14).fontWeight(FontWeight.Medium).fontColor($r('app.color.text'))
          }
          .padding({ left: 12, right: 12, top: 8, bottom: 8 })
          .borderRadius(20)
          .backgroundColor(this.v.online ? $r('app.color.accent_soft') : $r('app.color.card'))
          .margin({ top: 6 })
        }
        .alignItems(HorizontalAlign.Start)
        .width('100%')
        .padding({ top: 24, bottom: 4 })

        if (this.v.handedOff) {
          Text($r('app.string.handed_off'))
            .fontSize(14).fontColor($r('app.color.warn'))
            .padding(14).borderRadius(14).width('100%')
            .backgroundColor($r('app.color.warn_soft'))
        }

        // setup steps
        Column({ space: 4 }) {
          this.sectionTitle($r('app.string.section_setup'))
          this.stepRow({ title: $r('app.string.step_debugging'), body: this.debuggingBody(), step: this.v.debugging, last: false })
          this.stepRow({ title: $r('app.string.step_permit'), body: this.permitBody(), step: this.v.permit, last: false })
          this.stepRow({ title: $r('app.string.step_pairing'), body: this.pairingBody(), step: this.v.pairing, last: false })
          this.stepRow({ title: $r('app.string.step_daemon'), body: this.daemonBody(), step: this.v.daemon, last: true })
          if (!this.v.online && !this.v.busy) {
            Button($r('app.string.retry'))
              .width('100%').margin({ top: 8 })
              .backgroundColor($r('app.color.accent'))
              .onClick(() => {
                this.bridge.start();
              })
          }
        }
        .alignItems(HorizontalAlign.Start)
        .cardBox()

        // connect
        if (this.v.mcpUrl) {
          Column({ space: 4 }) {
            this.sectionTitle($r('app.string.section_connect'))
            Text($r('app.string.connect_body')).fontSize(14).fontColor($r('app.color.text'))
            Button($r('app.string.connect_copy_guide'))
              .width('100%').margin({ top: 10 })
              .backgroundColor($r('app.color.accent'))
              .onClick(() => this.copy(this.bridge.guideText()))
            Row({ space: 8 }) {
              Column() {
                Text($r('app.string.connect_token')).fontSize(12).fontColor($r('app.color.muted'))
                Text('••••••••' + this.v.token.slice(-4)).fontSize(15).fontColor($r('app.color.text'))
              }
              .alignItems(HorizontalAlign.Start)
              .layoutWeight(1)

              Button($r('app.string.connect_new_token'))
                .fontSize(13)
                .backgroundColor($r('app.color.bg')).fontColor($r('app.color.text'))
                .onClick(async () => {
                  if (await this.bridge.newToken()) {
                    promptAction.showToast({ message: this.str($r('app.string.connect_new_token_done')) });
                  }
                })
              Button('⧉')
                .backgroundColor($r('app.color.bg')).fontColor($r('app.color.text'))
                .onClick(() => this.copy(this.v.token))
            }
            .width('100%')
            .padding(12)
            .margin({ top: 8 })
            .borderRadius(12)
            .backgroundColor($r('app.color.bg'))

            Text($r('app.string.connect_warning')).fontSize(12).fontColor($r('app.color.muted')).margin({ top: 6 })
          }
          .alignItems(HorizontalAlign.Start)
          .cardBox()
        }

        // apps closed to agents
        if (this.v.mcpUrl) {
          Column({ space: 4 }) {
            this.sectionTitle($r('app.string.section_apps'))
            Text($r('app.string.apps_body')).fontSize(14).fontColor($r('app.color.text'))
            Row() {
              Text(this.v.blocked.length === 0 ? this.str($r('app.string.apps_none')) :
                this.str($r('app.string.apps_count'), this.v.blocked.length))
                .fontSize(14).fontColor($r('app.color.muted')).layoutWeight(1)
              Button($r('app.string.apps_edit'))
                .fontSize(13)
                .backgroundColor($r('app.color.bg')).fontColor($r('app.color.text'))
                .onClick(() => {
                  this.openApps();
                })
            }
            .width('100%')
            .margin({ top: 8 })
          }
          .alignItems(HorizontalAlign.Start)
          .cardBox()
        }

        // background watchdog (location continuous task)
        Column({ space: 6 }) {
          this.sectionTitle($r('app.string.section_keepalive'))
          Row({ space: 12 }) {
            Column({ space: 2 }) {
              Text($r('app.string.keepalive_title')).fontSize(15).fontWeight(FontWeight.Medium).fontColor($r('app.color.text'))
              if (this.v.keepAliveActive) {
                Text($r('app.string.keepalive_active')).fontSize(12).fontColor($r('app.color.accent'))
              } else if (this.v.keepAliveError === 'location_denied') {
                Text($r('app.string.keepalive_denied')).fontSize(12).fontColor($r('app.color.warn'))
              }
            }
            .alignItems(HorizontalAlign.Start)
            .layoutWeight(1)

            Toggle({ type: ToggleType.Switch, isOn: this.v.keepAlive })
              .selectedColor($r('app.color.accent'))
              .onChange((on: boolean) => {
                if (on !== this.v.keepAlive) {
                  this.bridge.setKeepAlive(on);
                }
              })
          }
          .width('100%')

          Text($r('app.string.keepalive_body')).fontSize(13).fontColor($r('app.color.muted'))
        }
        .alignItems(HorizontalAlign.Start)
        .cardBox()

        // notes
        Column({ space: 4 }) {
          this.sectionTitle($r('app.string.section_notes'))
          Text($r('app.string.note_screen')).fontSize(14).fontColor($r('app.color.text'))
          Text($r('app.string.note_handoff')).fontSize(14).fontColor($r('app.color.text')).margin({ top: 6 })
          Text($r('app.string.note_restart')).fontSize(14).fontColor($r('app.color.text')).margin({ top: 6 })
        }
        .alignItems(HorizontalAlign.Start)
        .cardBox()

        // service and log
        Column({ space: 8 }) {
          if (this.v.online) {
            Button($r('app.string.stop'))
              .width('100%')
              .backgroundColor($r('app.color.card')).fontColor($r('app.color.warn'))
              .onClick(() => {
                this.bridge.stopDaemon();
              })
            Text($r('app.string.stop_body')).fontSize(12).fontColor($r('app.color.muted'))
          }
          Text(this.v.server).fontSize(12).fontColor($r('app.color.muted'))
          Text($r('app.string.log')).fontSize(13).fontColor($r('app.color.accent'))
            .onClick(() => {
              this.showLog = !this.showLog;
            })
          if (this.showLog) {
            Text(this.v.logText).fontSize(11).fontFamily('monospace').fontColor($r('app.color.muted'))
              .width('100%').copyOption(CopyOptions.LocalDevice)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .width('100%')
        .padding({ bottom: 32 })
      }
      .padding({ left: 16, right: 16 })
    }
    .width('100%')
    .height('100%')
    .align(Alignment.Top)
    .backgroundColor($r('app.color.bg'))
    .bindSheet($$this.showApps, this.appsSheet(), { height: SheetSize.LARGE, dragBar: true })
  }
}
