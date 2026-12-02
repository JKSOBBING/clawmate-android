import { UIContext } from '@kit.ArkUI';
import Bridge from '@arkui-x.bridge';
import { PRIVACY_DECLARATION } from '../components/PrivacyConsentDialog';
import { AiServiceAccess, HUAWEI_ACCOUNT_SESSION_KEY } from '../utils/AiServiceAccess';
import { PrivacyConsent } from '../utils/PrivacyConsent';
import { showToastSafely } from '../utils/PromptSafe';
import { SettingsStore } from './SettingsStore';

const PRIVACY_POLICY_URL: string =
  'https://agreement-drcn.hispace.dbankcloud.cn/index.html?ver=2&lang=zh-Hans-CN&agreementId=2069956295837932224';

export class AndroidPrivacyPolicy {
  static async open(): Promise<void> {
    try { await Bridge.createBridge('ClawMatePlatform').callMethod('openUrl', PRIVACY_POLICY_URL); }
    catch (error) { showToastSafely('暂时无法打开隐私政策，请稍后重试'); }
  }

  static reviewConsent(ui: UIContext): void {
    const allowed = AiServiceAccess.isAllowed() && PrivacyConsent.isAccepted();
    ui.showAlertDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, cornerRadius: 24, 
      title: '云端处理授权',
      message: PRIVACY_DECLARATION,
      autoCancel: true,
      primaryButton: { value: '关闭', action: () => {} },
      secondaryButton: {
        value: allowed ? '撤回云端处理授权' : '同意云端处理',
        action: () => { AndroidPrivacyPolicy.setAllowed(!allowed); }
      }
    });
  }

  private static async setAllowed(allowed: boolean): Promise<void> {
    try {
      if (!allowed) { AppStorage.setOrCreate(HUAWEI_ACCOUNT_SESSION_KEY, false); }
      try {
        await PrivacyConsent.choose(allowed);
        AppStorage.setOrCreate(HUAWEI_ACCOUNT_SESSION_KEY, allowed);
      } finally {
        SettingsStore.save();
      }
      showToastSafely(allowed ? '已同意云端处理' : '已撤回云端处理授权');
    } catch (error) {
      AppStorage.setOrCreate(HUAWEI_ACCOUNT_SESSION_KEY, false);
      showToastSafely('隐私选择保存失败，请重试');
    }
  }
}
