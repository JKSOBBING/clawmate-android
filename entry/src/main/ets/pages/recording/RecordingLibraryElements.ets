import { AppTheme } from '../../utils/AppTheme';

export const RECORDING_LIBRARY_DOCK_INSET: number = 104;
const ACTION_WIDTH: number = 75;
const ACTION_GAP: number = 5;
const OPEN_DISTANCE: number = 45;

interface RecordingRowAction {
  label: string;
  color: string;
  enabled: boolean;
  accessibilityLabel: string;
  action: () => void;
}

@Component
export struct RecordingTimelineRow {
  @Prop title: string = '';
  @Prop meta: string = '';
  @Prop time: string = '';
  @Prop preview: string = '';
  @Prop interactionEnabled: boolean = true;
  @Prop canRename: boolean = true;
  @Prop canRemoveAudio: boolean = false;
  @Prop actionsOpen: boolean = false;
  onActions: (open: boolean) => void = (_open: boolean): void => {};
  onOpen: () => void = (): void => {};
  onRename: () => void = (): void => {};
  onRemoveAudio: () => void = (): void => {};
  onDelete: () => void = (): void => {};
  @State private dragging: boolean = false;
  @State private dragX: number = 0;
  private dragWasOpen: boolean = false;
  private ignoreTapUntil: number = 0;

  private actionInset(): number {
    return (ACTION_WIDTH + ACTION_GAP) * 3;
  }

  private shift(): number {
    if (!this.dragging) { return this.actionsOpen ? -this.actionInset() : 0; }
    const base = this.dragWasOpen ? -this.actionInset() : 0;
    return Math.max(-this.actionInset(), Math.min(0, base + this.dragX));
  }

  private startSwipe(): void {
    if (!this.interactionEnabled) { return; }
    this.dragWasOpen = this.actionsOpen;
    this.dragX = 0;
    this.dragging = true;
  }

  private finishSwipe(cancelled: boolean): void {
    if (!this.dragging) { return; }
    this.ignoreTapUntil = Date.now() + 180;
    if (!cancelled && this.interactionEnabled) {
      const open = this.dragWasOpen ? this.dragX < OPEN_DISTANCE : this.dragX <= -OPEN_DISTANCE;
      this.onActions(open);
    }
    this.dragging = false;
    this.dragX = 0;
  }

  private openRecord(): void {
    if (!this.interactionEnabled || this.dragging || Date.now() < this.ignoreTapUntil) { return; }
    if (this.actionsOpen) { this.onActions(false); }
    else { this.onOpen(); }
  }

  @Builder private Action($$: RecordingRowAction) {
    Button($$.label, { type: ButtonType.Normal }).width(ACTION_WIDTH).height(64).padding(0).borderRadius(13)
      .fontSize(13).fontWeight(FontWeight.Medium).fontColor(Color.White)
      .backgroundColor(AppTheme.filledBackground($$.color)).enabled(this.interactionEnabled && $$.enabled)
      .accessibilityText($$.accessibilityLabel)
      .onClick((): void => {
        this.onActions(false);
        $$.action();
      })
  }

  @Builder private Actions() {
    Row({ space: ACTION_GAP }) {
      this.Action({ label: '重命名', color: '#5260ED', enabled: this.canRename,
        accessibilityLabel: '重命名录音', action: this.onRename })
      this.Action({ label: '仅删音频', color: '#B86D1D', enabled: this.canRemoveAudio,
        accessibilityLabel: '仅删除录音的音频文件，保留转写和摘要', action: this.onRemoveAudio })
      this.Action({ label: '全部删除', color: '#C94143', enabled: true,
        accessibilityLabel: '删除录音', action: this.onDelete })
    }.padding({ left: ACTION_GAP })
  }

  @Builder private Content() {
    Row({ space: 8 }) {
      Column({ space: 8 }) {
        Row().width(9).height(9).borderRadius(5).backgroundColor(AppTheme.filledBackground('#326ADB'))
        Row().width(1).height(53).backgroundColor(AppTheme.border('#D5D9E3'))
      }.width(12).flexShrink(0).margin({ top: 19 }).alignItems(HorizontalAlign.Center)
      Row({ space: 4 }) {
        Column({ space: 7 }) {
          Row({ space: 6 }) {
            Text(this.meta).fontSize(12).fontColor(AppTheme.text('#737D90')).maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
            if (this.time) {
              Text(this.time).fontSize(12).fontColor(AppTheme.text('#747D8B')).maxLines(1).flexShrink(0)
            }
          }.width('100%')
          Text(this.title || '未命名录音').fontSize(18).fontWeight(FontWeight.Medium).lineHeight(25)
            .fontColor(AppTheme.text('#172033')).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          if (this.preview) {
            Text(this.preview).fontSize(14).lineHeight(21).fontColor(AppTheme.text('#737D90'))
              .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start).onClick((): void => { this.openRecord(); })
        Button(this.actionsOpen ? '×' : '···', { type: ButtonType.Normal }).width(38).height(38).padding(0)
          .fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#617088'))
          .borderRadius(12).backgroundColor(Color.Transparent).enabled(this.interactionEnabled)
          .accessibilityText(this.actionsOpen ? '关闭录音操作' : '更多录音操作')
          .onClick((): void => {
            if (Date.now() >= this.ignoreTapUntil) { this.onActions(!this.actionsOpen); }
          })
      }.layoutWeight(1).alignItems(VerticalAlign.Top).constraintSize({ minHeight: 92 })
        .padding({ left: 15, right: 6, top: 12, bottom: 13 }).borderRadius(19)
        .backgroundColor(AppTheme.background('#FFFFFF'))
    }.width('100%').alignItems(VerticalAlign.Top)
  }

  build() {
    Stack({ alignContent: Alignment.End }) {
      if (this.actionsOpen || this.dragging) { this.Actions() }
      Row() { this.Content() }
        .width('100%').translate({ x: this.shift() })
        .animation({ duration: this.dragging ? 0 : 180, curve: Curve.EaseOut })
    }.width('100%').clip(true)
      .gesture(PanGesture({ direction: PanDirection.Horizontal, distance: 9 })
        .onActionStart((): void => { this.startSwipe(); })
        .onActionUpdate((event: GestureEvent): void => { if (this.dragging) { this.dragX = event.offsetX; } })
        .onActionEnd((): void => { this.finishSwipe(false); })
        .onActionCancel((): void => { this.finishSwipe(true); }))
  }
}

@Component
export struct RecordingDock {
  @Prop active: boolean = false;
  @Prop paused: boolean = false;
  @Prop recording: boolean = false;
  @Prop finalizing: boolean = false;
  @Prop startEnabled: boolean = true;
  @Prop busy: boolean = false;
  @Prop phaseText: string = '';
  @Prop durationText: string = '';
  onImport: () => void = (): void => {};
  onRecord: () => void = (): void => {};
  onPause: () => void = (): void => {};
  onStop: () => void = (): void => {};

  @Builder private Divider() { Row().width(1).height(20).backgroundColor(AppTheme.border('#D5D9E3')) }

  @Builder private RecordControl() {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 8 }) {
        Stack() {
          if (this.active) {
            Row().width(11).height(11).borderRadius(3).backgroundColor(Color.White)
          } else {
            Row().width(18).height(18).borderRadius(9).backgroundColor('#FF453A')
          }
        }.width(30).height(30).borderRadius(15).border({ width: 1.5, color: '#FF453A' })
          .backgroundColor(this.active ? '#FF453A' : Color.Transparent)
        Text(this.active ? (this.finalizing ? '保存中' : '停止') : '录音').fontSize(15).fontWeight(FontWeight.Medium)
          .fontColor(AppTheme.text('#D74D47')).maxLines(1)
      }.width('100%').justifyContent(FlexAlign.Center)
    }.layoutWeight(1.3).height(44).padding(0).borderRadius(22).backgroundColor(Color.Transparent)
      .enabled(this.active ? !this.busy && !this.finalizing : this.startEnabled && !this.busy)
      .accessibilityText(this.active ? '停止并保存录音' : '开始录音')
      .onClick((): void => { if (this.active) { this.onStop(); } else { this.onRecord(); } })
  }

  @Builder private PauseControl() {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 6 }) {
        if (this.paused) {
          Text('▶').fontSize(15).fontColor(AppTheme.text('#5260ED'))
        } else {
          Row({ space: 3 }) {
            Row().width(3).height(13).borderRadius(1).backgroundColor(AppTheme.filledBackground('#5260ED'))
            Row().width(3).height(13).borderRadius(1).backgroundColor(AppTheme.filledBackground('#5260ED'))
          }.margin({ right: 2 })
        }
        Text(this.paused ? '继续' : '暂停').fontSize(14).fontColor(AppTheme.text('#5260ED')).maxLines(1)
      }.width('100%').justifyContent(FlexAlign.Center)
    }.layoutWeight(1).height(44).padding(0).borderRadius(22).backgroundColor(Color.Transparent)
      .enabled((this.paused || this.recording) && !this.busy && !this.finalizing)
      .accessibilityText(this.paused ? '继续录音' : '暂停录音').onClick(this.onPause)
  }

  @Builder private ImportControl() {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 7 }) {
        Image($r('app.media.codex_download')).width(18).height(18).fillColor(AppTheme.text('#5260ED'))
        Text('导入').fontSize(14).fontColor(AppTheme.text('#5260ED')).maxLines(1)
      }.width('100%').justifyContent(FlexAlign.Center)
    }.layoutWeight(1).height(44).padding(0).borderRadius(22).backgroundColor(Color.Transparent)
      .enabled(this.startEnabled && !this.busy).accessibilityText('导入音频').onClick(this.onImport)
  }

  build() {
    Column({ space: 1 }) {
      if (this.active && this.phaseText) {
        Text(this.phaseText + (this.durationText ? ' · ' + this.durationText : ''))
          .fontSize(12).fontColor(AppTheme.text('#53617A')).maxLines(1).padding({ top: 6 }).textAlign(TextAlign.Center)
      }
      Row({ space: 4 }) {
        if (this.active) { this.PauseControl() } else { this.ImportControl() }
        this.Divider()
        this.RecordControl()
      }.width('100%').padding(4).alignItems(VerticalAlign.Center)
    }.width(236).constraintSize({ maxWidth: '100%' }).alignItems(HorizontalAlign.Center).borderRadius(28)
      .backgroundColor($r('app.color.ui_glass_mask'))
      .backgroundBlurStyle(BlurStyle.COMPONENT_THIN, { colorMode: ThemeColorMode.SYSTEM })
      .border({ width: 1, color: $r('app.color.ui_glass_border') })
      .shadow({ radius: 12, color: AppTheme.shadow('#18000000'), offsetY: 3 })
      .margin({ bottom: 8 })
  }
}
