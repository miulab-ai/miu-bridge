// Background watchdog using a LOCATION continuous task (same mechanism ClashBox uses on HarmonyOS).
// HarmonyOS freezes a normal app ~5 s after it leaves the front, and revokes DATA_TRANSFER after 10 min
// without progress. Keeping low-power location subscribed satisfies the LOCATION continuous task check
// so the app can stay awake in the background and restart the shell daemon if it ever drops.
import { abilityAccessCtrl, bundleManager, common, Permissions, wantAgent } from '@kit.AbilityKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { geoLocationManager } from '@kit.LocationKit';

export class KeepAlive {
  active: boolean = false;
  lastError: string = '';
  private timer: number = -1;
  private locCb: ((loc: geoLocationManager.Location) => void) | null = null;
  private cancelCb: ((info: backgroundTaskManager.ContinuousTaskCancelInfo) => void) | null = null;
  private suspendCb: ((info: backgroundTaskManager.ContinuousTaskSuspendInfo) => void) | null = null;

  private hasPermission(perm: Permissions): boolean {
    try {
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
      const tokenId = info.appInfo.accessTokenId;
      return abilityAccessCtrl.createAtManager().checkAccessTokenSync(tokenId, perm) ===
        abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
    } catch (e) {
      return false;
    }
  }

  async ensurePermissions(ctx: common.UIAbilityContext, log: (s: string) => void): Promise<boolean> {
    const at = abilityAccessCtrl.createAtManager();
    const fgPerms: Permissions[] = [
      'ohos.permission.APPROXIMATELY_LOCATION',
      'ohos.permission.LOCATION',
    ];
    try {
      const r = await at.requestPermissionsFromUser(ctx, fgPerms);
      const approxGranted = r.authResults[0] === 0;
      if (!approxGranted) {
        log('keepalive: foreground location denied, opening settings');
        const sr = await at.requestPermissionOnSetting(ctx, fgPerms);
        if (sr[0] !== abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED) {
          this.lastError = 'location_denied';
          return false;
        }
      }
    } catch (e) {
      log('keepalive: fg permission error ' + JSON.stringify(e));
      this.lastError = 'location_denied';
      return false;
    }

    if (!this.hasPermission('ohos.permission.LOCATION_IN_BACKGROUND')) {
      try {
        log('keepalive: requesting background location in settings');
        const bg = await at.requestPermissionOnSetting(ctx, ['ohos.permission.LOCATION_IN_BACKGROUND']);
        const granted = bg[0] === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
        log('keepalive: background location ' + (granted ? 'granted' : 'not granted'));
      } catch (e) {
        log('keepalive: background location prompt error ' + JSON.stringify(e));
      }
    }
    return true;
  }

  async start(ctx: common.UIAbilityContext, onTick: () => void, log: (s: string) => void,
    promptPerms: boolean): Promise<boolean> {
    if (this.active) {
      return true;
    }
    this.lastError = '';
    if (promptPerms) {
      const ok = await this.ensurePermissions(ctx, log);
      if (!ok) {
        return false;
      }
    } else if (!this.hasPermission('ohos.permission.APPROXIMATELY_LOCATION')) {
      this.lastError = 'location_denied';
      log('keepalive: missing location permission, not auto-starting');
      return false;
    }

    try {
      const agent = await wantAgent.getWantAgent({
        wants: [{ bundleName: ctx.abilityInfo.bundleName, abilityName: ctx.abilityInfo.name }],
        operationType: wantAgent.OperationType.START_ABILITY,
        requestCode: 0,
        wantAgentFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG],
      });
      await backgroundTaskManager.startBackgroundRunning(ctx, backgroundTaskManager.BackgroundMode.LOCATION, agent);
      log('keepalive: LOCATION continuous task started');
    } catch (e) {
      this.lastError = 'task_failed';
      log('keepalive: startBackgroundRunning failed ' + JSON.stringify(e));
      return false;
    }

    this.cancelCb = (info: backgroundTaskManager.ContinuousTaskCancelInfo) => {
      log('keepalive: continuous task canceled reason=' + info.reason);
      this.cleanupLocal(log);
    };
    this.suspendCb = (info: backgroundTaskManager.ContinuousTaskSuspendInfo) => {
      log('keepalive: continuous task suspend ' + JSON.stringify(info));
    };
    try {
      backgroundTaskManager.on('continuousTaskCancel', this.cancelCb);
      backgroundTaskManager.on('continuousTaskSuspend', this.suspendCb);
    } catch (e) {
      log('keepalive: event hook skipped ' + JSON.stringify(e));
    }

    this.locCb = (_loc: geoLocationManager.Location) => {
      // Location updates are discarded immediately; subscription exists only to keep the LOCATION task active.
    };
    try {
      const req: geoLocationManager.LocationRequest = {
        priority: geoLocationManager.LocationRequestPriority.LOW_POWER,
        timeInterval: 30,
        distanceInterval: 0,
      };
      geoLocationManager.on('locationChange', req, this.locCb);
      log('keepalive: low-power location subscribed (30s)');
    } catch (e) {
      log('keepalive: location subscribe failed ' + JSON.stringify(e));
      // Keep the continuous task running if it succeeded; the OS event will tell us if it suspends.
    }

    this.active = true;
    clearInterval(this.timer);
    this.timer = setInterval(() => {
      onTick();
    }, 45000);
    return true;
  }

  private cleanupLocal(log: (s: string) => void): void {
    clearInterval(this.timer);
    this.timer = -1;
    if (this.locCb) {
      try {
        geoLocationManager.off('locationChange', this.locCb);
      } catch (e) {
        log('keepalive: location off ignored');
      }
      this.locCb = null;
    }
    if (this.cancelCb) {
      try {
        backgroundTaskManager.off('continuousTaskCancel', this.cancelCb);
      } catch (e) {
        // ignore
      }
      this.cancelCb = null;
    }
    if (this.suspendCb) {
      try {
        backgroundTaskManager.off('continuousTaskSuspend', this.suspendCb);
      } catch (e) {
        // ignore
      }
      this.suspendCb = null;
    }
    this.active = false;
  }

  async stop(ctx: common.UIAbilityContext, log: (s: string) => void): Promise<void> {
    this.cleanupLocal(log);
    try {
      await backgroundTaskManager.stopBackgroundRunning(ctx);
      log('keepalive: stopped');
    } catch (e) {
      // ignore if not running
    }
  }
}
