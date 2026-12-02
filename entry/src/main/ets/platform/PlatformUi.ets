import Bridge from '@arkui-x.bridge';
export class PlatformUi {
  static async clearFocus(): Promise<void> { await Bridge.createBridge('ClawMatePlatform').callMethod('clearFocus'); }
  static async keyboardHeight(): Promise<number> { return await Bridge.createBridge('ClawMatePlatform').callMethod('keyboardHeight') as number; }
}
