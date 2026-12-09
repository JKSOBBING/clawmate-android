import { PrivacyConsentDialog } from '../../components/PrivacyConsentDialog';
import { CodexConfirm } from '../../platform/CodexConfirm';
import { MeetingApi } from '../../platform/MeetingApi';
import { AiServiceAccess } from '../../utils/AiServiceAccess';
import { AppTheme } from '../../utils/AppTheme';
import { RecordingQuestion, RecordingQuestionScope, RecordingQuestionSource, RECORDING_QUESTION_LIMIT,
  RECORDING_QUESTION_SOURCES, recordingPlannerOptions } from './RecordingQuestion';
import { recordingDateCaption } from './RecordingCalendar';

@Component
export struct RecordingQuestionPanel {
  api: MeetingApi = new MeetingApi();
  @Prop @Watch('scopeChanged') view: string = 'all';
  @Prop @Watch('scopeChanged') day: string = '';
  @Prop scopeLabel: string = '';
  @Prop @Watch('visibilityChanged') visible: boolean = true;
  @Link question: string;
  onOpenSource: (id: string) => void = (_id: string): void => {};
  @State private busy: boolean = false;
  @State private progress: string = '';
  @State private answer: string = '';
  @State private sources: RecordingQuestionSource[] = [];
  private service: RecordingQuestion = new RecordingQuestion();
  private generation: number = 0;

  aboutToDisappear(): void { this.cancel(); }

  private cancel(): void {
    this.generation++;
    this.service.cancel();
    this.busy = false;
  }

  private scopeChanged(): void { this.cancel(); this.progress = ''; this.answer = ''; this.sources = []; }
  private visibilityChanged(): void { if (!this.visible) { this.scopeChanged(); } }

  private async ask(): Promise<void> {
    const question = this.question.trim();
    if (this.busy || !question || !this.visible) { return; }
    const ticket = ++this.generation;
    const scope: RecordingQuestionScope = { view: this.view, day: this.day, label: this.scopeLabel };
    this.busy = true; this.progress = ''; this.answer = ''; this.sources = [];
    try {
      AiServiceAccess.requireAllowed();
      const options = recordingPlannerOptions();
      if (!await PrivacyConsentDialog.show(this.getUIContext()) || ticket !== this.generation) { return; }
      const approved = await CodexConfirm.ask(this.getUIContext(), '确认 AI 搜索',
        '范围：' + [scope.label, scope.day].filter((item: string): boolean => !!item).join(' · ') +
        '\nPlanner：' + options.baseUrl +
        '\n将发送问题和至多 ' + RECORDING_QUESTION_SOURCES.toString() + ' 条录音的相关文字片段，用于整理回答。',
        '取消', '搜索');
      if (!approved || ticket !== this.generation) { return; }
      const result = await this.service.ask(this.api, question, scope, options, (message: string): void => {
        if (ticket === this.generation) { this.progress = message; }
      });
      if (ticket !== this.generation) { return; }
      this.answer = result.answer; this.sources = result.sources; this.progress = '';
    } catch (error) {
      if (ticket === this.generation) { this.progress = (error as Error).message || 'AI 搜索未完成'; }
    } finally {
      if (ticket === this.generation) { this.busy = false; }
    }
  }

  build() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        TextInput({ text: this.question, placeholder: '例如：上周和谁聊了什么？' }).height(44).layoutWeight(1).fontSize(15)
          .maxLength(RECORDING_QUESTION_LIMIT).enterKeyType(EnterKeyType.Search)
          .borderRadius(14).backgroundColor(AppTheme.background('#EDEFF5')).fontColor(AppTheme.text('#172033'))
          .accessibilityText('AI 搜索录音')
          .onChange((value: string): void => { if (value !== this.question) { this.scopeChanged(); this.question = value; } })
          .onSubmit((): void => { this.ask(); })
        if (this.busy) {
          Button('停止').height(44).fontSize(14).backgroundColor(AppTheme.filledBackground('#D74D47'))
            .onClick((): void => { this.cancel(); this.progress = '搜索已停止'; })
        } else {
          Button('搜索').height(44).fontSize(14).backgroundColor(AppTheme.filledBackground('#326ADB'))
            .enabled(!!this.question.trim()).onClick((): void => { this.ask(); })
        }
        if (this.question.trim()) {
          Button('取消').height(44).fontSize(14).padding({ left: 2, right: 2 })
            .backgroundColor(Color.Transparent).fontColor(AppTheme.text('#737D90'))
            .onClick((): void => { this.scopeChanged(); this.question = ''; })
        }
      }.width('100%')
      if (this.progress) {
        Text(this.progress).fontSize(13).lineHeight(20).fontColor(AppTheme.text('#53617A')).width('100%')
      }
      if (this.answer) {
        Column({ space: 8 }) {
          Text('AI 搜索结果').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#326ADB')).width('100%')
          Text(this.answer).fontSize(15).lineHeight(23).fontColor(AppTheme.text('#172033'))
            .width('100%').copyOption(CopyOptions.LocalDevice)
        }.width('100%').padding(16).borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
      }
      if (this.sources.length > 0) {
        Text('相关录音').fontSize(17).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033')).width('100%')
      }
      ForEach(this.sources, (source: RecordingQuestionSource): void => {
        Button('[' + source.ref + '] ' + (source.title || '录音') + ' · ' + recordingDateCaption(source.created, false),
          { type: ButtonType.Normal }).width('100%').height(44).fontSize(13)
          .fontColor(AppTheme.text('#3978E8')).backgroundColor(AppTheme.background('#EDF3FC'))
          .onClick((): void => { this.onOpenSource(source.id); })
      }, (source: RecordingQuestionSource): string => source.id)
    }.width('100%')
  }
}
