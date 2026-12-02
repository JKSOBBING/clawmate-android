import { RecordingContent, RecordingVisibility } from '../recording/RecordingContent';

// Legacy Android route. Render the same screen in the current router entry.
@Entry
@Component
struct MeetingPage {
  private visibility: RecordingVisibility = new RecordingVisibility();

  onPageShow(): void { this.visibility.show(); }
  onPageHide(): void { this.visibility.hide(); }

  build() {
    RecordingContent({ visibility: this.visibility })
  }
}
