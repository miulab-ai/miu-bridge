import { UIAbility, Want, AbilityConstant } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(0x0000, 'HDCPOC', 'onCreate');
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
