import { RecordingModelStatus } from '../../platform/MeetingTypes';
import { AppTheme } from '../../utils/AppTheme';

export const RECORDING_SETTINGS_LANGUAGE_LABELS: string[] = ['自动识别', '普通话', '英语', '日语', '韩语', '粤语'];

@Component
export struct RecordingSettingsView {
  @Prop busy: boolean = false;
  @Prop engine: string = 'sensevoice';
  @Prop systemAvailable: boolean = false;
  @Prop systemReason: string = '';
  @Prop systemLanguageName: string = '普通话';
  @Prop liveTranscribe: boolean = true;
  @Prop separateSpeakers: boolean = false;
  @Prop speakerSwitchOn: boolean | undefined = undefined;
  @Prop confirmingSpeakers: boolean = false;
  @Prop languageIndex: number = 0;
  @StorageLink('recordingSummarySource') private summarySource: string = 'cloud';
  @Prop autoSummary: boolean = true;
  @Prop aiSearch: boolean = true;
  @Prop modelsReady: boolean = false;
  @Prop hasRecord: boolean = false;
  @Prop hasAudio: boolean = false;
  @Prop audioDeleted: boolean = false;
  @Prop hasTranscript: boolean = false;
  @Prop canResume: boolean = false;
  @Prop feedback: string = '';
  onEngineChange: (engine: string) => void = (_engine: string): void => {};
  onLiveChange: (enabled: boolean) => void = (_enabled: boolean): void => {};
  onSpeakerChange: (enabled: boolean) => void = (_enabled: boolean): void => {};
  onLanguageChange: (index: number) => void = (_index: number): void => {};
  onSummaryChange: () => void = (): void => {};
  onAutoSummaryChange: (enabled: boolean) => void = (_enabled: boolean): void => {};
  onSearchModeChange: (enabled: boolean) => void = (_enabled: boolean): void => {};
  onModels: () => void = (): void => {};
  onRename: () => void = (): void => {};
  onSpeakers: () => void = (): void => {};
  onTranscribe: () => void = (): void => {};
  onSummarize: () => void = (): void => {};
  onDeleteAudio: () => void = (): void => {};
  onDelete: () => void = (): void => {};

  private systemModel(): boolean { return this.engine === 'system' && this.systemAvailable && !this.separateSpeakers; }
  private languageSelection(): number {
    return this.languageIndex >= 0 && this.languageIndex < RECORDING_SETTINGS_LANGUAGE_LABELS.length ? this.languageIndex : 0;
  }

  @Builder private GroupLabel(text: string) {
    Text(text).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#8E8E93'))
      .width('100%').padding({ left: 16, bottom: 8 })
  }

  @Builder private CellDivider() { Divider().color(AppTheme.border('#EDF0F5')).margin({ left: 16, right: 16 }) }

  @Builder private Choice(label: string, selected: boolean, available: boolean, action: () => void) {
    Button(label).fontSize(15).height(38).layoutWeight(1).padding(0)
      .fontColor(selected ? Color.White : AppTheme.text('#737D90'))
      .backgroundColor(selected ? AppTheme.filledBackground('#5260ED') : AppTheme.background('#EDEFF5'))
      .enabled(available && !this.busy).onClick(action)
  }

  @Builder private SwitchRow(label: string, value: boolean, available: boolean, change: (enabled: boolean) => void) {
    Row() {
      Text(label).fontSize(17).fontColor(AppTheme.text('#172033')).layoutWeight(1)
      Toggle({ type: ToggleType.Switch, isOn: value }).selectedColor(AppTheme.filledBackground('#5260ED'))
        .enabled(available && !this.busy).accessibilityText(label).onChange(change)
    }.width('100%').padding(16)
  }

  @Builder private Transcription() {
    Column({ space: 0 }) {
      Column({ space: 12 }) {
        Text('转写模型').fontSize(17).fontColor(AppTheme.text('#172033')).width('100%')
        Row({ space: 8 }) {
          this.Choice('系统模型', this.systemModel(), this.systemAvailable, (): void => { this.onEngineChange('system'); })
          this.Choice('SenseVoice', !this.systemModel(), true, (): void => { this.onEngineChange('sensevoice'); })
        }.width('100%')
        if (!this.systemAvailable) {
          Text(this.systemReason || '此设备暂不支持系统模型转写').fontSize(12).lineHeight(18)
            .fontColor(AppTheme.text('#737D90')).width('100%')
        }
      }.width('100%').padding(16)
      this.CellDivider()
      this.SwitchRow('边录边转写', this.liveTranscribe, true, this.onLiveChange)
      this.CellDivider()
      this.SwitchRow('区分说话人', this.speakerSwitchOn === undefined ? this.separateSpeakers : this.speakerSwitchOn,
        !this.confirmingSpeakers, this.onSpeakerChange)
      this.CellDivider()
      Row() {
        Text('音频语言').fontSize(17).fontColor(AppTheme.text('#172033')).layoutWeight(1)
        Select(RECORDING_SETTINGS_LANGUAGE_LABELS.map((label: string): SelectOption => ({ value: label })))
          .selected(this.languageSelection())
          .value(this.systemModel() ? this.systemLanguageName : RECORDING_SETTINGS_LANGUAGE_LABELS[this.languageSelection()])
          .font({ size: 15 }).fontColor(AppTheme.text('#737D90')).backgroundColor(Color.Transparent)
          .enabled(!this.busy && !this.systemModel())
          .accessibilityText('音频语言')
          .onSelect((index: number): void => {
            if (index >= 0 && index < RECORDING_SETTINGS_LANGUAGE_LABELS.length) { this.onLanguageChange(index); }
          })
      }.width('100%').padding({ left: 16, right: 10, top: 10, bottom: 10 })
    }.width('100%').borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
  }

  @Builder private Summary() {
    Column({ space: 0 }) {
      Column({ space: 12 }) {
        Text('摘要方式').fontSize(17).fontColor(AppTheme.text('#172033')).width('100%')
        Row({ space: 8 }) {
          Button('云端').fontSize(15).height(38).layoutWeight(1).padding(0)
            .fontColor(this.summarySource !== 'local' ? Color.White : AppTheme.text('#737D90'))
            .backgroundColor(this.summarySource !== 'local' ? AppTheme.filledBackground('#5260ED') : AppTheme.background('#EDEFF5'))
            .accessibilityText(this.summarySource !== 'local' ? '云端，已选中' : '云端')
            .enabled(!this.busy).onClick((): void => { this.summarySource = 'cloud'; this.onSummaryChange(); })
          Button('本地').fontSize(15).height(38).layoutWeight(1).padding(0)
            .fontColor(this.summarySource === 'local' ? Color.White : AppTheme.text('#737D90'))
            .backgroundColor(this.summarySource === 'local' ? AppTheme.filledBackground('#5260ED') : AppTheme.background('#EDEFF5'))
            .accessibilityText(this.summarySource === 'local' ? '本地，已选中' : '本地')
            .enabled(!this.busy).onClick((): void => { this.summarySource = 'local'; this.onSummaryChange(); })
        }.width('100%')
      }.width('100%').padding(16)
      this.CellDivider()
      this.SwitchRow('转写后自动摘要', this.autoSummary, true, this.onAutoSummaryChange)
    }.width('100%').borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
  }

  @Builder private ActionRow(title: string, action: () => void, destructive: boolean, available: boolean) {
    Button({ type: ButtonType.Normal }) {
      Row() {
        Text(title).fontSize(16).fontColor(AppTheme.text(destructive ? '#D74D47' : '#172033')).layoutWeight(1)
        Text('›').fontSize(24).fontColor(AppTheme.text('#A3A9B4'))
      }.width('100%').padding(16)
    }.width('100%').padding(0).backgroundColor(Color.Transparent)
      .enabled(!this.busy && available).accessibilityText(title).onClick(action)
  }

  @Builder private RecordActions() {
    Column({ space: 0 }) {
      this.GroupLabel('这条录音')
      Column({ space: 0 }) {
        this.ActionRow('重命名', this.onRename, false, true)
        this.CellDivider()
        this.ActionRow('说话人与声纹', this.onSpeakers, false, this.hasTranscript)
        this.CellDivider()
        this.ActionRow(this.canResume ? '继续或重新转写' : '重新转写', this.onTranscribe, false, this.hasAudio)
        this.CellDivider()
        this.ActionRow('重新生成摘要', this.onSummarize, false, this.hasTranscript)
        this.CellDivider()
        this.ActionRow(this.audioDeleted ? '音频已删除' : '仅删除音频文件', this.onDeleteAudio, true,
          this.hasAudio)
        this.CellDivider()
        this.ActionRow('删除录音', this.onDelete, true, true)
      }.width('100%').borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
    }.width('100%')
  }

  build() {
    Column({ space: 22 }) {
      Column({ space: 0 }) { this.GroupLabel('转写'); this.Transcription() }.width('100%')
      Column({ space: 0 }) { this.GroupLabel('摘要'); this.Summary() }.width('100%')
      Column() { this.SwitchRow('AI 搜索', this.aiSearch, true, this.onSearchModeChange) }
        .width('100%').borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
      Button({ type: ButtonType.Normal }) {
        Row() {
          Text('离线语音模型').fontSize(17).fontColor(AppTheme.text('#172033')).layoutWeight(1)
          Text(this.modelsReady ? '已就绪' : '管理').fontSize(15).fontColor(AppTheme.text('#8E8E93'))
          Text('›').fontSize(24).fontColor(AppTheme.text('#A3A9B4')).margin({ left: 8 })
        }.width('100%').padding(16)
      }.width('100%').padding(0).borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
        .enabled(!this.busy).accessibilityText('管理离线语音模型').onClick(this.onModels)
      if (this.hasRecord) { this.RecordActions() }
      if (this.feedback) {
        Text(this.feedback).fontSize(13).lineHeight(20).fontColor(AppTheme.text('#53617A')).width('100%')
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }
}

@Component
export struct RecordingOfflineModelsView {
  @Prop model: RecordingModelStatus = { state: '', message: '', base_url: '', default_base_url: '',
    ready_count: 0, file_count: 0, percent: 0, prepared_bytes: 0, total_bytes: 0 };
  @Prop busy: boolean = false;
  @Prop feedback: string = '';
  @Prop downloadUrl: string = '';
  @Prop sourceSaved: boolean = false;
  @State private showOptions: boolean = false;
  onUrlChange: (url: string) => void = (_url: string): void => {};
  onSave: (url: string) => void = (_url: string): void => {};
  onDownload: () => void = (): void => {};
  onCancel: () => void = (): void => {};
  onImport: () => void = (): void => {};

  private allReady(): boolean { return this.model.file_count > 0 && this.model.ready_count === this.model.file_count; }
  private preparing(): boolean { return this.model.state === 'downloading' || this.model.state === 'importing'; }
  private locked(): boolean { return this.busy || this.preparing() || this.model.file_count === 0; }

  build() {
    Column({ space: 20 }) {
      Text('SenseVoice 语音模型').fontSize(22).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033')).width('100%')
      Text('支持普通话、英语、日语、韩语和粤语')
        .fontSize(15).lineHeight(23).fontColor(AppTheme.text('#737D90')).width('100%')
      Row({ space: 14 }) {
        Text(this.allReady() ? '✓' : '↓').fontSize(26).fontColor(AppTheme.text('#5260ED'))
          .width(44).height(44).textAlign(TextAlign.Center)
        Column({ space: 5 }) {
          Text(this.preparing() ? '正在准备' : this.allReady() ? '已就绪' : this.model.ready_count > 0 ? '尚未下载完成' : '待下载')
            .fontSize(18).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033'))
          Text(this.allReady() ? '可离线转写' : '约 270 MB · 下载后可离线转写')
            .fontSize(14).fontColor(AppTheme.text('#737D90'))
        }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      }.width('100%').padding(18).borderRadius(18).backgroundColor(AppTheme.background('#F2F4F8'))
      if (this.preparing() || this.model.message || this.feedback) {
        Row({ space: 10 }) {
          if (this.preparing()) { LoadingProgress().width(22).height(22) }
          Text(this.feedback || this.model.message).fontSize(15).lineHeight(22)
            .fontColor(AppTheme.text(this.model.state === 'failed' || this.feedback ? '#D74D47' : '#007AFF')).layoutWeight(1)
        }.width('100%')
      }
      if (this.model.state === 'downloading' || this.model.prepared_bytes > 0) {
        Column({ space: 8 }) {
          Progress({ value: this.model.percent, total: 100, type: ProgressType.Linear })
            .width('100%').color(AppTheme.filledBackground('#5260ED')).backgroundColor(AppTheme.background('#EDEFF5'))
            .accessibilityText('模型准备进度 ' + this.model.percent + '%')
          Row() {
            Text((this.model.prepared_bytes / 1048576).toFixed(1) + ' / ' + (this.model.total_bytes / 1048576).toFixed(1) + ' MB')
              .fontSize(14).fontColor(AppTheme.text('#737D90')).layoutWeight(1)
            Text(String(this.model.percent) + '%').fontSize(14).fontColor(AppTheme.text('#5260ED'))
          }.width('100%')
        }.width('100%')
      }
      Button(this.allReady() ? '检查模型' : '下载模型')
        .width('100%').height(50).fontSize(17).fontColor(Color.White)
        .backgroundColor(AppTheme.filledBackground('#5260ED')).enabled(!this.locked()).onClick(this.onDownload)
      if (this.model.state === 'downloading') {
        Button('取消').width('100%').height(44).fontSize(16).backgroundColor(Color.Transparent)
          .fontColor(AppTheme.text('#D74D47')).enabled(!this.busy).onClick(this.onCancel)
      }
      Row() {
        Text('更多选项').fontSize(16).fontColor(AppTheme.text('#737D90')).layoutWeight(1)
        Text('›').fontSize(22).fontColor(AppTheme.text('#8E8E93')).rotate({ angle: this.showOptions ? 90 : 0 })
      }.width('100%').padding({ top: 10, bottom: 10 })
        .accessibilityText(this.showOptions ? '收起更多选项' : '展开更多选项')
        .onClick((): void => { this.showOptions = !this.showOptions; })
      if (this.showOptions) {
        Column({ space: 12 }) {
          Row() {
            Text('下载地址').fontSize(16).fontColor(AppTheme.text('#172033')).layoutWeight(1)
            Button('恢复默认').fontSize(14).height(40).backgroundColor(Color.Transparent).fontColor(AppTheme.text('#007AFF'))
              .enabled(!this.locked()).onClick((): void => { this.onSave(this.model.default_base_url); })
          }.width('100%')
          TextArea({ text: this.downloadUrl, placeholder: 'https://…/resolve/master' })
            .width('100%').height(88).fontSize(14).fontColor(AppTheme.text('#172033'))
            .placeholderColor(AppTheme.text('#8E8E93')).backgroundColor(AppTheme.background('#F2F4F8'))
            .borderRadius(12).padding(12).maxLength(2048).enabled(!this.locked()).onChange(this.onUrlChange)
          Button(this.sourceSaved ? '地址已保存' : '保存地址').width('100%').height(44).fontSize(16)
            .backgroundColor(AppTheme.background('#EDF3FF')).fontColor(AppTheme.text('#007AFF'))
            .enabled(!this.locked()).onClick((): void => { this.onSave(this.downloadUrl); })
          Divider().color(AppTheme.border('#EDF0F5')).margin({ top: 4, bottom: 4 })
          Button('从文件导入').width('100%').height(44).fontSize(16)
            .backgroundColor(Color.Transparent).fontColor(AppTheme.text('#007AFF'))
            .enabled(!this.locked()).onClick(this.onImport)
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
    }.width('100%').alignItems(HorizontalAlign.Start).padding(18).borderRadius(20)
      .backgroundColor(AppTheme.background('#FFFFFF'))
  }
}
