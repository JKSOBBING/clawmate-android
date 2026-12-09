import Bridge from '@arkui-x.bridge';
import { promptAction } from '@kit.ArkUI';
import { WorkflowCancellation } from '../utils/WorkflowCancellation';

interface AccessState { supported: boolean; helperAvailable: boolean; wirelessPaired: boolean; }

export async function ensureCollectionAccess(cancellation: WorkflowCancellation): Promise<void> {
  const bridge = Bridge.createBridge('ClawMatePlatform');
  while (true) {
    cancellation.throwIfCancelled();
    const state = JSON.parse(await bridge.callMethod('guiCollectionStatus') as string) as AccessState;
    if (!state.supported) { throw new Error('界面采集需要 Android 14 或更高版本'); }
    if (state.helperAvailable) { return; }
    const message = state.wirelessPaired ?
      '请开启系统无线调试，再用已保存的配对连接本机后台屏。' :
      '首次连接请打开无线连接助手，按提示完成系统配置和自动配对。';
    const buttons: promptAction.Button[] = [
      { text: '取消任务', color: $r('app.color.ui_text_secondary') },
      { text: state.wirelessPaired ? '自动连接' : '自动配对', color: $r('app.color.ui_accent_blue') }
    ];
    const choice = await promptAction.showDialog({ title: '连接采集后台屏', message: message, buttons: buttons })
      .catch((): promptAction.ShowDialogSuccessResponse => { return { index: -1 }; });
    if (choice.index <= 0) { cancellation.cancel(); cancellation.throwIfCancelled(); }
    cancellation.throwIfCancelled();
    const ticket = await bridge.callMethod('guiWirelessAutoSetup') as string;
    const deadline = Date.now() + 300000;
    while (true) {
      cancellation.throwIfCancelled();
      if (Date.now() > deadline) { throw new Error('设置已超时，请回到任务页重试'); }
      await new Promise<void>((resolve): void => { setTimeout(resolve, 350); });
      const result = await bridge.callMethod('guiWirelessSetupResult', ticket) as string;
      if (result === 'waiting') { continue; }
      if (result !== 'ready') { cancellation.cancel(); cancellation.throwIfCancelled(); }
      break;
    }
  }
}
