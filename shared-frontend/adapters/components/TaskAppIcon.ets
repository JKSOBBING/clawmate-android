import Bridge from '@arkui-x.bridge';
import { taskTargetPackage } from '../platform/TaskTargetApp';
import { WorkflowTask } from '../utils/WorkflowTypes';

@Component
export struct TaskAppIcon {
  @Require @Prop @Watch('refresh') task: WorkflowTask;
  @Prop filesDir: string = '';
  @State private iconUri: string = '';
  private request: number = 0;

  aboutToAppear(): void { this.refresh(); }
  aboutToDisappear(): void { this.request++; }

  private async refresh(): Promise<void> {
    const request = ++this.request;
    this.iconUri = '';
    try {
      const pkg = taskTargetPackage(this.filesDir, this.task);
      if (!pkg) { return; }
      const uri = await Bridge.createBridge('ClawMatePlatform').callMethod('taskAppIcon', pkg) as string;
      if (request === this.request && uri) { this.iconUri = uri; }
    } catch (error) {
      // Show the icon only when Android returns it for the configured app.
    }
  }

  build() {
    Stack() {
      if (this.iconUri !== '') {
        Image(this.iconUri).width('100%').height('100%').borderRadius(9).objectFit(ImageFit.Contain)
          .onError((): void => { this.iconUri = ''; })
      }
    }.width(34).height(34).flexShrink(0)
  }
}
