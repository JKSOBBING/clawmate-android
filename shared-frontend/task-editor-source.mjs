import { applyPatches } from './source-patches.mjs';

const nodePaletteGroups = [
  ['操作应用', [
    ['open_app', '打开应用', '选择应用与入口'],
    ['gui_task', '操作界面', '按指令操作应用'],
  ]],
  ['采集与保存', [
    ['collection_read_pages', '读取页面文字', '读取可见文字，可翻页'],
    ['shot_summary', '截图并总结', '从当前截图提取信息'],
    ['collection_preview', '保存采集', '将页面文字保存到本机'],
  ]],
  ['流程控制', [
    ['if', '条件分支', '根据条件选择分支'],
    ['for_loop', '循环', '按次数或条件重复'],
  ]],
];

const nodePaletteDefinitions = nodePaletteGroups.flatMap(([group, entries]) =>
  entries.map(([key, label, purpose]) =>
    `  { key: '${key}', label: '${label}', group: '${group}', purpose: '${purpose}' }`)).join(',\n');

export function applyTaskEditorShell(page) {
  return applyPatches(page, [
    ['  shortLabel: string;\n  group: string;\n  accentColor: string;\n  backgroundColor: string;',
      '  group: string;\n  purpose: string;'],
    [/^const NODE_TEMPLATES: WorkflowNodeTemplate\[\] = \[[\s\S]*?^\];/m,
      `const NODE_TEMPLATE_GROUPS: string[] = [${nodePaletteGroups.map(([group]) => `'${group}'`).join(', ')}];
const NODE_TEMPLATES: WorkflowNodeTemplate[] = [
${nodePaletteDefinitions}
];
const TASK_EDITOR_ACTION_BAR_HEIGHT: number = 62;
const TASK_EDITOR_ACTION_BAR_BOTTOM_MARGIN: number = 12;
const TASK_EDITOR_BOTTOM_INSET: number = TASK_EDITOR_ACTION_BAR_HEIGHT + TASK_EDITOR_ACTION_BAR_BOTTOM_MARGIN;`],
    ["import { TaskAppIcon } from '../../components/TaskAppIcon';", `import { TaskAppIcon } from '../../components/TaskAppIcon';
import { TaskSettingsDialog } from '../../components/TaskSettingsDialog';`],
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
      this.toolSchemaText, this.collectionFieldsDraft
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
    ['  private saveEditor(): void {', `  private validateTaskEditorCollectionFields(schema: WorkflowJsonMap): void {
    if (!schema || typeof schema !== 'object' || Array.isArray(schema)) {
      throw new Error('结构化采集字段应为 JSON 对象');
    }
    const names = Object.keys(schema);
    if (names.length < 1 || names.length > 12 || ArkJSON.stringify(schema).length > 8000) {
      throw new Error('结构化采集支持 1 至 12 个字段，总长最多 8000 字');
    }
    for (const name of names) {
      if (!/^[A-Za-z0-9_]{1,40}$/.test(name)) {
        throw new Error('采集字段名应为 1 至 40 个字母、数字或下划线');
      }
      const value = schema[name];
      if (!value || typeof value !== 'object' || Array.isArray(value)) {
        throw new Error('请为采集字段 ' + name + ' 填写类型');
      }
      const rule = value as WorkflowJsonMap;
      const type = rule['type'];
      const description = rule['description'];
      if (Object.keys(rule).some((key: string): boolean => key !== 'type' && key !== 'description') ||
        typeof type !== 'string' || !['string', 'integer', 'number', 'boolean'].includes(type) ||
        (description !== undefined && (typeof description !== 'string' || description.length > 300))) {
        throw new Error('请检查采集字段 ' + name + ' 的类型和说明');
      }
    }
  }

  private taskEditorCollectionFieldsError(): string {
    const text = this.collectionFieldsDraft.trim();
    if (text.length === 0) { return ''; }
    try {
      this.validateTaskEditorCollectionFields(ArkJSON.parse(text) as WorkflowJsonMap);
      return '';
    } catch (error) {
      return (error as Error).message || '请检查结构化采集字段的 JSON 格式';
    }
  }

  private applyTaskEditorCollectionFields(step: WorkflowStep, throwOnError: boolean): void {
    const text = this.collectionFieldsDraft.trim();
    const existing = step.collection_fields === undefined ? '' : ArkJSON.stringify(step.collection_fields, null, 2);
    if (text === existing) { return; }
    if (text.length === 0) {
      step.collection_fields = undefined;
      return;
    }
    const error = this.taskEditorCollectionFieldsError();
    if (error.length > 0) {
      if (throwOnError) { throw new Error(error); }
      return;
    }
    step.collection_fields = ArkJSON.parse(text) as WorkflowJsonMap;
  }

  private validateTaskEditorOperation(step: WorkflowStep): void {
    const mode = step.operation_mode || 'model';
    if (mode !== 'model' && mode !== 'swipe' && mode !== 'wait') { throw new Error('请选择操作方式'); }
    if (mode === 'wait') {
      const seconds = step.seconds ?? 1;
      if (!Number.isInteger(seconds) || seconds < 0 || seconds > 600) { throw new Error('等待秒数应为 0 至 600 的整数'); }
      return;
    }
    if (mode === 'swipe') {
      if (!['up', 'down', 'left', 'right'].includes(step.direction ?? 'down')) { throw new Error('请选择滑动方向'); }
      const duration = step.duration_ms;
      if (duration !== undefined && (!Number.isInteger(duration) || duration < 80 || duration > 5000)) {
        throw new Error('滑动时长应为 80 至 5000 毫秒');
      }
      const points: (number | undefined)[] = [step.start_x, step.start_y, step.end_x, step.end_y];
      if (points.some((point: number | undefined): boolean => point !== undefined)) {
        if (points.some((point: number | undefined): boolean => point === undefined || !Number.isInteger(point) || point < 0) ||
          (step.start_x === step.end_x && step.start_y === step.end_y)) {
          throw new Error('请填写四个非负坐标，起点和终点应不同');
        }
      }
      return;
    }
    const instruction = (step.task_description || '').trim();
    if (instruction.length === 0 || instruction.length > 1000) {
      throw new Error('请填写 1–1000 字的操作指令（节点 ' + String(step.id) + '）');
    }
  }

  private validateTaskEditorOperations(steps: WorkflowStep[]): void {
    for (const step of steps) {
      if (step.type === 'gui_task' && step.action === 'gui_operation') {
        this.validateTaskEditorOperation(step);
      } else if (step.action === 'collection_read_pages') {
        const limit = step.item_limit ?? 0;
        if (!Number.isInteger(limit) || limit < 0 || limit > 80) { throw new Error('最多读取条数应为 0 至 80 的整数'); }
        if (step.collection_fields !== undefined) {
          this.validateTaskEditorCollectionFields(step.collection_fields);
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
    [`    step.name = this.nodeNameDraft;
    step.on_error = this.nodeOnErrorDraft.length > 0 ? this.nodeOnErrorDraft : 'stop';`, `    if (step.action === 'collection_read_pages') { this.applyTaskEditorCollectionFields(step, throwOnError); }
    step.name = this.nodeNameDraft;
    step.on_error = this.nodeOnErrorDraft.length > 0 ? this.nodeOnErrorDraft : 'stop';`],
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
    ["return this.isOpenAppStep(step, path) ? '打开应用' : 'GUI 任务';",
      "return this.isOpenAppStep(step, path) ? '打开应用' : '操作界面';"],
    ["      return 'If 条件';", "      return '条件分支';"],
    ["      return step.task_description || '智能 GUI 操作';", "      return step.task_description || '填写操作指令';"],
    ["condition: { left: '${steps.2.output.response}', operator: 'contains', right: '关键词' },",
      "condition: { left: '', operator: '==', right: true },"],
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
    Column({ space: 8 }) {
      ForEach(NODE_TEMPLATE_GROUPS, (group: string): void => {
        this.EditorPaletteGroup(group)
      }, (group: string): string => group)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private EditorPaletteGroup(group: string) {
    Column({ space: 4 }) {
      Text(group).fontSize(12).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_secondary'))
      Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.SpaceBetween }) {
        ForEach(NODE_TEMPLATES.filter((item: WorkflowNodeTemplate): boolean => item.group === group),
          (item: WorkflowNodeTemplate): void => {
            Button({ type: ButtonType.Normal }) {
              Column({ space: 2 }) {
                Text(item.label).fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
                Text(item.purpose).fontSize(10).fontColor($r('app.color.ui_text_secondary'))
              }.width('100%').alignItems(HorizontalAlign.Start)
            }.width('48%').height(48).padding({ left: 8, right: 8 }).borderRadius(10)
              .backgroundColor($r('app.color.ui_surface_soft')).margin({ bottom: 4 })
              .accessibilityText(item.label + '，' + item.purpose)
              .onClick((): void => { this.chooseTaskEditorNode(item.key); })
          }, (item: WorkflowNodeTemplate): string => item.key)
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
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
    }.width('92%').constraintSize({ maxWidth: 720 })
  }

  @Builder private EditorInfoContents() {
    Column({ space: 8 }) {
      this.WorkflowMetaPanel()
      Button('编辑 JSON', { type: ButtonType.Normal })
        .width('100%').height(44).borderRadius(12).fontSize(14)
        .fontColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
        .onClick((): void => {
          this.switchEditorMode('json');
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

  @Builder private TaskEditorActionBar() {
    Row({ space: 4 }) {
      Button('‹', { type: ButtonType.Normal }).width(44).height(44).padding(0).fontSize(28).flexShrink(0)
        .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
        .accessibilityText('返回').onClick((): void => { this.requestCloseEditor(); })
      Image($r('app.media.clawmate_secretary')).width(40).height(42).objectFit(ImageFit.Contain)
        .flexShrink(0).accessibilityLevel('no')
      if (this.editorMode === 'json') {
        Button('返回节点', { type: ButtonType.Normal }).layoutWeight(1).height(44)
          .fontSize(14).fontWeight(FontWeight.Medium).padding({ left: 4, right: 4 })
          .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .onClick((): void => { this.switchEditorMode('graph'); })
      } else if (this.editingTaskId.length === 0) {
        Button({ type: ButtonType.Normal }) {
          Column({ space: 1 }) {
            Text('新建任务').fontSize(14).fontWeight(FontWeight.Medium)
              .fontColor($r('app.color.ui_text_primary'))
            Text(this.workflowDescriptionDraft.trim() || '填写任务名称').fontSize(12)
              .fontColor($r('app.color.ui_text_secondary')).width('100%')
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }.width('100%').alignItems(HorizontalAlign.Start)
        }.layoutWeight(1).height(48).padding({ left: 4, right: 4 })
          .backgroundColor(Color.Transparent).accessibilityDescription('打开任务信息，设置名称和分类')
          .enabled(this.taskEditorDragPath.length === 0).onClick((): void => { this.editorInfoOpen = true; })
          .bindContentCover($$$$this.editorInfoOpen, this.EditorInfoDialog(), {
            modalTransition: ModalTransition.NONE, enableSafeArea: true
          })
      } else {
        Text(this.workflowDescriptionDraft.trim() || '未命名任务').layoutWeight(1).fontSize(14)
          .fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
          .margin({ left: 4, right: 4 }).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      Button('保存', { type: ButtonType.Capsule }).height(44).padding({ left: 14, right: 14 }).flexShrink(0)
        .constraintSize({ minWidth: 64 }).fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor($r('app.color.ui_text_on_fill')).backgroundColor($r('app.color.ui_accent_blue'))
        .enabled(!this.flowStructureBusy && this.taskEditorDragPath.length === 0)
        .onClick((): void => { this.saveEditor(); })
    }
    .width('92%').constraintSize({ maxWidth: 720 }).height(TASK_EDITOR_ACTION_BAR_HEIGHT)
    .padding({ left: 6, right: 8 }).borderRadius(TASK_EDITOR_ACTION_BAR_HEIGHT / 2)
    .backgroundColor($r('app.color.ui_surface')).border({ width: 1, color: $r('app.color.ui_border') })
    .shadow(ShadowStyle.OUTER_DEFAULT_MD).margin({ bottom: TASK_EDITOR_ACTION_BAR_BOTTOM_MARGIN }).zIndex(1)
  }

  @Builder private TaskPageViewport() {
    Stack({ alignContent: Alignment.Bottom }) {
      this.PageContent()
      if (this.editorOpen) {
        this.TaskEditorActionBar()
      }
    }.width('100%').height('100%')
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
      Blank().height(0)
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
    ['        Blank().height(110)', `        if (this.editorOpen) { Blank().height(TASK_EDITOR_BOTTOM_INSET + 12) }
        else { Blank().height(110) }`],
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
    [`      pageBackgroundColor: '#F4F7FB',
      scrollers: [this.pageScroller],
      headerBuilder: (): void => { this.PageHeader(); },
      contentBuilder: (): void => { this.PageContent(); }`, `      pageBackgroundColor: '#F4F7FB',
      hideHeader: this.editorOpen,
      scrollers: [this.pageScroller],
      headerBuilder: (): void => { this.PageHeader(); },
      contentBuilder: (): void => { this.TaskPageViewport(); }`],
  ]);
}
