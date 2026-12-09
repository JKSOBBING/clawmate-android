import { SETTINGS_PAGE_ENTER_DURATION, SETTINGS_PAGE_EXIT_DURATION, settingsDetailUsesSlide } from './SettingsPageTransition';
import { AppHeader } from '../../components/AppHeader';
import { url } from '@kit.ArkTS';
import { router } from '@kit.ArkUI';
import Bridge from '@arkui-x.bridge';
import { pasteboard } from '../../platform/Pasteboard';
import { SettingsStore } from '../../platform/SettingsStore';
import { AppTheme } from '../../utils/AppTheme';
import { showToastSafely } from '../../utils/PromptSafe';

@Entry
@Component
struct DesktopCompanionPage {
  private slideFromSettings: boolean = false;

  pageTransition() {
    if (this.slideFromSettings) {
      PageTransitionEnter({ type: RouteType.Push, duration: SETTINGS_PAGE_ENTER_DURATION, curve: Curve.EaseOut })
        .slide(SlideEffect.Right)
      PageTransitionExit({ type: RouteType.Pop, duration: SETTINGS_PAGE_EXIT_DURATION, curve: Curve.EaseIn })
        .slide(SlideEffect.Right)
    }
  }

  aboutToAppear(): void { this.slideFromSettings = settingsDetailUsesSlide(); }

  onBackPress(): boolean { router.back(); return true; }
  @StorageLink('desktopCompanionDownloadUrl') downloadUrl: string = '';

  private configuredLink(): string {
    const value = this.downloadUrl.trim();
    if (!/^https:\/\/[^\s<>\\]+$/.test(value)) { return ''; }
    try {
      const parsed = url.URL.parseURL(value);
      return parsed.protocol === 'https:' && parsed.hostname && !parsed.username && !parsed.password ? parsed.href : '';
    } catch (error) { return ''; }
  }

  private async openDownload(): Promise<void> {
    const url = this.configuredLink();
    if (!url) { showToastSafely('请填写有效的 HTTPS 下载地址'); return; }
    try {
      if (await Bridge.createBridge('ClawMatePlatform').callMethod('openUrl', url) !== true) {
        throw new Error('浏览器不可用');
      }
    } catch (error) { showToastSafely('无法打开浏览器，可复制链接后访问'); }
  }

  private async copyDownload(): Promise<void> {
    const url = this.configuredLink();
    if (!url) { showToastSafely('请填写有效的 HTTPS 下载地址'); return; }
    try {
      await pasteboard.getSystemPasteboard().setData(pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, url));
      showToastSafely('下载链接已复制');
    } catch (error) { showToastSafely('复制失败，可长按输入框中的链接手动复制'); }
  }

  build() {
    Column() {
      AppHeader({ title: '桌面端 App', showBackButton: true, onBackClick: (): void => { router.back(); } })
      Scroll() {
        Column({ space: 14 }) {
          Text('ClawMate 桌面端').fontSize(22).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033'))
          Text('填写你信任的桌面端下载地址。').fontSize(14).fontColor(AppTheme.text('#667085'))
          TextInput({ text: this.downloadUrl, placeholder: 'HTTPS 下载地址' })
            .type(InputType.URL).accessibilityText('桌面端 HTTPS 下载地址')
            .onChange((value: string): void => { this.downloadUrl = value; SettingsStore.scheduleSave(); })
          Row({ space: 10 }) {
            Button('复制链接').layoutWeight(1).height(44)
              .fontColor(AppTheme.text('#5968FF')).backgroundColor(AppTheme.background('#EEF0FF'))
              .enabled(this.configuredLink().length > 0).onClick((): void => { this.copyDownload(); })
            Button('用浏览器打开').layoutWeight(1).height(44)
              .enabled(this.configuredLink().length > 0).onClick((): void => { this.openDownload(); })
          }.width('100%')
        }.alignItems(HorizontalAlign.Start).width('100%').padding(20)
      }.layoutWeight(1).width('100%').align(Alignment.Top)
    }.width('100%').height('100%')
  }
}
