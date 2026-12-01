import Bridge from '@arkui-x.bridge';
import { router } from '@kit.ArkUI';
import { AppHeader } from '../../components/AppHeader';
import { FrostedPage } from '../../components/FrostedPage';
import { AppTheme } from '../../utils/AppTheme';

interface PhoneControlState {
  supported: boolean;
  connected: boolean;
  helperAvailable: boolean;
  wirelessPaired: boolean;
  wirelessDebugging: boolean | null;
}

interface SetupRow {
  title: string;
  detail: string;
  method: string;
  status?: string;
  ready?: boolean;
}

@Entry
@Component
struct SelfHdcTestPage {
  private scroller: Scroller = new Scroller();
  private bridge = Bridge.createBridge('ClawMatePlatform');
  @State checked: boolean = false;
  @State supported: boolean = true;
  @State accessible: boolean = false;
  @State helperAvailable: boolean = false;
  @State paired: boolean = false;
  @State wirelessDisabled: boolean = false;
  @State busy: boolean = false;
  @State error: string = '';

  onPageShow(): void { this.refresh(); }

  private async refresh(): Promise<void> {
    try {
      const state = JSON.parse(await this.bridge.callMethod('guiControlStatus') as string) as PhoneControlState;
      this.supported = state.supported;
      this.accessible = state.connected;
      this.helperAvailable = state.helperAvailable;
      this.paired = state.wirelessPaired;
      this.wirelessDisabled = state.wirelessDebugging === false;
      this.checked = true;
      this.error = '';
    } catch (error) {
      this.checked = false;
      this.error = '暂时无法读取手机控制状态。';
    }
  }

  private async open(method: string): Promise<void> {
    if (this.busy) { return; }
    this.busy = true;
    try {
      await this.bridge.callMethod(method);
    } catch (error) {
      this.error = (error as Error).message || '无法打开设置，请稍后重试。';
    } finally {
      this.busy = false;
    }
  }

  private wirelessStatus(): string {
    if (!this.checked) { return ''; }
    if (this.helperAvailable) { return '助手已连接'; }
    if (this.wirelessDisabled) { return '无线调试未开启'; }
    return this.paired ? '可重连' : '待配对';
  }

  @Builder Header() {
    AppHeader({ title: '手机控制', showBackButton: true, onBackClick: (): void => { router.back(); } })
  }

  @Builder Section(title: string) {
    Text(title).fontSize(14).fontWeight(FontWeight.Medium)
      .fontColor($r('app.color.ui_text_secondary')).width('100%').padding({ left: 6 })
  }

  @Builder DividerLine() {
    Divider().color(AppTheme.border('#EDF0F5')).margin({ left: 16, right: 16 })
  }

  @Builder RowItem($$: SetupRow) {
    Row({ space: 10 }) {
      Column({ space: 5 }) {
        Text($$.title).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#161B28')).width('100%')
        Text($$.detail).fontSize(13).lineHeight(19).fontColor($r('app.color.ui_text_secondary')).width('100%')
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      if ($$.status) {
        Text($$.status).fontSize(11).fontWeight(FontWeight.Medium)
          .fontColor($$.ready ? AppTheme.text('#287354') : $r('app.color.ui_text_secondary'))
          .padding({ top: 5, bottom: 5, left: 8, right: 8 })
          .backgroundColor(AppTheme.background($$.ready ? '#E9F6EF' : '#EEF2F8')).borderRadius(12)
      }
      Text('›').fontSize(22).fontColor($r('app.color.ui_text_secondary'))
    }.width('100%').constraintSize({ minHeight: 76 }).padding({ top: 12, bottom: 12, left: 16, right: 16 })
      .enabled(!this.busy && this.supported).onClick((): void => { this.open($$.method); })
  }

  @Builder Content() {
    Scroll(this.scroller) {
      Column({ space: 12 }) {
        Row({ space: 14 }) {
          Image($r('app.media.settings_phone')).width(46).height(46).objectFit(ImageFit.Contain)
            .padding(9).backgroundColor($r('app.color.ui_surface')).borderRadius(14)
          Column({ space: 6 }) {
            Text(this.checked && this.accessible && this.helperAvailable ? '手机控制已就绪' : '在本机运行任务')
              .fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#161B28')).width('100%')
            Text(this.supported ? '配置系统权限和应用授权，让 ClawMate 在这台手机上读取界面并操作。' :
              '手机控制需要 Android 14 或更高版本。')
              .fontSize(13).lineHeight(20).fontColor($r('app.color.ui_text_secondary')).width('100%')
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }.width('100%').padding(18).backgroundColor(AppTheme.background('#EDF3FC')).borderRadius(22)
        if (this.error.length > 0) {
          Text(this.error).fontSize(13).fontColor($r('app.color.ui_accent_red')).width('100%').padding({ left: 6 })
        }
        this.Section('系统权限与连接')
        Column() {
          this.RowItem({ title: '无障碍服务', detail: '在系统设置开启 ClawMate 界面控制。', method: 'guiControlSettings',
            status: this.checked && this.supported ? (this.accessible ? '已连接' : '待开启') : '', ready: this.accessible })
          this.DividerLine()
          this.RowItem({ title: '无线连接助手', detail: '开启无线调试，完成后台屏的首次配对或自动重连。',
            method: 'guiWirelessPairing', status: this.supported ? this.wirelessStatus() : '', ready: this.helperAvailable })
        }.width('100%').backgroundColor($r('app.color.ui_surface')).borderRadius(20).clip(true)
        this.Section('操作授权')
        Column() {
          this.RowItem({ title: '应用访问', detail: '选择云端助手可以操作的应用。', method: 'mikaAppAccessSettings' })
          this.DividerLine()
          this.RowItem({ title: '手动控制授权', detail: '管理已授权的应用和允许的操作。', method: 'guiControlGrants' })
          this.DividerLine()
          this.RowItem({ title: '操作节奏', detail: '调整操作速度，可按应用单独设置。', method: 'mikaPaceSettings' })
        }.width('100%').backgroundColor($r('app.color.ui_surface')).borderRadius(20).clip(true)
      }.width('92%').constraintSize({ maxWidth: 720 }).padding({ top: 16, bottom: 36 })
    }.width('100%').height('100%').scrollBar(BarState.Off)
  }

  build() {
    Column() {
      FrostedPage({ pageBackgroundColor: '#F4F6FA', scrollers: [this.scroller],
        headerBuilder: (): void => { this.Header(); }, contentBuilder: (): void => { this.Content(); } })
    }.width('100%').height('100%')
  }
}
