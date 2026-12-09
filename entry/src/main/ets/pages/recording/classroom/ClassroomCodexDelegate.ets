import { UIContext } from '@kit.ArkUI';
import { PrivacyConsentDialog } from '../../../components/PrivacyConsentDialog';
import { CodexConfirm } from '../../../platform/CodexConfirm';
import { CodexDelegationReceipt } from '../../../platform/CodexDelegationReceipt';
import { MeetingRecord } from '../../../platform/MeetingTypes';
import { AiServiceAccess } from '../../../utils/AiServiceAccess';
import { PrivacyConsent } from '../../../utils/PrivacyConsent';
import { VerifiedCodexTarget, pickCodexChatTarget, validateConfiguredCodexTarget } from '../../codex/CodexChatTargetPicker';
import { ClassroomCodexPurpose, ClassroomCodexScope, classroomReceiptSession, prepareClassroomCodexDraft }
  from './ClassroomCodexMaterials';

export interface ClassroomCodexAction {
  scope: ClassroomCodexScope;
  selection: string[];
  purpose: ClassroomCodexPurpose;
  loadMeeting: (id: string) => Promise<MeetingRecord>;
  ensureCurrent: () => void;
  record: (id: string) => void;
}

/** Save the run id in the class catalog before any upload or remote turn can start. */
export async function delegateClassroom(ui: UIContext, action: ClassroomCodexAction): Promise<boolean> {
  action.ensureCurrent();
  AiServiceAccess.requireAllowed();
  if (!await PrivacyConsentDialog.show(ui)) { return false; }
  const ensureCurrent = (): void => {
    action.ensureCurrent();
    AiServiceAccess.requireAllowed();
    PrivacyConsent.requireAccepted();
  };
  ensureCurrent();
  const draft = await prepareClassroomCodexDraft(action.scope, action.selection, action.purpose, action.loadMeeting, ensureCurrent);
  let target = await pickCodexChatTarget(ui, draft.preview, 0, false, true);
  ensureCurrent();
  if (target?.fromDefault === true) {
    let verified: VerifiedCodexTarget | null = null;
    try { verified = await validateConfiguredCodexTarget(target); }
    catch (error) {
      ensureCurrent();
      target = await pickCodexChatTarget(ui, draft.preview, 0, false, true,
        (error as Error).message || '默认 Codex 目标暂不可用');
    }
    ensureCurrent();
    if (verified !== null && target !== null) {
      const confirmation = verified.label + '\n\n' + draft.preview + '\n\n成果将保存到当前课程或课时。';
      if (!await CodexConfirm.ask(ui, '确认发送课堂资料', confirmation, '取消', '开始委托')) { return false; }
      target.origin = verified.origin;
    }
  }
  ensureCurrent();
  if (!target) { return false; }
  if (!target.origin) { throw new Error('请重新确认发送课堂资料的电脑地址'); }
  const sessionId = classroomReceiptSession(action.scope.id);
  const id = await CodexDelegationReceipt.reserveClassroom({
    task: draft.task, title: draft.title, sessionId: sessionId,
    connectionId: target.connectionId, workspaceId: target.workspaceId,
    expectedOrigin: target.origin, model: target.settings?.model || '', effort: target.settings?.effort || '',
    classroomSelection: draft.selection
  }, ensureCurrent);
  try {
    ensureCurrent();
    action.record(id);
  } catch (error) {
    await CodexDelegationReceipt.forget(id, sessionId).catch((): boolean => false);
    throw error as Error;
  }
  ensureCurrent();
  if (!await CodexDelegationReceipt.start(id, sessionId)) {
    throw new Error('委托已保存，请在下方任务卡片发送');
  }
  return true;
}
