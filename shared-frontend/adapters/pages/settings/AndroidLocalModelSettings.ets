import { DownloadedModel, LocalModelAccess } from '../../platform/LocalModelAccess';
import { AppTheme } from '../../utils/AppTheme';
import { DEFAULT_MODELSCOPE_MNN_REPO } from '../../config/ModelDownloadConfig';
import { SettingInput } from './SettingsCenterControls';
import { ModelSettingsField } from './ModelSettingsField';
import { CollectionFormDivider, CollectionFormGroup } from '../../components/CollectionFormControls';
import { normalizeLocalModelRepo } from '../../utils/LocalModelRecommendation';
import { SettingsStore } from '../../platform/SettingsStore';
import { SETTINGS_BUTTON_HEIGHT, SETTINGS_CONTROL_RADIUS, SETTINGS_SECONDARY_TEXT_COLOR, settingsActionColor } from './SettingsCenterTheme';
import { SettingsActionKind } from './SettingsCenterTypes';

@Component
export struct AndroidLocalModelSettings {
  @Prop models: DownloadedModel[] = [];
  @Prop selectedId: string = '';
  @Prop importing: boolean = false;
  @Prop downloading: boolean = false;
  @Prop pausedRepo: string = '';
  @Link repo: string;
  @Link threads: string;
  onRefresh: () => void = () => {};
  onSelect: (id: string) => void = () => {};
  onDelete: (item: DownloadedModel) => void = () => {};
  onImport: () => Promise<void> = async () => {};
  onDownload: (repo: string) => Promise<void> = async () => {};
  onCloseInputs: () => void = () => {};
  @BuilderParam progress: () => void = this.EmptyProgress;

  @State backend: string = 'cpu-only';
  @State backendError: string = '';

  aboutToAppear(): void {
    LocalModelAccess.backendMode().then((mode: string) => { this.backend = mode; })
      .catch(() => { this.backendError = '无法读取本地推理设置'; });
  }

  private async chooseBackend(mode: string): Promise<void> {
    try {
      this.backend = await LocalModelAccess.selectBackend(mode);
      this.backendError = '';
    } catch (_) { this.backendError = '无法切换本地推理后端'; }
  }

  @Builder EmptyProgress() {}

  @Builder Models() {
    Button('刷新')
      .height(32).width(72).fontSize(12).borderRadius(10)
      .backgroundColor(AppTheme.background('#607D8B')).margin({ bottom: 8 })
      .onClick(() => { this.onRefresh(); })
    ForEach(this.models, (item: DownloadedModel) => {
      Row() {
        Column() {
          Text(item.label).fontSize(13)
            .fontWeight(this.selectedId === item.id ? FontWeight.Bold : FontWeight.Regular)
            .fontColor(AppTheme.text(this.selectedId === item.id ? '#4F68FF' : '#11182F'))
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          Text(item.statusText + ' · ' + item.sizeText).fontSize(11)
            .fontColor(AppTheme.text(item.runnable ? '#2D9B73' : '#D26B31')).width('100%')
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Button(!item.ready ? '未完成' : !item.runnable ? '仅文件' : this.selectedId === item.id ? '当前' : '切换')
          .height(32).width(64).fontSize(12).borderRadius(10)
          .backgroundColor(AppTheme.background(this.selectedId === item.id || !item.runnable ? '#A9B0BE' : '#4F68FF'))
          .enabled(this.selectedId !== item.id && item.runnable && !this.importing && !this.downloading)
          .onClick(() => { this.onSelect(item.id); })
        Button('删除').height(32).width(56).fontSize(12).borderRadius(10).margin({ left: 8 })
          .fontColor(AppTheme.text(Color.White)).backgroundColor(AppTheme.filledBackground(settingsActionColor(SettingsActionKind.Danger)))
          .enabled(!this.downloading && !this.importing).onClick(() => { this.onDelete(item); })
      }.width('100%').padding({ left: 10, right: 10, top: 9, bottom: 9 })
        .backgroundColor(AppTheme.background(this.selectedId === item.id ? '#EEF4FF' : '#F7F9FC')).borderRadius(12)
        .border({ width: 1, color: AppTheme.border(this.selectedId === item.id ? '#BFD3FF' : '#E6EAF2') }).margin({ bottom: 8 })
    }, (item: DownloadedModel) => item.id + ':' + item.label + ':' + item.statusText + ':' + item.sizeText)
  }

  @Builder Mode(label: string, mode: string) {
    Button(label).height(SETTINGS_BUTTON_HEIGHT).layoutWeight(1).fontSize(12).borderRadius(SETTINGS_CONTROL_RADIUS)
      .fontColor(AppTheme.text((this.backend === mode || (mode === 'cpu' && this.backend === 'cpu-only')) ? Color.White : SETTINGS_SECONDARY_TEXT_COLOR))
      .backgroundColor((this.backend === mode || (mode === 'cpu' && this.backend === 'cpu-only')) ? AppTheme.filledBackground(settingsActionColor(SettingsActionKind.Primary)) : $r('app.color.ui_surface_soft'))
      .enabled(mode === 'cpu' || this.backend !== 'cpu-only')
      .onClick(async (): Promise<void> => { await this.chooseBackend(mode); })
  }

  @Builder LocalModelGroup() {
    Column() {
      this.Models()
      Text('本地推理运行方式').fontSize(13).width('100%').margin({ top: 8, bottom: 6 })
      Row({ space: 8 }) {
        this.Mode('CPU', 'cpu')
        this.Mode('Hexagon NPU', 'hexagon')
      }.width('100%')
      Text(this.backendError || (this.backend === 'hexagon' ? '本地文字生成使用 MobiInfer HTP0，支持 Q8_0 权重。' :
        this.backend === 'cpu-only' ? '此设备使用 CPU 运行本地文字模型。' : '本地文字生成使用 CPU。'))
        .fontSize(12).width('100%').margin({ top: 8, bottom: 4 })
      SettingInput({ label: 'CPU 线程数', value: this.threads, placeholder: '1–8，默认 4', inputType: InputType.Number,
        onValueChange: (value: string): void => { this.threads = value; } })
      Button(this.importing ? '取消导入' : '导入 GGUF 模型').width('100%').height(SETTINGS_BUTTON_HEIGHT)
        .fontSize(12).fontColor(Color.White).margin({ top: 8 }).borderRadius(SETTINGS_CONTROL_RADIUS)
        .backgroundColor(AppTheme.filledBackground(settingsActionColor(SettingsActionKind.Primary)))
        .onClick(async (): Promise<void> => { await this.onImport(); })
    }.width('100%').padding(16)
  }

  private recommendedModelId(): string {
    return this.models.find((item: DownloadedModel): boolean =>
      item.runnable && normalizeLocalModelRepo(item.repo) === DEFAULT_MODELSCOPE_MNN_REPO)?.id || '';
  }

  private recommendedButtonLabel(): string {
    const id = this.recommendedModelId();
    if (id) { return id === this.selectedId ? '使用中' : '使用'; }
    return this.pausedRepo === DEFAULT_MODELSCOPE_MNN_REPO ? '继续下载' : '下载';
  }

  private async useRecommendedModel(): Promise<void> {
    this.onCloseInputs();
    const id = this.recommendedModelId();
    if (id) { this.onSelect(id); }
    else { await this.onDownload(DEFAULT_MODELSCOPE_MNN_REPO); }
  }

  @Builder RecommendedModel() {
    Row({ space: 16 }) {
      Column({ space: 6 }) {
        Text('Mobi 2B').fontSize(15).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_text_primary')).width('100%')
        Text(DEFAULT_MODELSCOPE_MNN_REPO + ' · ModelScope')
          .fontSize(12).fontColor($r('app.color.ui_text_secondary'))
          .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      Button(this.recommendedButtonLabel()).height(36).fontSize(14).borderRadius(18)
        .enabled(!this.downloading && !this.importing && this.recommendedButtonLabel() !== '使用中')
        .onClick(async (): Promise<void> => { await this.useRecommendedModel(); })
    }.width('100%').padding(16)
    Text('首次本地聊天会准备文字权重，需约 2.2 GB 额外空间。')
      .fontSize(12).fontColor($r('app.color.ui_text_secondary')).width('100%')
      .padding({ left: 16, right: 16, bottom: 12 })
  }

  @Builder CustomModel() {
    ModelSettingsField({ label: '模型仓库', value: this.repo, placeholder: 'owner/model-name',
      editable: !this.downloading && !this.importing, onInputFocus: this.onCloseInputs,
      onValueChange: (value: string): void => { this.repo = value; SettingsStore.scheduleSave(); } })
    CollectionFormDivider()
    Button(this.pausedRepo.length > 0 && this.pausedRepo === normalizeLocalModelRepo(this.repo) ? '继续下载' : '下载模型')
      .width('100%').height(50).fontSize(15).fontWeight(FontWeight.Medium)
      .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
      .enabled(!this.downloading && !this.importing && normalizeLocalModelRepo(this.repo).length > 0)
      .onClick(async (): Promise<void> => { this.onCloseInputs(); await this.onDownload(normalizeLocalModelRepo(this.repo)); })
  }

  build() {
    Column() {
      CollectionFormGroup({ title: '本地模型', contentBuilder: (): void => { this.LocalModelGroup(); } })
      CollectionFormGroup({ title: '推荐模型', contentBuilder: (): void => { this.RecommendedModel(); } })
      CollectionFormGroup({ title: '自定义模型', contentBuilder: (): void => { this.CustomModel(); } })
      this.progress()
    }.width('100%')
  }
}
