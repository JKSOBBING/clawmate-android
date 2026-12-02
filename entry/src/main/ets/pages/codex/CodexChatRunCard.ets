import { common } from '@kit.AbilityKit';
import Bridge from '@arkui-x.bridge';
import { AppTheme } from '../../utils/AppTheme';
import { AiGeneratedBadge } from '../../components/AiGeneratedBadge';
import { CodexArtifactCard } from './CodexArtifactCard';
import { openCodexArtifact, exportCodexArtifact } from './CodexArtifactActions';
import { CodexLocalArtifact } from './CodexTypes';
import { codexChatStatus } from './CodexChatTypes';
import { CodexMarkdownView } from './CodexMarkdownView';
import { codexLinkedArtifact, codexMarkdownExcerpt, codexWebLink } from './CodexMarkdownLinks';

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
  @State private expanded: boolean = false;
  @State private error: string = '';
  private visible: boolean = false;
  private epoch: number = 0;

  aboutToAppear(): void { this.visible = true; this.reload(); }
  aboutToDisappear(): void { this.visible = false; this.epoch++; }

  private async reload(): Promise<void> {
    if (!this.visible) { return; }
    const epoch = ++this.epoch;
    this.run = null;
    this.expanded = false;
    this.error = '';
    try {
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('codexRunCard', this.runId, this.sessionId);
      if (epoch !== this.epoch) { return; }
      if (typeof raw !== 'string' || !raw) { this.error = '本机委托记录暂不可用'; return; }
      this.run = JSON.parse(raw) as LocalCodexResult;
    } catch (ignored) {
      if (epoch === this.epoch) { this.error = '无法读取本机委托结果'; }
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
          Text('Codex · ' + codexChatStatus(this.run.status))
            .fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033')).width('100%')
          if (this.run.workspaceName) {
            Text(this.run.workspaceName).fontSize(12).fontColor(AppTheme.text('#747B87')).width('100%')
          }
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
