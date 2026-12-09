import { RecordingContent, RecordingVisibility } from '../recording/RecordingContent';

// Legacy Android route. Render the same screen in the current router entry.
@Entry
@Component
struct MeetingPage {
  private pageLifecycle: RecordingVisibility = new RecordingVisibility();

  onPageShow(): void { this.pageLifecycle.show(); }
  onPageHide(): void { this.pageLifecycle.hide(); }
  onBackPress(): boolean { return this.pageLifecycle.back(); }

  build() {
    Stack() {
      RecordingContent({ pageLifecycle: this.pageLifecycle })
    }.width('100%').height('100%')
  }
}
