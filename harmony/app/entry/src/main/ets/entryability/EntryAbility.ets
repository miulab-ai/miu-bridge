import { UIAbility, Want, AbilityConstant } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    EntryAbility.takeWant(want);
  }

  onNewWant(want: Want): void {
    EntryAbility.takeWant(want);
  }

  // Development: `aa start -b <bundle> -a EntryAbility --ps server http://127.0.0.1:8789 --ps link 127.0.0.1:9443:none`
  // points the app at a server reached through `hdc rport`. Without them it uses the server it has.
  static takeWant(want: Want): void {
    const server = want.parameters?.['server'];
    const link = want.parameters?.['link'];
    if (server !== undefined) {
      AppStorage.setOrCreate('launchServer', String(server));
    }
    if (link !== undefined) {
      AppStorage.setOrCreate('launchLink', String(link));
    }
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index');
  }

  onForeground(): void {
    hilog.info(0x0000, 'MIUBRIDGE', 'onForeground');
    // The page starts (or checks) the daemon every time the app comes to the front.
    AppStorage.setOrCreate('foregroundSeq', Date.now());
  }
}
