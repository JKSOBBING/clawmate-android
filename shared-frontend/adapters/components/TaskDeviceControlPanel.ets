import { common } from '@kit.AbilityKit';
import { showToastSafely } from '../utils/PromptSafe';
import { SelfHdcTaskSettings } from '../utils/selfhdc/SelfHdcTaskSettings';
import { TaskSettingsDialog } from './TaskSettingsDialog';

@Component
export struct TaskDeviceControlPanel {
  @Prop mode: string = 'phone';
  @Prop busy: boolean = false;
  @State private dialogOpen: boolean = false;
  onModeChanged: (mode: string) => void = (_mode: string): void => {};
  private filesDir: string = '';

  aboutToAppear(): void {
    this.filesDir = (getContext(this) as common.UIAbilityContext).filesDir;
  }

  private select(mode: string): void {
    if (this.busy) { return; }
    if (this.mode !== mode) {
      try { SelfHdcTaskSettings.saveMode(this.filesDir, mode); }
      catch (error) {
        showToastSafely('连接配置保存失败：' + (error as Error).message, 2200);
        return;
      }
      this.onModeChanged(mode);
    }
    this.dialogOpen = false;
  }

  @Builder ModeOption(label: string, value: string) {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 12 }) {
        Text(label).fontSize(15).layoutWeight(1)
          .fontWeight(this.mode === value ? FontWeight.Medium : FontWeight.Regular)
          .fontColor($r('app.color.ui_text_primary'))
        if (this.mode === value) {
          Text('✓').fontSize(15).fontColor($r('app.color.ui_accent_blue'))
        }
      }.width('100%')
    }
    .width('100%').height(46).padding({ left: 12, right: 12 }).borderRadius(10)
    .backgroundColor(this.mode === value ? $r('app.color.ui_surface_soft') : Color.Transparent)
    .enabled(!this.busy).accessibilityText(label + (this.mode === value ? '，已选择' : ''))
    .onClick((): void => { this.select(value); })
  }

  @Builder ModeOptions() {
    Column({ space: 4 }) {
      this.ModeOption('手机自己控制', 'phone')
      this.ModeOption('电脑控制', 'pc')
    }.width('100%')
  }

  @Builder ModeDialog() {
    TaskSettingsDialog({
      title: '控制方式',
      onClose: (): void => { this.dialogOpen = false; },
      contentBuilder: (): void => { this.ModeOptions(); }
    })
  }

  build() {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 5 }) {
        Image($r('app.media.settings_phone')).width(16).height(16).objectFit(ImageFit.Contain)
        Text(this.mode === 'pc' ? '电脑控制' : '手机控制').fontSize(14).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_text_primary')).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('▾').fontSize(12).fontColor($r('app.color.ui_text_secondary'))
      }
    }
    .width('100%').height(48).padding({ left: 6, right: 6 })
    .borderRadius(15).backgroundColor(Color.Transparent).enabled(!this.busy)
    .accessibilityText(this.mode === 'pc' ? '控制方式，电脑控制' : '控制方式，手机控制')
    .onClick((): void => { this.dialogOpen = true; })
    .bindContentCover($$this.dialogOpen, this.ModeDialog(), {
      modalTransition: ModalTransition.NONE, enableSafeArea: true
    })
  }
}
