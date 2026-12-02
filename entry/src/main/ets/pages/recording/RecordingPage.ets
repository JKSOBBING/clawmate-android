import { RecordingContent, RecordingVisibility } from './RecordingContent';

@Entry
@Component
struct RecordingPage {
  private visibility: RecordingVisibility = new RecordingVisibility();

  onPageShow(): void { this.visibility.show(); }
  onPageHide(): void { this.visibility.hide(); }

  build() {
    RecordingContent({ visibility: this.visibility })
  }
}
