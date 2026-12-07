import { UIAbility, Want, AbilityConstant } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(0x0000, 'HDCPOC', 'onCreate');
    EntryAbility.takeWant(want);
  }

  onNewWant(want: Want): void {
    EntryAbility.takeWant(want);
  }

  // `aa start -b dev.miubridge.hdcpoc -a EntryAbility --ps port 33795 [--ps cmd "..."]` fills the form and runs it.
  static takeWant(want: Want): void {
    const p = want.parameters?.['port'];
    if (p !== undefined) {
      AppStorage.setOrCreate('autoPort', String(p));
      const c = want.parameters?.['cmd'];
      AppStorage.setOrCreate('autoCmd', c !== undefined ? String(c) : '');
      const l = want.parameters?.['loop'];
      AppStorage.setOrCreate('autoLoop', l !== undefined ? Number(l) : 0);
      const b = want.parameters?.['bg'];
      AppStorage.setOrCreate('autoBg', b !== undefined ? String(b) : '');
      // --ps daemon 1 --ps relay host:port --ps token <hex> starts the shell daemon.
      const d = want.parameters?.['daemon'];
      const r = want.parameters?.['relay'];
      const t = want.parameters?.['token'];
      AppStorage.setOrCreate('autoDaemon', d !== undefined ? String(d) : '');
      AppStorage.setOrCreate('autoRelay', r !== undefined ? String(r) : '');
      AppStorage.setOrCreate('autoToken', t !== undefined ? String(t) : '');
      AppStorage.setOrCreate('autoSeq', Date.now());
    }
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index');
  }

  onForeground(): void {
    hilog.info(0x0000, 'HDCPOC', 'onForeground');
  }

  onBackground(): void {
    hilog.info(0x0000, 'HDCPOC', 'onBackground');
  }

  onDestroy(): void {
    hilog.info(0x0000, 'HDCPOC', 'onDestroy');
  }
}
