import { applyPatches } from './source-patches.mjs';

export function applyTaskEditorShell(page) {
  return applyPatches(page, [
    ["import { TaskAppIcon } from '../../components/TaskAppIcon';", `import { TaskAppIcon } from '../../components/TaskAppIcon';
import { TaskSettingsDialog } from '../../components/TaskSettingsDialog';
import { WorkflowSwipeConfig } from '../../platform/WorkflowSwipeConfig';`],
    [`this.selectedStepAction() === 'collection_read_pages' && this.editorWorkflow.steps.length > 0 &&
            this.editorWorkflow.steps[0].package_name === 'me.ele'`,
      `this.selectedStepAction() === 'collection_read_pages' &&
            WorkflowSwipeConfig.targetPackage(this.editorWorkflow.steps) === 'me.ele'`],
    ['  @State editorOpen: boolean = false;', `  @Link @Watch('onTaskEditorOpenChanged') editorOpen: boolean;
  @State private editorInfoOpen: boolean = false;
  @State private editorPaletteOpen: boolean = false;
  private editorPaletteParentPath: string = '';
  private editorPaletteBranch: string = ROOT_BRANCH;
  private editorWorkflowBaseline: string = '';
  private editorSceneBaseline: number = 0;
  private editorNodeDraftBaseline: string = '';
  private editorClosePending: boolean = false;`],
    ['if (this.active && this.configViewOpen) { this.closeConfigView(); }',
      'if (this.active && (this.editorOpen || this.configViewOpen)) { this.closeConfigView(); }'],
    [/^  private requestCloseEditor\(\): void \{[\s\S]*?^  \}/m, `  private requestCloseEditor(): void {
    if (this.editorClosePending) { return; }
    if (!this.editorHasUnsavedChanges()) {
      this.editorOpen = false;
      return;
    }
    this.editorClosePending = true;
    promptAction.showDialog({ alignment: DialogAlignment.Center,
      backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD,
      title: '放弃当前编辑？', message: '未保存的修改将丢失。', buttons: [
        { text: '继续编辑', color: '#65718B' }, { text: '放弃修改', color: '#276EF1' }
      ] }).then((result: promptAction.ShowDialogSuccessResponse): void => {
        if (result.index === 1) { this.editorOpen = false; }
      }).catch(() => {}).finally((): void => { this.editorClosePending = false; });
  }

  private captureEditorBaseline(): void {
    this.editorWorkflowBaseline = ArkJSON.stringify(this.editorWorkflow);
    this.editorSceneBaseline = this.editorSceneId;
  }

  private editorNodeDraftSnapshot(): string {
    const values: string[] = [
      this.nodeNameDraft, this.nodeOnErrorDraft, this.openAppNameDraft, this.guiTaskDraft,
      this.actionFileNameDraft, this.summaryQuestionDraft, String(this.summaryBlockingDraft),
      this.loopTimesDraft, this.loopMaxTimesDraft, this.conditionLeftDraft, this.conditionOperatorDraft,
      this.conditionRightDraft, this.breakLeftDraft, this.breakOperatorDraft, this.breakRightDraft,
      this.toolSchemaText
    ];
    return ArkJSON.stringify(values);
  }

  private editorHasUnsavedChanges(): boolean {
    if (this.editorSceneId !== this.editorSceneBaseline) { return true; }
    try {
      if (this.editorMode === 'json') {
        return ArkJSON.stringify(ArkJSON.parse(this.editorText)) !== this.editorWorkflowBaseline;
      }
      return ArkJSON.stringify(this.editorWorkflow) !== this.editorWorkflowBaseline ||
        this.workflowNameDraft !== this.workflowNameText() ||
        this.workflowDescriptionDraft !== this.workflowDescriptionText() ||
        this.contextToText(this.readEditorContextDraft()) !== this.contextToText(this.editorWorkflow.context) ||
        (this.selectedPath.length > 0 && this.editorNodeDraftSnapshot() !== this.editorNodeDraftBaseline);
    } catch (error) {
      // Keep malformed unsaved JSON available to correct or discard.
      return true;
    }
  }

  private onTaskEditorOpenChanged(): void {
    this.cancelConfigTaskScroll();
    this.pageScroller.scrollTo({ xOffset: 0, yOffset: 0, animation: false });
    if (this.editorOpen && this.collectionApps.length === 0) { this.chooseCollectionApp(false); }
    if (!this.editorOpen) {
      this.cancelTaskEditorNodeDrag();
      this.editorInfoOpen = false;
      this.editorPaletteOpen = false;
      this.selectedPath = '';
      this.editingTaskId = '';
      if (this.configViewOpen) { this.pendingConfigTaskId = this.focusedConfigTaskId; }
    }
  }`],
    [/^  private openTaskHomeCreate\(\): void \{[\s\S]*?^  \}/m, `  private openTaskHomeCreate(): void {
    if (this.isTaskExecutionBusy()) { return; }
    if (this.taskHomeSceneId !== ALL_TASK_SCENES) { this.taskScene = this.taskHomeSceneId; }
    this.openCreateEditor();
  }`],
    [/^  private openTaskHomeEdit\(taskId: string\): void \{[\s\S]*?^  \}/m, `  private openTaskHomeEdit(taskId: string): void {
    if (!this.isTaskExecutionBusy()) { this.openEditEditor(taskId); }
  }`],
    ["this.selectedPath = this.editorWorkflow.steps.length > 0 ? this.makePath('', ROOT_BRANCH, 0) : '';", "this.selectedPath = '';"],
    [`  private isOpenAppStep(step: WorkflowStep, path: string): boolean {
    if (step.type !== 'gui_task') {`, `  private isOpenAppStep(step: WorkflowStep, path: string): boolean {
    if (step.type !== 'gui_task' || step.action === 'gui_operation') {`],
    [`    } else if (step.type === 'tool') {
      step.tool_name = 'vlm_qa';`, `    } else if (step.type === 'tool') {
      step.tool_name = step.tool_name || 'vlm_qa';`],
    ['  private saveEditor(): void {', `  private validateTaskEditorOperations(steps: WorkflowStep[]): void {
    for (const step of steps) {
      if (step.type === 'gui_task' && step.action === 'gui_operation') {
        const instruction = (step.task_description || '').trim();
        if (instruction.length === 0 || instruction.length > 1000) {
          throw new Error('请填写 1–1000 字的操作指令（GUI 任务，节点 ' + String(step.id) + '）');
        }
      }
      if (step.steps) { this.validateTaskEditorOperations(step.steps); }
      if (step.then_steps) { this.validateTaskEditorOperations(step.then_steps); }
      if (step.else_steps) { this.validateTaskEditorOperations(step.else_steps); }
    }
  }

  private saveEditor(): void {`],
    [`      let task = WorkflowStorage.createTaskFromJson(this.filesDir, this.editorSceneId, this.editorText, this.editingTaskId);`, `      const workflow = this.editorMode === 'graph' ? this.editorWorkflow : WorkflowStorage.validateWorkflowJson(this.editorText, false);
      this.validateTaskEditorOperations(workflow.steps);
      let task = WorkflowStorage.createTaskFromJson(this.filesDir, this.editorSceneId, this.editorText, this.editingTaskId);`],
    [/^( {4,6})this\.editorOpen = true;$/gm, '$1this.captureEditorBaseline();\n$1this.editorOpen = true;', { expected: 2 }],
    [/^  private applyContextDraft\(\): void \{[\s\S]*?^  \}/m, `  private readEditorContextDraft(): WorkflowJsonMap {
    const text = this.editorContextText.trim();
    return text.length > 0 ? ArkJSON.parse(text) as WorkflowJsonMap : {};
  }

  private applyContextDraft(): void {
    const context = this.readEditorContextDraft();
    if (this.contextToText(context) !== this.contextToText(this.editorWorkflow.context)) {
      this.editorWorkflow.context = context;
    }
  }`],
    [`  private applyWorkflowMetaDraft(): void {
    if (!this.editorWorkflow.metadata) {`, `  private applyWorkflowMetaDraft(): void {
    if (this.workflowNameDraft === this.workflowNameText() &&
      this.workflowDescriptionDraft === this.workflowDescriptionText()) { return; }
    if (!this.editorWorkflow.metadata) {`],
    [`      this.summaryBlockingDraft = pairSummary.inputs.blocking === true;
    }
  }

  private applyNodeDraftToSelection`, `      this.summaryBlockingDraft = pairSummary.inputs.blocking === true;
    }
    this.editorNodeDraftBaseline = this.editorNodeDraftSnapshot();
  }

  private applyNodeDraftToSelection`],
    [`  private applyNodeDraftToPath(path: string, throwOnError: boolean): boolean {
    let step = this.stepByPath(path);`, `  private applyNodeDraftToPath(path: string, throwOnError: boolean): boolean {
    // Visiting a node must not materialize its defaults as edits.
    if (this.editorNodeDraftSnapshot() === this.editorNodeDraftBaseline) { return false; }
    let step = this.stepByPath(path);`],
    [`      this.editorOpen = false;
      this.selectedPath = '';
      this.taskScene = this.editorSceneId;
      showToastSafely('Workflow 已保存', 1500);`, `      this.taskScene = this.editorSceneId;
      this.editorOpen = false;
      showToastSafely('任务已保存', 1500);`],
    [`        if (this.selectedPath.length === 0 && this.editorWorkflow.steps.length > 0) {
          this.selectedPath = this.makePath('', ROOT_BRANCH, 0);
        }
`, ''],
    [/^  @Builder NodePalette\(\) \{[\s\S]*?(?=^  @Builder FlowStepList\()/m, `  private openTaskEditorPalette(parentPath: string = '', branch: string = ROOT_BRANCH): void {
    if (this.flowStructureBusy || this.taskEditorDragPath.length > 0) { return; }
    this.editorPaletteParentPath = parentPath;
    this.editorPaletteBranch = branch;
    this.editorPaletteOpen = true;
  }

  private chooseTaskEditorNode(templateKey: string): void {
    this.editorPaletteOpen = false;
    if (this.editorPaletteParentPath.length > 0) {
      this.insertTemplateIntoBranch(this.editorPaletteParentPath, this.editorPaletteBranch, templateKey);
      return;
    }
    this.persistSelectedDraftInPlace();
    this.selectedPath = '';
    this.insertTemplateAfterSelection(templateKey);
  }

  @Builder private EditorPaletteDialog() {
    TaskSettingsDialog({
      title: '添加节点',
      onClose: (): void => { this.editorPaletteOpen = false; },
      contentBuilder: (): void => { this.EditorPaletteOptions(); }
    })
  }

  @Builder private EditorPaletteOptions() {
    Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.SpaceBetween }) {
      ForEach(NODE_TEMPLATES, (item: WorkflowNodeTemplate): void => {
        Button(item.label, { type: ButtonType.Normal })
          .width('48%').height(44).padding({ left: 6, right: 6 }).fontSize(13).borderRadius(10)
          .fontColor($r('app.color.ui_text_primary')).backgroundColor($r('app.color.ui_surface_soft'))
          .margin({ bottom: 8 }).onClick((): void => { this.chooseTaskEditorNode(item.key); })
      }, (item: WorkflowNodeTemplate): string => item.key)
    }.width('100%')
  }

`],
    [/^  @Builder GraphEditorPanel\(\) \{[\s\S]*?^  \}/m, `  @Builder GraphEditorPanel() {
    Column({ space: 9 }) {
      Text('流程节点').fontSize(15).fontWeight(FontWeight.Bold)
        .fontColor($r('app.color.ui_text_primary')).width('100%')
      this.FlowCanvas()
      Button('＋ 添加节点', { type: ButtonType.Normal })
        .width('100%').height(44).fontSize(14).fontWeight(FontWeight.Medium).borderRadius(12)
        .backgroundColor($r('app.color.ui_surface_soft')).fontColor($r('app.color.ui_accent_blue'))
        .border({ width: 1, color: $r('app.color.ui_border'), style: BorderStyle.Dashed })
        .enabled(!this.flowStructureBusy && this.taskEditorDragPath.length === 0)
        .onClick((): void => { this.openTaskEditorPalette(); })
        .bindContentCover($$$$this.editorPaletteOpen, this.EditorPaletteDialog(), {
          modalTransition: ModalTransition.NONE, enableSafeArea: true
        })
    }.width('100%')
  }`],
    [/^  @Builder EditorPanel\(\) \{[\s\S]*?^  \}/m, `  @Builder EditorPanel() {
    Column() {
      if (this.editorMode === 'graph') { this.GraphEditorPanel() }
      else { this.JsonEditorPanel() }
    }.width('92%').constraintSize({ maxWidth: 720 }).padding({ bottom: 24 })
  }

  @Builder private EditorInfoContents() {
    Column({ space: 8 }) {
      if (this.editorMode === 'graph') { this.WorkflowMetaPanel() }
      Button(this.editorMode === 'graph' ? '编辑 JSON' : '返回节点', { type: ButtonType.Normal })
        .width('100%').height(44).borderRadius(12).fontSize(14)
        .fontColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
        .onClick((): void => {
          this.switchEditorMode(this.editorMode === 'graph' ? 'json' : 'graph');
          this.editorInfoOpen = false;
        })
    }.width('100%')
  }

  @Builder private EditorInfoDialog() {
    TaskSettingsDialog({
      title: '任务信息',
      onClose: (): void => { this.editorInfoOpen = false; },
      contentBuilder: (): void => { this.EditorInfoContents(); }
    })
  }

  @Builder private TaskEditorHeader() {
    Row({ space: 6 }) {
      Button('‹', { type: ButtonType.Normal }).width(40).height(44).padding(0).fontSize(28)
        .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
        .accessibilityText('返回').onClick((): void => { this.requestCloseEditor(); })
      Button({ type: ButtonType.Normal }) {
        Column({ space: 1 }) {
          Text(this.editingTaskId.length > 0 ? '编辑任务' : '新建任务').fontSize(11)
            .fontColor($r('app.color.ui_text_secondary'))
          Text(this.workflowDescriptionDraft.trim() || '填写任务名称').fontSize(15).fontWeight(FontWeight.Bold)
            .fontColor($r('app.color.ui_text_primary')).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        }.width('100%').alignItems(HorizontalAlign.Start)
      }.layoutWeight(1).height(APP_HEADER_HEIGHT).padding({ left: 2, right: 2 })
        .backgroundColor(Color.Transparent).accessibilityDescription('点击打开任务信息')
        .enabled(this.taskEditorDragPath.length === 0).onClick((): void => { this.editorInfoOpen = true; })
        .bindContentCover($$$$this.editorInfoOpen, this.EditorInfoDialog(), {
          modalTransition: ModalTransition.NONE, enableSafeArea: true
        })
      Button('保存', { type: ButtonType.Normal }).height(44).padding({ left: 12, right: 12 })
        .constraintSize({ minWidth: 54 }).borderRadius(10).fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor($r('app.color.ui_text_on_fill')).backgroundColor($r('app.color.ui_accent_blue'))
        .enabled(!this.flowStructureBusy && this.taskEditorDragPath.length === 0)
        .onClick((): void => { this.saveEditor(); })
    }.width('92%').constraintSize({ maxWidth: 720 }).height(APP_HEADER_HEIGHT)
  }`],
    [/^  @Builder CreatePanel\(\) \{[\s\S]*?(?=^  @Builder TaskSceneList\()/m, ''],
    [`        Text('点击上方“新建”添加任务')
          .fontSize(12)
          .fontColor(AppTheme.text('#7B8290'))
          .margin({ top: 8 })
`, ''],
    [`        this.TaskCard(task)
        if (this.editorOpen && this.editingTaskId === task.id) {
          this.EditorPanel()
        }`, '        this.TaskCard(task)'],
    [`  @Builder PageHeader() {
    if (this.configViewOpen) {`, `  @Builder PageHeader() {
    if (this.editorOpen) {
      this.TaskEditorHeader()
    } else if (this.configViewOpen) {`],
    [`        if (this.configViewOpen) {
          this.CreatePanel()
          if (this.editorOpen && this.editingTaskId.length === 0) {
            this.EditorPanel()
          }

          Scroll() {`, `        if (this.editorOpen) {
          this.EditorPanel()
        } else if (this.configViewOpen) {
          Scroll() {`],
    ['        Blank().height(110)', '        if (!this.editorOpen) { Blank().height(110) }'],
    [`    .backgroundColor(AppTheme.background('#F4F7FB'))
    .clip(false)
  }

  build()`, `    .backgroundColor(AppTheme.background('#F4F7FB'))
    .clip(false)
    .align(this.configViewOpen && !this.editorOpen ? Alignment.Center : Alignment.Top)
    .enableScrollInteraction(this.taskEditorDragPath.length === 0)
    .onAreaChange((_previous: Area, current: Area): void => { this.measureTaskEditorViewport(current); })
  }

  build()`],
  ]);
}
