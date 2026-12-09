import { router } from '@kit.ArkUI';
import { RecordingContent, RecordingVisibility } from './RecordingContent';

interface RecordingRoute { classroom?: boolean; }

@Entry
@Component
struct RecordingPage {
  private pageLifecycle: RecordingVisibility = new RecordingVisibility();
  @State private startInClassroom: boolean = false;

  aboutToAppear(): void { this.startInClassroom = (router.getParams() as RecordingRoute | undefined)?.classroom === true; }
  onPageShow(): void { this.pageLifecycle.show(); }
  onPageHide(): void { this.pageLifecycle.hide(); }
  onBackPress(): boolean { return this.pageLifecycle.back(); }

  build() {
    Stack() {
      RecordingContent({ pageLifecycle: this.pageLifecycle, startInClassroom: this.startInClassroom })
    }.width('100%').height('100%')
  }
}
