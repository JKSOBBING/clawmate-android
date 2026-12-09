import { common } from '@kit.AbilityKit';
import Bridge from '@arkui-x.bridge';
import { AppTheme } from '../../utils/AppTheme';
import { AiGeneratedBadge } from '../../components/AiGeneratedBadge';
import { CodexArtifactCard } from './CodexArtifactCard';
import { openCodexArtifact, exportCodexArtifact } from './CodexArtifactActions';
import { CodexAnswer, CodexApproval, CodexLocalArtifact } from './CodexTypes';
import { codexChatStatus } from './CodexChatTypes';
import { CodexMarkdownView } from './CodexMarkdownView';
import { codexLinkedArtifact, codexMarkdownExcerpt, codexWebLink } from './CodexMarkdownLinks';
import { CodexApprovalCard } from './CodexApprovalCard';
import { CodexDelegationReceipt, CodexDelegationSnapshot } from '../../platform/CodexDelegationReceipt';
import { AiServiceAccess } from '../../utils/AiServiceAccess';
import { PrivacyConsent } from '../../utils/PrivacyConsent';

interface LocalCodexResult {
  status: string;
  workspaceName: string;
  answer: string;
  error: string;
  files: CodexLocalArtifact[];
}

@Component
export struct CodexChatRunCard {
  @Prop @Watch('reload') runId: string = '';
  @Prop @Watch('reload') sessionId: string = '';
  @State private run: LocalCodexResult | null = null;
  @State private receipt: CodexDelegationSnapshot | null = null;
  @State private sending: boolean = false;
  @State private expanded: boolean = false;
  @State private error: string = '';
  private visible: boolean = false;
  private epoch: number = 0;
  private readTimer: number = -1;

  aboutToAppear(): void { this.visible = true; this.reload(); }
  aboutToDisappear(): void { this.visible = false; this.epoch++; this.clearReadTimer(); }

  private clearReadTimer(): void {
    if (this.readTimer >= 0) { clearTimeout(this.readTimer); this.readTimer = -1; }
  }

  private async reload(): Promise<void> {
    if (!this.visible) { return; }
    const epoch = ++this.epoch;
    this.clearReadTimer();
    this.run = null;
    this.receipt = null;
    this.sending = false;
    this.expanded = false;
    this.error = '';
    try {
      if (await this.readReceipt(epoch) || epoch !== this.epoch) { return; }
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('codexRunCard', this.runId, this.sessionId);
      if (epoch !== this.epoch) { return; }
      if (typeof raw !== 'string' || !raw) { this.error = '本机委托记录暂不可用'; return; }
      this.run = JSON.parse(raw) as LocalCodexResult;
    } catch (ignored) {
      if (epoch === this.epoch) { this.error = '无法读取本机委托结果'; }
    }
  }

  private async readReceipt(epoch: number): Promise<boolean> {
    const receipt = await CodexDelegationReceipt.read(this.runId, this.sessionId);
    if (epoch !== this.epoch || receipt === null) { return false; }
    this.receipt = receipt;
    this.run = {
      status: receipt.status, workspaceName: receipt.workspaceName, answer: receipt.answer, error: receipt.error,
      files: receipt.files.filter((file: CodexLocalArtifact): boolean => !!file.localPath)
    };
    this.clearReadTimer();
    if (receipt.busy && this.visible) {
      this.readTimer = setTimeout((): void => {
        this.readReceipt(epoch).catch((): void => {
          if (epoch === this.epoch) { this.error = '无法读取委托回执，请重新打开任务卡片'; }
        });
      }, 1000);
    }
    return true;
  }

  private async receiptAction(operation: () => Promise<boolean>): Promise<void> {
    if (this.sending) { return; }
    const epoch = this.epoch;
    this.error = '';
    this.sending = true;
    try {
      AiServiceAccess.requireAllowed();
      PrivacyConsent.requireAccepted();
      const accepted = await operation();
      if (epoch !== this.epoch) { return; }
      await this.readReceipt(epoch);
      if (!accepted && epoch === this.epoch) { this.error = '当前状态无法执行此操作，请重新同步'; }
    } catch (error) {
      if (epoch === this.epoch) { this.error = (error as Error).message || '委托操作失败'; }
    } finally {
      if (epoch === this.epoch) { this.sending = false; }
    }
  }

  private receiptStatus(status: string): string {
    if (status === 'reserved') { return '待发送'; }
    if (status === 'uploading') { return '正在上传附件'; }
    if (status === 'uploadFailed') { return '附件待重传'; }
    if (status === 'submissionUnknown') { return '提交待确认'; }
    return codexChatStatus(status);
  }

  private missingFiles(): number {
    return this.receipt?.files.filter((file: CodexLocalArtifact): boolean => !file.localPath).length || 0;
  }

  private canSyncReceipt(receipt: CodexDelegationSnapshot): boolean {
    if (!receipt.submitted || !receipt.taskId || receipt.status === 'cancelled' || receipt.status === 'failed') {
      return false;
    }
    return receipt.status !== 'completed' || this.missingFiles() > 0;
  }

  @Builder ReceiptActions() {
    if (this.receipt !== null) {
      if (this.receipt.status === 'submissionUnknown') {
        Text('请在对应电脑的 Codex 工作台核对任务是否已创建。')
          .fontSize(12).fontColor(AppTheme.text('#747B87'))
      }
      if ((this.receipt.status === 'uploading' || this.receipt.status === 'uploadFailed') &&
        (this.receipt.attachmentCount || this.receipt.imageCount || 0) > 0) {
        Text('已上传 ' + (this.receipt.uploadedAttachmentCount || this.receipt.uploadedImageCount || 0).toString() + ' / ' +
          (this.receipt.attachmentCount || this.receipt.imageCount || 0).toString() +
          (this.receipt.classroomPackage ? ' 份资料' : ' 张图片'))
          .fontSize(12).fontColor(AppTheme.text('#747B87'))
      }
      if (this.missingFiles() > 0) {
        Text(this.missingFiles().toString() + ' 个交付文件待接收')
          .fontSize(12).fontColor(AppTheme.text('#747B87'))
      }
      ForEach(this.receipt.approvals, (approval: CodexApproval): void => {
        CodexApprovalCard({ approval: approval, busy: this.sending || this.receipt?.busy === true,
          onAnswer: (id: string, decision: string, answers: CodexAnswer[]): void => {
            this.receiptAction((): Promise<boolean> =>
              CodexDelegationReceipt.answer(this.runId, this.sessionId, id, decision, answers));
          } })
      }, (approval: CodexApproval): string => approval.id)
      Row({ space: 8 }) {
        if ((this.receipt.status === 'reserved' || this.receipt.status === 'uploadFailed') && !this.receipt.submitted) {
          Button(this.receipt.status === 'uploadFailed' ? '重试上传' : '发送委托')
            .enabled(!this.sending && !this.receipt.busy).onClick((): void => {
            this.receiptAction((): Promise<boolean> => CodexDelegationReceipt.start(this.runId, this.sessionId));
          })
        }
        if (this.canSyncReceipt(this.receipt)) {
          Button('同步原任务').enabled(!this.sending && !this.receipt.busy).onClick((): void => {
            this.receiptAction((): Promise<boolean> => CodexDelegationReceipt.sync(this.runId, this.sessionId));
          })
        }
        if (this.receipt.status === 'starting' || this.receipt.status === 'uploading' ||
          this.receipt.status === 'running' || this.receipt.status === 'waitingApproval') {
          Button('请求停止').enabled(!this.sending).onClick((): void => {
            this.receiptAction((): Promise<boolean> => CodexDelegationReceipt.cancel(this.runId, this.sessionId));
          })
        }
      }
    }
  }

  private files(): CodexLocalArtifact[] { return this.run?.files || []; }

  private async open(saved: CodexLocalArtifact, exportFile: boolean): Promise<void> {
    const epoch = this.epoch;
    this.error = '';
    try {
      const context = getContext(this) as common.UIAbilityContext;
      if (exportFile) { await exportCodexArtifact(context, saved); }
      else { await openCodexArtifact(context, saved); }
    } catch (error) {
      if (epoch === this.epoch) { this.error = (error as Error).message; }
    }
  }

  private async openMarkdownLink(target: string): Promise<void> {
    const file = codexLinkedArtifact(target, this.files());
    const saved = file && this.files().find((entry: CodexLocalArtifact): boolean => entry.id === file.id);
    if (saved) { await this.open(saved, false); return; }
    if (codexWebLink(target)) {
      try {
        if (await Bridge.createBridge('ClawMatePlatform').callMethod('openLink', target.trim()) === true) { return; }
      } catch (ignored) {}
      this.error = '无法打开此网页链接';
    } else {
      this.error = '此链接没有匹配到本次委托的交付文件';
    }
  }

  build() {
    if (this.run !== null || this.error.length > 0) {
      Column({ space: 8 }) {
        if (this.run !== null) {
          Text('Codex · ' + this.receiptStatus(this.run.status))
            .fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033')).width('100%')
          if (this.run.workspaceName) {
            Text(this.run.workspaceName).fontSize(12).fontColor(AppTheme.text('#747B87')).width('100%')
          }
          this.ReceiptActions()
          if (this.run.answer) {
            AiGeneratedBadge({ compact: true })
            CodexMarkdownView({ text: codexMarkdownExcerpt(this.run.answer, this.expanded),
              onLinkClick: (target: string): void => { this.openMarkdownLink(target); } })
            if (this.run.answer.length > 1600) {
              Button(this.expanded ? '收起结果' : '展开结果').fontSize(12).height(30).backgroundColor(Color.Transparent)
                .fontColor(AppTheme.text('#5968FF')).onClick((): void => { this.expanded = !this.expanded; })
            }
          }
          ForEach(this.files(), (file: CodexLocalArtifact): void => {
            CodexArtifactCard({ artifact: file, localPath: file.localPath,
              onOpen: (): void => { this.open(file, false); }, onExport: (): void => { this.open(file, true); } })
          }, (file: CodexLocalArtifact): string => file.id)
        }
        if (this.error || this.run?.error) {
          Text(this.error || this.run?.error || '').fontSize(12).fontColor(AppTheme.text('#D34A54')).width('100%')
        }
      }.width('100%').margin({ top: 8 }).padding(12).borderRadius(16)
        .backgroundColor(AppTheme.background('#FFFFFF'))
        .border({ width: 1, color: AppTheme.border('#E7EBF5') }).alignItems(HorizontalAlign.Start)
    }
  }
}
