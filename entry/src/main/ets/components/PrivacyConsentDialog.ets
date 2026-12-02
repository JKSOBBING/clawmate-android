import { UIContext } from '@kit.ArkUI';
import { PrivacyConsent, PRIVACY_REQUIRED_MESSAGE, PRIVACY_VERSION } from '../utils/PrivacyConsent';
import { showToastSafely } from '../utils/PromptSafe';

export const PRIVACY_DECLARATION: string = "聊天、配置和索引保存在此应用的本地存储。云端处理默认开启。使用云端功能时，相关输入和上下文会发送至所选模型服务。体验版内置的鸿蒙 Planner 和 Decider 使用 HTTP 明文传输请求内容和服务凭据。可在“我的 → 模型与智能体”改用 HTTPS 服务。\n\n服务提供方的数据保留规则由该服务决定，本应用无法保证其删除或不留存。不要向不信任的服务发送隐私信息。\n\n拒绝后仍可浏览和编辑本地内容。可在“我的 → 个人与隐私 → 管理云端处理授权”撤回授权。应用将停止新的云端请求，并尝试取消进行中的请求。已发送的数据无法收回。相册和麦克风权限会在使用对应功能时另行申请。\n\n" + '声明版本：' + PRIVACY_VERSION;

// Native ArkUI alert dialog supplies system layout, scrollable body and accessible buttons.
export class PrivacyConsentDialog {
  private static visible: boolean = false;

  static async show(uiContext: UIContext, review: boolean = false): Promise<boolean> {
    if (PrivacyConsentDialog.visible) {
      // Do not queue multiple task executions behind the same consent tap.
      return false;
    }
    PrivacyConsentDialog.visible = true;
    try {
      let context = uiContext.getHostContext();
      if (context === undefined) {
        return false;
      }
      await PrivacyConsent.initialize(context);
      if (!review && PrivacyConsent.isAccepted()) {
        return true;
      }
      return await new Promise<boolean>((resolve) => {
        let choiceMade = false;
        let choose = (accepted: boolean): void => {
          if (choiceMade) {
            return;
          }
          choiceMade = true;
          PrivacyConsent.choose(accepted).then(() => {
            if (!accepted) {
              showToastSafely('已拒绝云端处理，可继续查看本地内容');
            }
            resolve(accepted);
          }).catch(() => {
            showToastSafely('隐私选择保存失败，任务与上传保持关闭，请重试');
            resolve(false);
          });
        };
        uiContext.showAlertDialog({ backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, cornerRadius: 24, 
          title: '隐私声明',
          message: PRIVACY_DECLARATION,
          autoCancel: false,
          alignment: DialogAlignment.Center,
          onWillDismiss: () => {},
          onDidDisappear: () => {
            if (!choiceMade) {
              resolve(false);
            }
          },
          primaryButton: { value: '不同意', action: () => { choose(false); } },
          secondaryButton: { value: '同意', action: () => { choose(true); } }
        });
      });
    } catch (e) {
      showToastSafely(PRIVACY_REQUIRED_MESSAGE);
      return false;
    } finally {
      PrivacyConsentDialog.visible = false;
    }
  }
}
