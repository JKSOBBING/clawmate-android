import { util } from '@kit.ArkTS';
import fs from '@ohos.file.fs';
import { DataManagerFacade } from '../../../datamanager/DataManagerFacade';
import { DataManagerStorage } from '../../../datamanager/DataManagerStorage';
import { CodexDelegationReceipt, CodexDelegationSnapshot } from '../../../platform/CodexDelegationReceipt';
import { currentLocalDateKey, formatLocalDateKey } from '../../../utils/DateUtils';
import { AiServiceAccess } from '../../../utils/AiServiceAccess';
import { PrivacyConsent } from '../../../utils/PrivacyConsent';
import { CodexCredentialStore } from '../../codex/CodexCredentialStore';
import { validCodexChatRunId } from '../../codex/CodexChatTypes';
import { CodexAnswer, CodexLocalArtifact } from '../../codex/CodexTypes';
import { configuredCodexTarget, validateConfiguredCodexTarget } from '../../codex/CodexChatTargetPicker';
import { DailyContent, DailySource, dailyIssueRequest, parseDailyContent, dailyReadableReply } from './DailyIssueContent';
import { dailyLinkFile } from './DailyIssueLinks';
import { dailyIssueSources } from './DailyIssueSources';

type IssueState = 'preparing' | 'pending' | 'failed' | 'ready';
export interface DailyIssue {
  id: string;
  day: string;
  runId: string;
  state: IssueState;
  error: string;
  archived: boolean;
  checked: number[];
  sources: DailySource[];
  content: DailyContent | null;
  cover: string;
  revision: number;
}

export const DAILY_ISSUE_REVISION = 'dailyIssueRevision';

function canConnect(): boolean {
  return AiServiceAccess.isAllowed() && PrivacyConsent.isAccepted();
}

function requireConnection(): void {
  AiServiceAccess.requireAllowed();
  PrivacyConsent.requireAccepted();
}

function fileReceived(file: CodexLocalArtifact): boolean { return file.localPath.length > 0; }

@Observed
export class DailyIssueDesk {
  private static instance: DailyIssueDesk | null = null;
  static shared(): DailyIssueDesk {
    if (DailyIssueDesk.instance === null) { DailyIssueDesk.instance = new DailyIssueDesk(); }
    return DailyIssueDesk.instance;
  }

  entries: DailyIssue[] = [];
  today: string = currentLocalDateKey();
  private root: string = '';
  private storage: DataManagerStorage = new DataManagerStorage();
  private snapshots: Map<string, CodexDelegationSnapshot> = new Map();
  private operations: Set<string> = new Set();
  private timers: Map<string, number> = new Map();
  private lastForeground: number = -1;
  private foreground: boolean = true;

  restore(filesDir: string): void {
    this.updateDay();
    if (!filesDir || this.root === filesDir + '/daily-issues') { return; }
    this.root = filesDir + '/daily-issues';
    const rows: DailyIssue[] = [];
    for (const id of this.storage.listDir(this.root)) {
      if (!validCodexChatRunId(id)) { continue; }
      if (this.storage.exists(this.dir(id) + '/removed')) { this.storage.removeTree(this.dir(id)); continue; }
      const item = this.readIssue(id);
      if (item) { rows.push(item); }
    }
    this.entries = rows.sort((a: DailyIssue, b: DailyIssue): number => b.day.localeCompare(a.day));
    this.changed();
  }

  updateDay(): void {
    const day = currentLocalDateKey();
    if (this.today !== day) { this.today = day; this.changed(); }
  }

  private dir(id: string): string {
    if (!this.root || !validCodexChatRunId(id)) { throw new Error('每日一事尚未就绪'); }
    return this.root + '/' + id;
  }

  private owner(id: string): string { return 'daily:' + id; }

  private readIssue(id: string): DailyIssue | null {
    const item = this.storage.readJson<DailyIssue | null>(this.dir(id) + '/issue.json', null);
    return item?.id === id && /^\d{4}-\d{2}-\d{2}$/.test(item.day) &&
      (!item.runId || validCodexChatRunId(item.runId)) && Array.isArray(item.sources) && Array.isArray(item.checked) ? item : null;
  }

  find(id: string): DailyIssue | undefined { return this.entries.find(item => item.id === id); }
  working(id: string): boolean { return this.operations.has(id) || this.snapshots.get(id)?.busy === true; }
  run(item: DailyIssue): CodexDelegationSnapshot | null {
    const snapshot = this.snapshots.get(item.id);
    return snapshot?.id === item.runId ? snapshot : null;
  }

  private changed(): void {
    AppStorage.setOrCreate(DAILY_ISSUE_REVISION, (AppStorage.get<number>(DAILY_ISSUE_REVISION) || 0) + 1);
  }

  private put(item: DailyIssue): void {
    item.revision = (item.revision || 0) + 1;
    this.storage.writeJsonAtomic(this.dir(item.id) + '/issue.json', item);
    this.entries = [item].concat(this.entries.filter(other => other.id !== item.id))
      .sort((a: DailyIssue, b: DailyIssue): number => b.day.localeCompare(a.day));
    this.changed();
  }

  private edit(id: string, action: (item: DailyIssue) => void): void {
    const item = this.readIssue(id);
    if (!item) { return; }
    const before = JSON.stringify(item);
    action(item);
    if (JSON.stringify(item) !== before) { this.put(item); }
  }

  async generate(facade: DataManagerFacade, retryId: string = '', selectedDay: string = ''): Promise<void> {
    requireConnection();
    const target = configuredCodexTarget();
    if (!target || !target.settings?.model) { throw new Error('请先在 Codex 页设置默认配置'); }
    this.updateDay();
    const day = selectedDay || this.today;
    if (!/^\d{4}-\d{2}-\d{2}$/.test(day) || day > this.today ||
      formatLocalDateKey(new Date(day + 'T12:00:00')) !== day) { throw new Error('请选择今天或之前的有效日期'); }
    const old = retryId ? this.find(retryId) : this.entries.find(row => row.day === day);
    if (retryId && (!old || old.day !== day)) { return; }
    if (old && (!retryId || old.state !== 'failed' || this.working(old.id))) { return; }
    const item: DailyIssue = { id: old?.id || util.generateRandomUUID(true), day: day, revision: old?.revision || 0,
      runId: '', state: 'preparing', error: '', archived: false, checked: [], sources: [], content: null, cover: '' };
    this.operations.add(item.id);
    let persisted = false;
    try {
      this.put(item);
      persisted = true;
      if (old?.runId) {
        if (!await CodexDelegationReceipt.forget(old.runId, this.owner(item.id))) {
          item.runId = old.runId;
          this.put(item);
          throw new Error('无法清理上一条委托，请稍后重试');
        }
      }
      this.snapshots.delete(item.id);
      const sources = await dailyIssueSources(facade, item.day);
      requireConnection();
      await validateConfiguredCodexTarget(target);
      const connection = (await CodexCredentialStore.list()).find(value => value.id === target.connectionId);
      if (!connection) { throw new Error('默认电脑已移除，请重新设置 Codex'); }
      const recent = this.entries.filter(row => row.day < item.day && row.content && row.content.kind !== 'comic')
        .slice(0, 6).map(row => {
          const labels = Array.from(new Set<string>(row.sources.filter(source => !source.label.startsWith('个人记忆'))
            .map(source => source.label.split(' · ')[0]))).slice(0, 2).join('、');
          return row.day + (row.archived ? ' 已完成 ' : ' 已交付 ') + (labels ? '（' + labels.slice(0, 32) + '）' : '') +
            row.content!.title;
        });
      requireConnection();
      const request = dailyIssueRequest(item.day, sources, recent, target.settings.model, target.settings.effort);
      const runId = await CodexDelegationReceipt.reserve({
        task: request.task, sessionId: this.owner(item.id), connectionId: target.connectionId,
        workspaceId: target.workspaceId, model: target.settings.model, effort: target.settings.effort, expectedOrigin: connection.origin
      });
      try {
        item.runId = runId;
        item.sources = request.sources;
        item.state = 'pending';
        this.put(item);
      } catch (error) {
        await CodexDelegationReceipt.forget(runId, this.owner(item.id));
        throw error as Error;
      }
      requireConnection();
      if (!await CodexDelegationReceipt.start(runId, this.owner(item.id))) {
        throw new Error('无法启动 Codex，请同步确认委托状态');
      }
      await this.refresh(item.id);
    } catch (error) {
      if (!persisted) { throw error as Error; }
      await this.refresh(item.id, (error as Error).message || '无法生成每日一事');
    } finally {
      this.operations.delete(item.id);
      this.changed();
    }
  }

  private updateFromSnapshot(id: string, run: CodexDelegationSnapshot | null, error: string): void {
    this.edit(id, (item: DailyIssue): void => {
      if (item.archived) { return; }
      if (!run) {
        if (item.state === 'ready') { return; }
        item.state = item.runId ? 'pending' : 'failed';
        item.error = error || (item.runId ? '暂时无法读取原委托，请同步后重试' : '尚未下发，可重新生成');
        return;
      }
      item.error = error || run.error;
      if (run.answer.trim()) { item.content = parseDailyContent(run.answer, item.sources) || item.content; }
      const links = item.content?.links || [];
      const downloaded = run.files.filter(fileReceived);
      if (item.content?.kind === 'discovery' && links.length) {
        item.cover = dailyLinkFile(links[0], downloaded);
      } else {
        const image = downloaded.find(file => /^image\/(png|jpe?g|webp|gif)$/i.test(file.mimeType) &&
          !links.some(link => link.imageFile === file.name));
        item.cover = image?.localPath || item.cover;
      }
      if (!item.content && !item.sources.length && item.cover) {
        item.content = { kind: 'comic', title: '小 C 想象中的一天', lead: '', sections: [], draft: '', sourceIds: [] };
      }
      if (run.status === 'completed' && run.files.every(fileReceived)) {
        const delivered = !!item.content || !!dailyReadableReply(run.answer) || downloaded.length > 0;
        item.state = delivered ? 'ready' : 'failed';
        if (item.content) { item.sources = item.sources.filter(source => item.content!.sourceIds.includes(source.id)); }
        if (!delivered) { item.error = item.error || '电脑任务已结束，但没有交付正文或文件，可重新生成'; }
      } else if ((run.status === 'reserved' && !run.busy) || run.status === 'failed' || run.status === 'cancelled') {
        item.state = 'failed';
        item.error = item.error || (run.status === 'reserved' ? '尚未下发，可重新生成' : '电脑任务已停止');
      } else {
        item.state = 'pending';
        if (!item.error && run.status === 'submissionUnknown') {
          item.error = '未能确认电脑是否收到委托。请在原电脑查看任务状态。';
        }
      }
    });
  }

  async refresh(id: string, error: string = ''): Promise<void> {
    const item = this.find(id);
    if (!item) { return; }
    if (!item.runId) {
      this.updateFromSnapshot(id, null, error);
      return;
    }
    try {
      const run = await CodexDelegationReceipt.read(item.runId, this.owner(id));
      if (this.find(id)?.runId !== item.runId) { return; }
      if (run && JSON.stringify(this.snapshots.get(id)) !== JSON.stringify(run)) {
        this.snapshots.set(id, run);
        this.changed();
      } else if (!run && this.snapshots.delete(id)) {
        this.changed();
      }
      this.updateFromSnapshot(id, run, error);
      if (run?.busy) { this.follow(id); }
    } catch (failure) {
      if (this.find(id)?.runId === item.runId) {
        this.updateFromSnapshot(id, null, error || (failure as Error).message || '暂时无法读取原委托');
        if (this.snapshots.get(id)?.busy) { this.follow(id); }
      }
    }
  }

  private follow(id: string): void {
    if (!this.foreground || this.timers.has(id)) { return; }
    const timer = setTimeout((): void => {
      this.timers.delete(id);
      this.refresh(id).catch((): void => {});
    }, 650);
    this.timers.set(id, timer);
  }

  pause(): void {
    this.foreground = false;
    this.timers.forEach(timer => clearTimeout(timer));
    this.timers.clear();
  }

  recover(foreground: number): void {
    this.foreground = true;
    this.updateDay();
    if (!this.root || !canConnect() || this.lastForeground === foreground) { return; }
    this.lastForeground = foreground;
    for (const item of this.entries) {
      if (item.archived || (item.state !== 'preparing' && item.state !== 'pending')) { continue; }
      if (this.operations.has(item.id)) {
        this.follow(item.id);
      } else {
        this.sync(item.id).catch((): void => {});
      }
    }
  }

  async sync(id: string): Promise<void> {
    const item = this.find(id);
    if (!item || this.operations.has(id)) { return; }
    this.operations.add(id);
    try {
      await this.refresh(id);
      const run = this.run(item);
      if (!run || run.busy || !run.submitted || item.archived ||
        ['reserved', 'failed', 'cancelled', 'submissionUnknown'].includes(run.status) ||
        (run.status === 'completed' && run.files.every(fileReceived))) { return; }
      requireConnection();
      if (!await CodexDelegationReceipt.sync(run.id, this.owner(id))) { throw new Error('暂时无法同步原委托'); }
      await this.refresh(id);
    } finally {
      this.operations.delete(id);
      this.changed();
    }
  }

  async answer(id: string, approvalId: string, decision: string, answers: CodexAnswer[]): Promise<void> {
    requireConnection();
    const item = this.find(id);
    if (!item?.runId || !await CodexDelegationReceipt.answer(item.runId, this.owner(id), approvalId, decision, answers)) {
      throw new Error('暂时无法提交确认，请同步原任务');
    }
    await this.refresh(id);
  }

  async cancel(id: string): Promise<void> {
    requireConnection();
    const item = this.find(id);
    if (!item?.runId || !await CodexDelegationReceipt.cancel(item.runId, this.owner(id))) {
      throw new Error('暂时无法停止，请同步原任务');
    }
    await this.refresh(id);
  }

  toggleStep(id: string, step: number): void {
    this.edit(id, (item: DailyIssue): void => {
      if (item.archived || item.content?.kind !== 'plan' || step < 0 || step >= item.content.sections.length) { return; }
      item.checked = item.checked.includes(step) ? item.checked.filter(n => n !== step) : item.checked.concat([step]);
    });
  }

  archive(id: string): void {
    this.edit(id, (item: DailyIssue): void => { if (item.state === 'ready') { item.archived = true; } });
  }

  async remove(id: string): Promise<void> {
    const item = this.find(id);
    if (!item) { return; }
    if (this.working(id)) { throw new Error('请等当前委托操作结束后再删除'); }
    this.operations.add(id);
    try {
      if (item.runId && !await CodexDelegationReceipt.forget(item.runId, this.owner(id)) &&
        await CodexDelegationReceipt.read(item.runId, this.owner(id))) {
        throw new Error('暂时无法删除委托和文件');
      }
      const dir = this.dir(id);
      fs.renameSync(dir + '/issue.json', dir + '/removed');
      this.entries = this.entries.filter(row => row.id !== id);
      this.snapshots.delete(id);
      this.storage.removeTree(dir);
    } finally {
      this.operations.delete(id);
      this.changed();
    }
  }
}
