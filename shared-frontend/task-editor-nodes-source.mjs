import { applyPatches } from './source-patches.mjs';

const nodeInteractions = `  private measureTaskEditorViewport(area: Area): void {
    this.taskEditorViewportTop = parseFloat(String(area.globalPosition.y));
    const bottomInset = this.editorOpen ? TASK_EDITOR_BOTTOM_INSET : 0;
    this.taskEditorViewportHeight = Math.max(0, parseFloat(String(area.height)) - bottomInset);
  }

  private measureTaskEditorNode(path: string, area: Area): void {
    const height = parseFloat(String(area.height));
    const top = parseFloat(String(area.globalPosition.y)) + this.pageScroller.currentOffset().yOffset;
    if (Number.isFinite(top) && height > 0) {
      if (this.taskEditorBoundsVersion !== this.flowGraphVersion) {
        this.taskEditorNodeBounds.clear();
        this.taskEditorBoundsVersion = this.flowGraphVersion;
      }
      const bounds: TaskEditorNodeBounds = { top: top, height: height, version: this.flowGraphVersion };
      this.taskEditorNodeBounds.set(path, bounds);
    }
  }

  private toggleTaskEditorNode(path: string): void {
    if (this.taskEditorDragPath.length > 0 || this.flowStructureBusy) { return; }
    if (this.selectedPath !== path) {
      this.selectStep(path);
      return;
    }
    if (this.persistSelectedDraftInPlace()) { this.markWorkflowChanged(); }
    this.selectedPath = '';
    this.clearNodeDrafts();
  }

  private taskEditorNodeTitle(item: FlowRenderItem): string {
    const name = (item.step.name || '').trim();
    return name || this.taskEditorNodeType(item);
  }

  private taskEditorNodeType(item: FlowRenderItem): string {
    if (item.isPair) { return '截图并总结'; }
    const step = this.stepByPath(item.path) ?? item.step;
    if (step.action === 'gui_operation') {
      if (step.operation_mode === 'swipe') { return '滑动'; }
      if (step.operation_mode === 'wait') { return '等待'; }
    }
    return this.nodeLabel(step, item.path);
  }

  private taskEditorNodeSummary(item: FlowRenderItem): string {
    const type = this.taskEditorNodeType(item);
    const details = this.taskEditorNodeDetails(item);
    return this.taskEditorNodeTitle(item) === type ? details : (details ? type + ' · ' + details : type);
  }

  private taskEditorAppLabel(packageName: string): string {
    return this.collectionApps.find((app: CollectionAppChoice): boolean => app.packageName === packageName)?.label || packageName;
  }

  private taskEditorNodeDetails(item: FlowRenderItem): string {
    if (item.isPair && item.summary) {
      return this.summaryQuestion(item.summary);
    }
    const step = this.stepByPath(item.path) ?? item.step;
    if (step.action === 'gui_operation' && step.operation_mode === 'wait') {
      return String(step.seconds ?? 1) + ' 秒';
    }
    if (step.action === 'gui_operation' && step.operation_mode === 'swipe') {
      const direction = SWIPE_OPTIONS.find((option: SegmentOption): boolean => option.value === (step.direction || 'down'));
      const duration = step.duration_ms === undefined ? '' : ' · ' + String(step.duration_ms) + ' 毫秒';
      return (direction ? '向' + direction.label : '') + duration;
    }
    if (step.action === 'collection_open_app') {
      const label = this.taskEditorAppLabel(step.package_name || '');
      const description = (step.task_description || '').trim();
      const path = description.match(/^请打开「([^」]+)」。?$/);
      const entry = path ? path[1] : description;
      if (label && entry) { return label + ' · ' + entry; }
      return label || entry || '选择目标应用';
    }
    if (step.action === 'collection_model_read' && step.page_limit !== undefined) {
      return '最多 ' + String(step.page_limit) + ' 页 · ' + this.nodeSummary(step, item.path);
    }
    if (step.action === 'collection_read_pages') {
      const selected = this.selectedPath === item.path;
      const pages = selected ? this.collectionPageLimit : (step.page_limit ?? 1);
      const direction = selected ? this.collectionDirection : step.direction;
      const itemLimit = (step.item_limit ?? 0) > 0 ? ' · 最多 ' + String(step.item_limit) + ' 条' : '';
      const count = '最多 ' + String(pages) + ' 页' + itemLimit;
      if (direction === 'up' || direction === 'down') {
        return (direction === 'up' ? '向上翻页 · ' : '向下翻页 · ') + count;
      }
      return count;
    }
    return this.nodeSummary(step, item.path);
  }

  private taskEditorNodeIcon(item: FlowRenderItem): Resource {
    const step = this.stepByPath(item.path) ?? item.step;
    if (item.isPair) { return $r('sys.symbol.camera_aperture'); }
    if (step.type === 'if') { return $r('sys.symbol.arrow_triangle_divide'); }
    if (step.type === 'loop') { return $r('sys.symbol.arrow_2_circlepath'); }
    if (step.type === 'tool') { return $r('sys.symbol.doc_text'); }
    switch (step.action) {
      case 'collection_open_app':
      case 'weibo_open_board':
      case 'app_start':
        return $r('sys.symbol.arrow_right_and_square');
      case 'gui_operation':
        if (step.operation_mode === 'swipe') { return $r('sys.symbol.arrow_up_and_down_square_portrait'); }
        if (step.operation_mode === 'wait') { return $r('sys.symbol.clock'); }
        return $r('sys.symbol.hand_tap');
      case 'click':
        return $r('sys.symbol.hand_tap');
      case 'collection_navigate':
        return $r('sys.symbol.arrow_bounce_right');
      case 'collection_read_pages':
        return $r('sys.symbol.doc_plaintext');
      case 'collection_model_read':
        return $r('sys.symbol.eye');
      case 'collection_preview':
      case 'weibo_preview':
        return $r('sys.symbol.archivebox');
      case 'weibo_select_hot':
        return $r('sys.symbol.square_grid_2x2');
      case 'weibo_read_hot':
        return $r('sys.symbol.list_bullet');
      case 'xhs_public_notes':
        return $r('sys.symbol.magnifyingglass');
      case 'screenshot':
        return $r('sys.symbol.camera');
      case 'input':
      case 'keyevent':
        return $r('sys.symbol.keyboard');
      case 'swipe':
      case 'swipe_with_coords':
        return $r('sys.symbol.arrow_up_and_down_square_portrait');
      case 'sleep':
        return $r('sys.symbol.clock');
      case 'app_stop':
        return $r('sys.symbol.stop_circle');
    }
    if (step.type === 'gui_task') {
      return this.isOpenAppStep(step, item.path) ? $r('sys.symbol.arrow_right_and_square') : $r('sys.symbol.hand_tap');
    }
    return $r('sys.symbol.square_dashed');
  }

  private taskEditorCanDrag(path: string): boolean {
    return !this.flowStructureBusy && (this.canMoveStepAtPath(path, -1) || this.canMoveStepAtPath(path, 1));
  }

  private beginTaskEditorNodeDrag(path: string): void {
    const bounds = this.taskEditorNodeBounds.get(path);
    if (!this.taskEditorCanDrag(path) || !bounds || bounds.version !== this.flowGraphVersion) { return; }
    this.cancelTaskEditorNodeDrag();
    this.taskEditorDragInitialScroll = this.pageScroller.currentOffset().yOffset;
    this.taskEditorDragOriginY = bounds.top + Math.min(bounds.height, 64) / 2 - this.taskEditorDragInitialScroll;
    this.taskEditorDragPath = path;
  }

  private updateTaskEditorNodeDrag(path: string, offset: number): void {
    if (this.taskEditorDragPath !== path || !Number.isFinite(offset)) { return; }
    this.taskEditorDragGestureOffset = offset;
    this.updateTaskEditorDropTarget();
    const pointer = this.taskEditorDragOriginY + offset;
    const top = this.taskEditorViewportTop;
    const height = this.taskEditorViewportHeight;
    const edge = Math.min(48, height / 5);
    if (!(edge > 0) || !Number.isFinite(top)) { return; }
    const bottom = top + height;
    let scrollDelta = 0;
    if (pointer < top + edge) { scrollDelta = -Math.min(18, (top + edge - pointer) / 3); }
    if (pointer > bottom - edge) { scrollDelta = Math.min(18, (pointer - bottom + edge) / 3); }
    this.taskEditorDragScrollDelta = scrollDelta;
    if (scrollDelta === 0) {
      this.stopTaskEditorDragScroll();
    } else if (this.taskEditorDragScrollTimer < 0) {
      this.taskEditorDragScrollTimer = setInterval((): void => {
        if (this.taskEditorDragPath.length > 0) {
          this.pageScroller.scrollBy(0, this.taskEditorDragScrollDelta);
          this.updateTaskEditorDropTarget();
        }
      }, 40);
    }
  }

  private updateTaskEditorDropTarget(): void {
    const path = this.taskEditorDragPath;
    const container = this.renderContainerByPath(path);
    const source = this.pathIndex(path);
    if (!container || source < 0 || source >= container.length) { return; }
    const scroll = this.pageScroller.currentOffset().yOffset;
    const offset = this.taskEditorDragGestureOffset + scroll - this.taskEditorDragInitialScroll;
    this.taskEditorDragPreviewOffset = offset;
    const pointer = this.taskEditorDragOriginY + this.taskEditorDragGestureOffset + scroll;
    const down = offset > 0;
    let target = '';
    for (let index = 0; index < container.length; index += this.stepGroupLength(container, index)) {
      if ((down && index <= source) || (!down && index >= source)) { continue; }
      const siblingPath = this.replaceLastPathIndex(path, index);
      const bounds = this.taskEditorNodeBounds.get(siblingPath);
      if (!bounds || bounds.version !== this.flowGraphVersion) { continue; }
      const middle = bounds.top + bounds.height / 2;
      if (down ? pointer >= middle : pointer <= middle) {
        target = siblingPath;
        if (!down) { break; }
      }
    }
    this.taskEditorDragTargetPath = target;
  }

  private stopTaskEditorDragScroll(): void {
    if (this.taskEditorDragScrollTimer >= 0) {
      clearInterval(this.taskEditorDragScrollTimer);
      this.taskEditorDragScrollTimer = -1;
    }
  }

  private cancelTaskEditorNodeDrag(): void {
    this.stopTaskEditorDragScroll();
    this.taskEditorDragPath = '';
    this.taskEditorDragTargetPath = '';
    this.taskEditorDragPreviewOffset = 0;
    this.taskEditorDragGestureOffset = 0;
    this.taskEditorDragScrollDelta = 0;
  }

  private finishTaskEditorNodeDrag(path: string): void {
    if (this.taskEditorDragPath !== path) { return; }
    const targetPath = this.taskEditorDragTargetPath;
    this.cancelTaskEditorNodeDrag();
    if (targetPath.length > 0) { this.moveTaskEditorNode(path, targetPath); }
  }

  private findTaskEditorNodePath(steps: WorkflowStep[], target: WorkflowStep, parent: string, branch: string): string {
    for (let index = 0; index < steps.length; index++) {
      const step = steps[index];
      const path = this.makePath(parent, branch, index);
      if (step === target) { return path; }
      if (step.type === 'loop' || step.type === 'if') {
        const childBranches = step.type === 'loop' ? [CHILD_BRANCH_STEPS] : [CHILD_BRANCH_THEN, CHILD_BRANCH_ELSE];
        for (const childBranch of childBranches) {
          const child = this.findTaskEditorNodePath(this.readBranchSteps(step, childBranch), target, path, childBranch);
          if (child.length > 0) { return child; }
        }
      }
    }
    return '';
  }

  private moveTaskEditorNode(path: string, targetPath: string): void {
    if (this.flowStructureBusy || path === targetPath) { return; }
    const container = this.containerByPath(path);
    const source = this.pathIndex(path);
    const target = this.pathIndex(targetPath);
    if (!container || this.containerByPath(targetPath) !== container || source < 0 || target < 0 ||
      source >= container.length || target >= container.length) { return; }
    this.persistSelectedDraftInPlace();
    const selected = this.selectedStep();
    const count = this.stepGroupLength(container, source);
    const targetCount = this.stepGroupLength(container, target);
    const insertAt = target < source ? target : target + targetCount - count;
    const moving = container.splice(source, count);
    for (let index = 0; index < moving.length; index++) {
      container.splice(insertAt + index, 0, moving[index]);
    }
    const selection = selected ? this.findTaskEditorNodePath(this.editorWorkflow.steps, selected, '', ROOT_BRANCH) : '';
    this.prepareStructureSelectionRestore(selection);
    this.markWorkflowStructureChanged();
  }

  private moveStepAtPath(path: string, offset: number): void {
    const start = this.workflowGroupStartPath(path);
    const container = this.containerByPath(start);
    if (!container || !this.canMoveStepInContainer(container, start, offset)) { return; }
    const index = this.pathIndex(start);
    const adjacent = offset < 0 ? this.groupStartIndex(container, index - 1) : index + this.stepGroupLength(container, index);
    this.moveTaskEditorNode(start, this.replaceLastPathIndex(start, adjacent));
  }

`;

const nodeBuilders = `  @Builder FlowStepList(steps: WorkflowStep[], parentPath: string, branch: string, depth: number) {
    ForEach(this.visibleFlowItems(steps, parentPath, branch), (item: FlowRenderItem) => {
      this.TaskEditorNode(item, depth)
    }, (item: FlowRenderItem) => item.key)
  }

  @Builder TaskEditorNodeHeader(item: FlowRenderItem) {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 8 }) {
        Stack() {
          SymbolGlyph(this.taskEditorNodeIcon(item)).fontSize(17)
            .fontColor([AppTheme.text(this.nodeColor(item.step, item.path))])
        }
        .width(32).height(32).flexShrink(0).borderRadius(9)
        .backgroundColor(AppTheme.background(this.nodeBackground(item.step, item.path)))
        Column({ space: 3 }) {
          Text(this.taskEditorNodeTitle(item)).fontSize(15).fontWeight(FontWeight.Medium)
            .fontColor($r('app.color.ui_text_primary')).width('100%')
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.taskEditorNodeSummary(item).length > 0) {
            Text(this.taskEditorNodeSummary(item)).fontSize(12).fontColor($r('app.color.ui_text_secondary'))
              .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        SymbolGlyph(this.selectedPath === item.path ? $r('sys.symbol.chevron_down') : $r('sys.symbol.chevron_right'))
          .fontSize(13).fontColor([$r('app.color.ui_text_secondary')]).flexShrink(0)
      }.width('100%')
    }
    .width('100%').constraintSize({ minHeight: 56 }).padding({ left: 11, right: 11, top: 8, bottom: 8 })
    .backgroundColor(Color.Transparent).borderRadius(12)
    .accessibilityText(this.taskEditorNodeTitle(item) + (this.selectedPath === item.path ? '，收起设置' : '，展开设置') +
      (this.taskEditorCanDrag(item.path) ? '，长按并拖动可调整顺序' : ''))
    .onClick((): void => { this.toggleTaskEditorNode(item.path); })
    .priorityGesture(GestureGroup(GestureMode.Sequence,
      LongPressGesture({ duration: 350, repeat: false }).onAction((): void => {
        this.beginTaskEditorNodeDrag(item.path);
      }),
      PanGesture({ direction: PanDirection.Vertical, distance: 3 })
        .onActionStart((event: GestureEvent): void => { this.updateTaskEditorNodeDrag(item.path, event.offsetY); })
        .onActionUpdate((event: GestureEvent): void => { this.updateTaskEditorNodeDrag(item.path, event.offsetY); })
        .onActionEnd((): void => { this.finishTaskEditorNodeDrag(item.path); })
    ).onCancel((): void => {
      if (this.taskEditorDragPath === item.path) { this.cancelTaskEditorNodeDrag(); }
    }))
  }

  @Builder TaskEditorNodeCommands(path: string) {
    Row({ space: 4 }) {
      if (this.canMoveStepAtPath(path, -1)) {
        Button('上移', { type: ButtonType.Normal }).height(44).padding({ left: 8, right: 8 })
          .fontSize(13).fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .onClick((): void => { this.moveStepAtPath(path, -1); })
      }
      if (this.canMoveStepAtPath(path, 1)) {
        Button('下移', { type: ButtonType.Normal }).height(44).padding({ left: 8, right: 8 })
          .fontSize(13).fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .onClick((): void => { this.moveStepAtPath(path, 1); })
      }
      Blank().layoutWeight(1)
      if (this.canDeleteStepAtPath(path)) {
        Button('删除节点', { type: ButtonType.Normal }).height(44).padding({ left: 8, right: 8 })
          .fontSize(13).fontColor($r('app.color.ui_accent_red')).backgroundColor(Color.Transparent)
          .onClick((): void => { this.deleteStepAtPath(path); })
      }
    }.width('100%')
  }

  @Builder TaskEditorNode(item: FlowRenderItem, depth: number) {
    Column() {
      Row().width('100%').height(2).borderRadius(1).margin({ bottom: 3 })
        .backgroundColor(this.taskEditorDragTargetPath === item.path &&
          this.pathIndex(item.path) < this.pathIndex(this.taskEditorDragPath) ? $r('app.color.ui_accent_blue') : Color.Transparent)
      Column() {
        this.TaskEditorNodeHeader(item)
        if (this.selectedPath === item.path) {
          Column() {
            this.InlineNodeEditor()
            this.TaskEditorNodeCommands(item.path)
          }.width('100%').padding({ left: 12, right: 12, bottom: 3 })
        }
        if (item.step.type === 'loop') {
          this.BranchEditor(item.path, '循环体', CHILD_BRANCH_STEPS, item.step.steps || [], depth + 1)
        }
        if (item.step.type === 'if') {
          this.BranchEditor(item.path, '满足条件', CHILD_BRANCH_THEN, item.step.then_steps || [], depth + 1)
          this.BranchEditor(item.path, '否则执行', CHILD_BRANCH_ELSE, item.step.else_steps || [], depth + 1)
        }
      }
      .width('100%').borderRadius(13).backgroundColor($r('app.color.ui_surface'))
      .border({ width: 1, color: this.selectedPath === item.path || this.taskEditorDragPath === item.path ?
        $r('app.color.ui_accent_blue') : $r('app.color.ui_border') })
      .translate({ y: this.taskEditorDragPath === item.path ? this.taskEditorDragPreviewOffset : 0 })
      .opacity(this.taskEditorDragPath === item.path ? 0.94 : 1)
      Row().width('100%').height(2).borderRadius(1).margin({ top: 3 })
        .backgroundColor(this.taskEditorDragTargetPath === item.path &&
          this.pathIndex(item.path) > this.pathIndex(this.taskEditorDragPath) ? $r('app.color.ui_accent_blue') : Color.Transparent)
    }
    .width('100%').zIndex(this.taskEditorDragPath === item.path ? 2 : 0)
    .onAreaChange((_previous: Area, current: Area): void => { this.measureTaskEditorNode(item.path, current); })
  }

  @Builder BranchEditor(parentPath: string, label: string, branch: string, steps: WorkflowStep[], depth: number) {
    Column() {
      Row({ space: 8 }) {
        Text(label).fontSize(12).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_secondary'))
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Button('＋ 添加', { type: ButtonType.Normal }).height(44).padding({ left: 4, right: 4 })
          .fontSize(12).fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .accessibilityText('在' + label + '中添加节点')
          .onClick((): void => { this.openTaskEditorPalette(parentPath, branch); })
      }.width('100%')
      this.FlowStepList(steps, parentPath, branch, depth)
    }
    .padding({ left: depth <= 3 ? 7 : 2, right: depth <= 3 ? 7 : 2, bottom: 5 })
    .width('100%')
  }

  @Builder FlowCanvas() {
    Column() {
      if (!this.flowCanvasMounted) {
        Blank().height(1).width('100%')
      } else if (this.flowGraphVersion % 2 === 0) {
        this.FlowCanvasBodyEven()
      } else {
        this.FlowCanvasBodyOdd()
      }
    }.width('100%')
  }

  @Builder FlowCanvasBodyEven() {
    this.FlowCanvasBody()
  }

  @Builder FlowCanvasBodyOdd() {
    this.FlowCanvasBody()
  }

  @Builder FlowCanvasBody() {
    if (this.flowDisplaySteps().length === 0) {
      Text('暂无流程节点').fontSize(14).fontColor($r('app.color.ui_text_secondary')).width('100%')
        .textAlign(TextAlign.Center).padding({ top: 28, bottom: 22 })
    } else {
      this.FlowStepList(this.flowDisplaySteps(), '', ROOT_BRANCH, 0)
    }
  }

`;

export function applyTaskEditorNodes(page) {
  return applyPatches(page, [
    ['interface FlowRenderItem {', `interface TaskEditorNodeBounds {
  top: number;
  height: number;
  version: number;
}

interface FlowRenderItem {`],
    ['  @State selectedPath: string = \'\';', `  @State selectedPath: string = '';
  @State private taskEditorDragPath: string = '';
  @State private taskEditorDragTargetPath: string = '';
  @State private taskEditorDragPreviewOffset: number = 0;
  private taskEditorNodeBounds: Map<string, TaskEditorNodeBounds> = new Map<string, TaskEditorNodeBounds>();
  private taskEditorBoundsVersion: number = -1;
  private taskEditorViewportTop: number = 0;
  private taskEditorViewportHeight: number = 0;
  private taskEditorDragOriginY: number = 0;
  private taskEditorDragInitialScroll: number = 0;
  private taskEditorDragGestureOffset: number = 0;
  private taskEditorDragScrollDelta: number = 0;
  private taskEditorDragScrollTimer: number = -1;`],
    [/^  private maxStepDepth\([\s\S]*?(?=^  private markWorkflowChanged\()/m, ''],
    [/^  private moveButtonBackground\([\s\S]*?(?=^  private insertTemplateAfterSelection\()/m, ''],
    [/^  private canMoveWorkflowStepAtPath\([\s\S]*?(?=^  private canMoveStepInContainer\()/m, ''],
    [/^  private moveSelectedStep\([\s\S]*?(?=^  private duplicateSelectedStep\()/m, nodeInteractions],
    [/^    let groupPath = this\.replaceLastPathIndex\(path, index\);\n    let rootIndex = this\.rootIndexFromPath\(groupPath\);\n    if \(rootIndex === 0\) \{\n      return false;\n    \}\n    if \(rootIndex === 1 && offset < 0\) \{\n      return false;\n    \}\n/m, ''],
    [/^  @Builder FlowStepList\([\s\S]*?(?=^  @Builder InlineNodeEditor\()/m, nodeBuilders],
    [/^        Column\(\) \{\n          this.FieldLabel\('在当前节点后添加'\)[\s\S]*?(?=^        if \(this.isSelectedShotSummaryPair\(\)\) \{)/m, ''],
  ]);
}
