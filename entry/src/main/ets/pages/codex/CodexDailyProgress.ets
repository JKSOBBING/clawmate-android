import { CodexDelegationSnapshot } from '../../platform/CodexDelegationReceipt';

export const DAILY_SUBJECT_PREFIX: string = '今日选题：';

export function dailyRunIsWriting(run: CodexDelegationSnapshot): boolean {
  return run.status === 'running' && run.submitted && run.turnId.length > 0;
}

export function dailyRunStatus(run: CodexDelegationSnapshot | null): string {
  if (!run) { return '连接 Codex 中'; }
  if (run.status === 'disconnected') { return '连接中断，等待同步'; }
  if (run.status === 'submissionUnknown') { return '请在原电脑确认接单状态'; }
  if (run.status === 'waitingApproval') { return '需要你确认'; }
  if (run.status === 'receiving') { return '正在接收成果'; }
  if (run.status === 'completed') { return '正在整理交付卡片'; }
  if (!run.submitted) { return '正在创建委托'; }
  if (!run.turnId) { return '等待 Codex 确认接单'; }
  return 'Codex 正在办理';
}
