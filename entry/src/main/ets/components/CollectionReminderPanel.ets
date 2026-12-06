import { common } from '@kit.AbilityKit';
import { AppTheme } from '../utils/AppTheme';
import { AppLogger } from '../utils/AppLogger';
import { showToastSafely } from '../utils/PromptSafe';
import {
  CollectionReminderState, collectionReminderMissedDays, collectionReminderTimeText
} from '../utils/CollectionReminderPolicy';
import {
  COLLECTION_REMINDER_VERSION_KEY, CollectionReminderService
} from '../utils/CollectionReminderService';
import { TaskSettingsDialog } from './TaskSettingsDialog';

@Component
export struct CollectionReminderPanel {
  @State private reminder: CollectionReminderState = new CollectionReminderState();
  @State private saving: boolean = false;
  @State private dialogOpen: boolean = false;
  @StorageProp(COLLECTION_REMINDER_VERSION_KEY) @Watch('reload') private version: number = 0;

  aboutToAppear(): void {
    try {
      CollectionReminderService.initialize(getContext(this) as common.UIAbilityContext);
      this.reload();
    } catch (e) { AppLogger.errorCause('CollectionReminder', 'Settings load failed', e as Error); }
  }

  private reload(): void {
    try { this.reminder = CollectionReminderService.load(); }
    catch (e) { AppLogger.errorCause('CollectionReminder', 'Settings reload failed', e as Error); }
  }

  private hasReminderProblem(): boolean {
    return this.reminder.errorText.length > 0 || (this.reminder.enabled && this.reminder.registeredStamp.length === 0);
  }

  private timeText(): string {
    return collectionReminderTimeText(this.reminder.hour, this.reminder.minute);
  }

  private summary(): string {
    if (this.saving) { return '更新中'; }
    if (this.hasReminderProblem()) { return '未生效'; }
    return this.reminder.enabled ? this.timeText() : '关闭';
  }

  private async changeEnabled(enabled: boolean): Promise<void> {
    if (this.saving || (enabled === this.reminder.enabled && !this.hasReminderProblem())) { return; }
    this.saving = true;
    try {
      await CollectionReminderService.setEnabled(enabled);
      showToastSafely(enabled ? '每日采集提醒已开启' : '采集提醒已关闭', 1500);
    } catch (e) { showToastSafely('提醒设置失败，请查看说明', 2000); }
    finally { this.saving = false; this.reload(); }
  }

  private pickTime(): void {
    let selected = new Date();
    selected.setHours(this.reminder.hour, this.reminder.minute, 0, 0);
    this.getUIContext().showTimePickerDialog({
      selected: selected,
      useMilitaryTime: true,
      onAccept: (value: TimePickerResult): void => {
        this.saveTime(value.hour, value.minute).catch((e: Error): void => {
          AppLogger.errorCause('CollectionReminder', 'Time update failed', e);
        });
      }
    });
  }

  private async saveTime(hour: number, minute: number): Promise<void> {
    if (this.saving) { return; }
    this.saving = true;
    try { await CollectionReminderService.setTime(hour, minute); }
    catch (e) { showToastSafely('时间已保存，但提醒尚未生效，请查看说明', 2400); }
    finally { this.saving = false; this.reload(); }
  }

  private description(): string {
    if (this.saving) { return '正在更新提醒…'; }
    if (this.reminder.errorText.length > 0) { return this.reminder.errorText; }
    if (!this.reminder.enabled) { return '每天提醒，点击通知并解锁后采集。'; }
    if (this.reminder.registeredStamp.length === 0) { return '提醒尚未注册成功，请点击重试。'; }
    if (this.reminder.lastCollectedAt > 0) {
      let days = collectionReminderMissedDays(this.reminder.lastCollectedAt, Date.now());
      return days > 0 ? '已连续' + days + '天未采集' : '今天已采集 · 每天到点提醒';
    }
    return '提醒已生效 · 采集你的第一份足迹吧';
  }

  @Builder ReminderOptions() {
    Column({ space: 5 }) {
      Row({ space: 12 }) {
        Text('每日提醒').fontSize(15).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.reminder.enabled })
          .selectedColor($r('app.color.ui_accent_blue')).width(44).height(28).flexShrink(0)
          .accessibilityText('每日采集提醒').enabled(!this.saving)
          .onChange((enabled: boolean): void => {
            this.changeEnabled(enabled).catch((e: Error): void => {
              AppLogger.errorCause('CollectionReminder', 'Toggle failed', e);
            });
          })
      }.width('100%').height(44)
      Button({ type: ButtonType.Normal }) {
        Row({ space: 8 }) {
          Text('提醒时间').fontSize(15).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
          Text('每天 ' + this.timeText()).fontSize(14).fontColor($r('app.color.ui_accent_blue'))
        }.width('100%')
      }
      .width('100%').height(44).padding(0).backgroundColor(Color.Transparent).enabled(!this.saving)
      .accessibilityText('修改提醒时间，每天 ' + this.timeText())
      .onClick((): void => { this.pickTime(); })
      Row({ space: 8 }) {
        Text(this.description()).fontSize(12).layoutWeight(1)
          .fontColor(this.hasReminderProblem() ? AppTheme.text('#B42318') : $r('app.color.ui_text_secondary'))
        if (this.hasReminderProblem()) {
          Button('重试', { type: ButtonType.Normal }).height(44).padding({ left: 8, right: 8 })
            .fontSize(13).fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
            .flexShrink(0).enabled(!this.saving)
            .onClick((): void => {
              this.changeEnabled(true).catch((e: Error): void => {
                AppLogger.errorCause('CollectionReminder', 'Retry failed', e);
              });
            })
        }
      }.width('100%')
    }.width('100%')
  }

  @Builder ReminderDialog() {
    TaskSettingsDialog({
      title: '采集提醒',
      onClose: (): void => { this.dialogOpen = false; },
      contentBuilder: (): void => { this.ReminderOptions(); }
    })
  }

  build() {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 4 }) {
        Image($r('app.media.settings_automation')).width(16).height(16).objectFit(ImageFit.Contain)
        Text('采集提醒').fontSize(14).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(this.summary()).fontSize(13).maxLines(1).flexShrink(0)
          .fontColor(this.hasReminderProblem() && !this.saving ? AppTheme.text('#B42318') :
            $r('app.color.ui_text_secondary'))
        Text('›').fontSize(15).fontColor($r('app.color.ui_text_secondary')).flexShrink(0)
      }
    }
    .width('100%').height(48).padding({ left: 4, right: 4 })
    .borderRadius(15).backgroundColor(Color.Transparent)
    .accessibilityText('采集提醒，' + this.summary())
    .onClick((): void => { this.dialogOpen = true; })
    .bindContentCover($$this.dialogOpen, this.ReminderDialog(), {
      modalTransition: ModalTransition.NONE, enableSafeArea: true
    })
  }
}
