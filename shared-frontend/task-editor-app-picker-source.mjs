import { applyPatches } from './source-patches.mjs';

const appIcon = `@Component
struct TaskEditorInstalledAppIcon {
  @Prop @Watch('onPackageChanged') packageName: string = '';
  @Prop iconSize: number = 38;
  @Prop loadImmediately: boolean = false;
  @State private iconUri: string = '';
  private iconRequest: number = 0;
  private startedPackage: string = '';
  private visible: boolean = false;

  aboutToAppear(): void {
    if (this.loadImmediately) { this.loadIcon(); }
  }

  aboutToDisappear(): void {
    this.iconRequest++;
    this.startedPackage = '';
    this.visible = false;
  }

  private onPackageChanged(): void {
    this.iconRequest++;
    this.startedPackage = '';
    this.iconUri = '';
    if (this.loadImmediately || this.visible) { this.loadIcon(); }
  }

  private async loadIcon(): Promise<void> {
    const pkg = this.packageName;
    if (!pkg || this.startedPackage === pkg) { return; }
    this.startedPackage = pkg;
    const request = ++this.iconRequest;
    try {
      const uri = await Bridge.createBridge('ClawMatePlatform').callMethod('taskAppIcon', pkg) as string;
      if (request === this.iconRequest && pkg === this.packageName) { this.iconUri = uri || ''; }
    } catch (error) {
      // The placeholder remains visible if Android cannot load the app artwork.
    }
  }

  @Builder private AppArtwork(uri: string) {
    Image(uri).width('100%').height('100%').borderRadius(9).objectFit(ImageFit.Contain)
      .onError((): void => { if (this.iconUri === uri) { this.iconUri = ''; } })
  }

  build() {
    Stack() {
      if (this.iconUri.length > 0) {
        this.AppArtwork(this.iconUri)
      } else {
        SymbolGlyph($r('sys.symbol.rectangle_stack')).fontSize(18)
          .fontColor([$r('app.color.ui_accent_blue')])
      }
    }
    .width(this.iconSize).height(this.iconSize).flexShrink(0).borderRadius(9)
    .backgroundColor($r('app.color.ui_surface_soft'))
    .onVisibleAreaChange([0.0], (visible: boolean): void => {
      this.visible = visible;
      if (visible) { this.loadIcon(); }
    })
  }
}

`;

const appPicker = `  private async chooseCollectionApp(reportErrors: boolean = true): Promise<void> {
    const request = ++this.taskEditorAppListRequest;
    const node = this.selectedStep();
    try {
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('guiCollectionApps') as string;
      const apps = ArkJSON.parse(raw) as CollectionAppChoice[];
      if (request !== this.taskEditorAppListRequest || !this.editorOpen ||
          (reportErrors && this.selectedStep() !== node)) { return; }
      this.collectionApps = apps;
    } catch (error) {
      if (reportErrors && request === this.taskEditorAppListRequest && this.editorOpen &&
          this.selectedStep() === node) {
        showToastSafely('无法读取已安装应用，请重试', 2200);
      }
    } finally {
      if (request === this.taskEditorAppListRequest) { this.taskEditorAppPickerLoading = false; }
    }
  }

  private openTaskEditorAppPicker(): void {
    const node = this.selectedStep();
    if (!this.editorOpen || !node || node.action !== 'collection_open_app') { return; }
    this.taskEditorAppPickerNode = node;
    this.taskEditorAppPickerLoading = this.collectionApps.length === 0;
    this.taskEditorAppPickerOpen = true;
    this.chooseCollectionApp();
  }

  private closeTaskEditorAppPicker(): void {
    this.taskEditorAppListRequest++;
    this.taskEditorAppPickerOpen = false;
    this.taskEditorAppPickerLoading = false;
    this.taskEditorAppPickerNode = null;
  }

  private selectTaskEditorApp(packageName: string): void {
    const node = this.selectedStep();
    if (!this.editorOpen || !this.taskEditorAppPickerOpen || !node ||
        node !== this.taskEditorAppPickerNode || node.action !== 'collection_open_app' ||
        !this.collectionApps.some((app: CollectionAppChoice): boolean => app.packageName === packageName)) { return; }
    this.closeTaskEditorAppPicker();
    if (node.package_name !== packageName) {
      this.taskEditorAppPackageDraft = packageName;
      this.updateSelectedStringField('package_name', packageName);
    }
  }

  @Builder private TaskEditorAppTargetField() {
    Column({ space: 3 }) {
      this.FieldLabel('目标应用')
      Button({ type: ButtonType.Normal }) {
        Row({ space: 8 }) {
          TaskEditorInstalledAppIcon({ packageName: this.taskEditorAppPackageDraft, iconSize: 30, loadImmediately: true })
          Text(this.taskEditorAppLabel(this.taskEditorAppPackageDraft) || '选择已安装的应用')
            .fontSize(13).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
            .textAlign(TextAlign.Start).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          SymbolGlyph($r('sys.symbol.chevron_right')).fontSize(13)
            .fontColor([$r('app.color.ui_text_secondary')])
        }.width('100%')
      }.width('100%').height(48).padding({ left: 8, right: 10 }).borderRadius(8)
        .backgroundColor($r('app.color.ui_surface_soft'))
        .accessibilityText('目标应用，' + (this.taskEditorAppLabel(this.taskEditorAppPackageDraft) || '选择已安装的应用'))
        .onClick((): void => { this.openTaskEditorAppPicker(); })
        .bindContentCover($$$$this.taskEditorAppPickerOpen, this.TaskEditorAppPickerDialog(), {
          modalTransition: ModalTransition.NONE,
          enableSafeArea: true,
          onWillDismiss: (action: DismissContentCoverAction): void => {
            action.dismiss();
            this.closeTaskEditorAppPicker();
          },
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private TaskEditorAppPickerDialog() {
    TaskSettingsDialog({
      title: '选择应用',
      onClose: (): void => { this.closeTaskEditorAppPicker(); },
      contentBuilder: (): void => { this.TaskEditorAppPickerContents(); }
    })
  }

  @Builder private TaskEditorAppPickerContents() {
    Column({ space: 8 }) {
      if (this.collectionApps.length > 0) {
        Grid() {
          ForEach(this.collectionApps, (app: CollectionAppChoice): void => {
            GridItem() {
              this.TaskEditorAppTile(app, app.packageName === this.taskEditorAppPackageDraft)
            }
          }, (app: CollectionAppChoice): string => app.packageName)
        }.width('100%').height(Math.min(358, Math.ceil(this.collectionApps.length / 4) * 84))
          .columnsTemplate('1fr 1fr 1fr 1fr').columnsGap(4).rowsGap(4).scrollBar(BarState.Auto)
      } else if (this.taskEditorAppPickerLoading) {
        Text('正在读取已安装应用').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
          .width('100%').height(44).textAlign(TextAlign.Center)
      } else {
        Text('暂无可选应用').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
          .width('100%').textAlign(TextAlign.Center)
        Button('重新读取', { type: ButtonType.Normal }).height(44)
          .fontSize(13).fontColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
          .onClick((): void => { this.taskEditorAppPickerLoading = true; this.chooseCollectionApp(); })
      }
    }.width('100%')
  }

  @Builder private TaskEditorAppTile(app: CollectionAppChoice, selected: boolean) {
    Button({ type: ButtonType.Normal }) {
      Column({ space: 3 }) {
        TaskEditorInstalledAppIcon({ packageName: app.packageName, iconSize: 38 })
        Text(app.label || app.packageName).width('100%').fontSize(12).textAlign(TextAlign.Center)
          .fontColor($r('app.color.ui_text_primary')).maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }.width('100%')
    }.width('100%').height(80).padding({ left: 2, right: 2, top: 4, bottom: 4 }).borderRadius(10)
      .backgroundColor(selected ? $r('app.color.ui_surface_soft') : Color.Transparent)
      .border({ width: 1, color: selected ? $r('app.color.ui_accent_blue') : Color.Transparent })
      .accessibilityText((app.label || app.packageName) + (selected ? '，已选择' : ''))
      .onClick((): void => { this.selectTaskEditorApp(app.packageName); })
  }

`;

export function applyTaskEditorAppPicker(page) {
  return applyPatches(page, [
    ['@Component\nexport struct TaskPage {', appIcon + '@Component\nexport struct TaskPage {'],
    ['  @State private collectionApps: CollectionAppChoice[] = [];', `  @State private collectionApps: CollectionAppChoice[] = [];
  @State private taskEditorAppPackageDraft: string = '';
  @State private taskEditorAppPickerOpen: boolean = false;
  @State private taskEditorAppPickerLoading: boolean = false;
  private taskEditorAppPickerNode: WorkflowStep | null = null;
  private taskEditorAppListRequest: number = 0;`],
    [`    if (!this.editorOpen) {
      this.cancelTaskEditorNodeDrag();`, `    if (!this.editorOpen) {
      this.closeTaskEditorAppPicker();
      this.cancelTaskEditorNodeDrag();`],
    ["    this.nodeIdDraft = '';", "    this.nodeIdDraft = '';\n    this.taskEditorAppPackageDraft = '';"],
    ['    this.nodeIdDraft = String(step.id);', `    this.nodeIdDraft = String(step.id);
    this.taskEditorAppPackageDraft = step.package_name || '';`],
    ["      const label = this.taskEditorAppLabel(step.package_name || '');", `      const packageName = item.path === this.selectedPath ? this.taskEditorAppPackageDraft : step.package_name || '';
      const label = this.taskEditorAppLabel(packageName);`],
    [/^  private async chooseCollectionApp\([\s\S]*?(?=^  private updateCollectionPages\()/m, appPicker],
    [/^        Column\(\{ space: 3 \}\) \{\n          this\.FieldLabel\('目标应用'\)\n[\s\S]*?^        \}\.width\('100%'\)\.alignItems\(HorizontalAlign\.Start\)$/m,
      `        this.TaskEditorAppTargetField()`],
  ]);
}
