import { RecordingContent, RecordingVisibility } from './RecordingContent';

@Entry
@Component
struct RecordingPage {
  private pageLifecycle: RecordingVisibility = new RecordingVisibility();

  onPageShow(): void { this.pageLifecycle.show(); }
  onPageHide(): void { this.pageLifecycle.hide(); }

  build() {
    Stack() {
      RecordingContent({ pageLifecycle: this.pageLifecycle })
    }.width('100%').height('100%')
  }
}
