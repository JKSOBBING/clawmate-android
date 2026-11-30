import { DownloadedModel, LocalModelAccess } from '../../platform/LocalModelAccess';
import { AppTheme } from '../../utils/AppTheme';
import { DEFAULT_MODELSCOPE_MNN_REPO } from '../../config/ModelDownloadConfig';
import { SettingInput, SettingsGroupCard } from './SettingsCenterControls';
import { SETTINGS_BUTTON_HEIGHT, SETTINGS_CONTROL_RADIUS, SETTINGS_SECONDARY_TEXT_COLOR, settingsActionColor } from './SettingsCenterTheme';
import { SettingsActionKind } from './SettingsCenterTypes';

// The two model cards follow SettingsCenterPage on clawmate_dev (49fc716).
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
  onDownload: () => Promise<void> = async () => {};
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
  }

  @Builder DownloadGroup() {
    SettingInput({ label: '', value: this.repo, placeholder: '输入 owner/repo', inputEnabled: !this.downloading,
      onInputFocus: (): void => { this.onCloseInputs(); },
      onValueChange: (value: string): void => { this.repo = value; } })
    if (this.repo.trim() === DEFAULT_MODELSCOPE_MNN_REPO) {
      Text('下载后可切换至 Mobi 2B。本地首次聊天会准备文字权重，需约 2.2 GB 额外空间。')
        .fontSize(12).fontColor(AppTheme.text(SETTINGS_SECONDARY_TEXT_COLOR)).width('100%')
    }
    Button(this.pausedRepo.length > 0 && this.pausedRepo === this.repo.trim() ? '继续下载' : '从 ModelScope 下载')
      .width('100%').height(SETTINGS_BUTTON_HEIGHT).fontSize(12).fontColor(Color.White)
      .margin({ top: 8 }).borderRadius(SETTINGS_CONTROL_RADIUS).enabled(!this.downloading)
      .backgroundColor(AppTheme.filledBackground(settingsActionColor(SettingsActionKind.Primary)))
      .onClick(async (): Promise<void> => { this.onCloseInputs(); await this.onDownload(); })
    this.progress()
  }

  build() {
    Column() {
      SettingsGroupCard({ title: '本地模型', subtitle: '已下载模型管理与加载路径切换',
        purpose: '在手机上加载和运行端侧大模型。', onHeaderClick: this.onCloseInputs,
        contentBuilder: () => { this.LocalModelGroup(); } })
      SettingsGroupCard({ title: '本地模型下载', subtitle: '从 ModelScope 仓库下载本地模型',
        purpose: '下载端侧推理所需的模型文件。', onHeaderClick: this.onCloseInputs,
        contentBuilder: () => { this.DownloadGroup(); } })
    }.width('100%')
  }
}
