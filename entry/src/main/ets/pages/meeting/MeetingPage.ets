import { router } from '@kit.ArkUI';

// Preserve callers of the original Android route and their back stack.
@Entry
@Component
struct MeetingPage {
  aboutToAppear(): void {
    router.replaceUrl({ url: 'pages/recording/RecordingPage', params: router.getParams() });
  }

  build() {
    Column() {}
  }
}
