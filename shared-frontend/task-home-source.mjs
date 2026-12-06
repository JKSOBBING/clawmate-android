import { applyPatches } from './source-patches.mjs';

export function applyTaskHomeLayout(page) {
  return applyPatches(page, [
    [`import { APP_HEADER_CONTENT_GAP, AppHeader } from '../../components/AppHeader';`, `import { APP_HEADER_CONTENT_GAP, APP_HEADER_HEIGHT, AppHeader } from '../../components/AppHeader';
import { TaskAppIcon } from '../../components/TaskAppIcon';
import { taskTargetPackage } from '../../platform/TaskTargetApp';`],
    [`const CARD_CONTEXT_SAVE_DELAY_MS = 350;`, `const CARD_CONTEXT_SAVE_DELAY_MS = 350;
const ALL_TASK_SCENES = -1;`],
    [`  @State tasks: WorkflowTask[] = [];`, `  @State tasks: WorkflowTask[] = [];
  @State private taskHomeSceneId: number = ALL_TASK_SCENES;
  @State private taskHomeInfoOpen: boolean = false;
  @State private taskHomeInfoName: string = '';
  @State private taskHomeInfoSceneId: number = ALL_TASK_SCENES;
  private taskHomeInfoTaskId: string = '';
  @State private taskAppsChecked: boolean = false;
  @State private taskHomeUnavailableIds: string[] = [];
  @StorageProp('taskAppsRevision') @Watch('onTaskAppsChanged') private taskAppsRevision: number = 0;
  private taskAppsMounted: boolean = false;
  private taskAppsCheckGeneration: number = 0;`],
    [`    this.filesDir = ctx.filesDir;`, `    this.filesDir = ctx.filesDir;
    this.taskAppsMounted = true;
    this.taskAppsChecked = false;`],
    [`  aboutToDisappear(): void {`, `  aboutToDisappear(): void {
    this.taskAppsMounted = false;
    this.taskAppsCheckGeneration++;`],
    [`    if (this.active && this.filesDir.length > 0 && !this.isTaskExecutionBusy()) { this.reloadTasks(); }`, `    if (this.active && this.filesDir.length > 0) {
      if (this.isTaskExecutionBusy()) { this.refreshTaskAppAvailability(); }
      else { this.reloadTasks(); }
    }`],
    [`    this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    this.refreshCardContextInputs();`, `    this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    this.refreshTaskAppAvailability();
    this.refreshCardContextInputs();`],
    [`      this.tasks = WorkflowStorage.upsertTask(this.filesDir, task);`, `      this.tasks = WorkflowStorage.upsertTask(this.filesDir, task);
      this.refreshTaskAppAvailability();`],
    [`        this.tasks = WorkflowStorage.deleteTask(this.filesDir, task.id);`, `        this.tasks = WorkflowStorage.deleteTask(this.filesDir, task.id);
        this.refreshTaskAppAvailability();`],
    [`  private tasksForScene(`, `  private taskHomeTasks(): WorkflowTask[] {
    const sceneTasks = this.taskHomeSceneId === ALL_TASK_SCENES ? this.tasks : this.tasksForScene(this.taskHomeSceneId);
    return sceneTasks.filter((task: WorkflowTask): boolean => !this.taskHomeUnavailableIds.includes(task.id));
  }

  private onTaskAppsChanged(): void {
    this.refreshTaskAppAvailability();
  }

  private async refreshTaskAppAvailability(): Promise<void> {
    if (!this.taskAppsMounted || this.filesDir.length === 0) { return; }
    const generation = ++this.taskAppsCheckGeneration;
    try {
      const taskPackages = new Map<string, string>();
      const packageNames = new Set<string>();
      for (const task of this.tasks) {
        const packageName = taskTargetPackage(this.filesDir, task);
        if (packageName) {
          taskPackages.set(task.id, packageName);
          packageNames.add(packageName);
        }
      }
      const raw = packageNames.size === 0 ? '[]' : await Bridge.createBridge('ClawMatePlatform')
        .callMethod('taskUnavailableApps', JSON.stringify(Array.from(packageNames))) as string;
      if (generation !== this.taskAppsCheckGeneration) { return; }
      const missing = JSON.parse(raw) as string[];
      if (!Array.isArray(missing)) { return; }
      const unavailableIds: string[] = [];
      taskPackages.forEach((packageName: string, taskId: string): void => {
        if (missing.includes(packageName)) { unavailableIds.push(taskId); }
      });
      this.taskHomeUnavailableIds = unavailableIds;
    } catch (error) {
      // Keep the last confirmed package state if Android cannot check it.
    } finally {
      if (generation === this.taskAppsCheckGeneration) { this.taskAppsChecked = true; }
    }
  }

  private tasksForScene(`],
    [`  private taskContextMap(`, `  private isTaskHomeRunning(taskId: string): boolean {
    return !this.batchRunning && this.runningTaskId === taskId;
  }

  private taskHomeRunEnabled(task: WorkflowTask): boolean {
    return this.isTaskHomeRunning(task.id) || (task.enabled && !this.batchPreparing && !this.isTaskExecutionBusy());
  }

  private onTaskHomeRunPressed(task: WorkflowTask): void {
    if (this.isTaskHomeRunning(task.id)) {
      this.batchCancellation?.cancel();
    } else if (this.taskHomeRunEnabled(task)) {
      this.runTask(task);
    }
  }

  private taskHomeStatus(task: WorkflowTask): string {
    if (this.preparingTaskId === task.id) { return '正在准备…'; }
    if (this.runningTaskId === task.id) { return '正在执行'; }
    if (!task.enabled) { return '已暂停'; }
    return task.lastRun === '尚未执行' ? task.lastRun : taskStatusLabel(task.lastStatus) + ' · ' + task.lastRun;
  }

  private openTaskHomeInfo(task: WorkflowTask): void {
    if (this.batchPreparing || this.isTaskExecutionBusy()) { return; }
    this.taskHomeInfoTaskId = task.id;
    this.taskHomeInfoName = task.title;
    this.taskHomeInfoSceneId = task.sceneId;
    this.taskHomeInfoOpen = true;
  }

  private taskHomeInfoHasChanges(): boolean {
    const task = this.findTask(this.taskHomeInfoTaskId);
    return task !== null && (task.title !== this.taskHomeInfoName.trim() || task.sceneId !== this.taskHomeInfoSceneId);
  }

  private saveTaskHomeInfo(): void {
    if (this.batchPreparing || this.isTaskExecutionBusy() || this.taskHomeInfoName.trim().length === 0) { return; }
    try {
      this.flushTaskContextDrafts();
      this.tasks = WorkflowStorage.updateTaskInfo(this.filesDir, this.taskHomeInfoTaskId, this.taskHomeInfoName,
        this.taskHomeInfoSceneId);
      this.taskHomeInfoOpen = false;
      this.invalidateFileStats();
      showToastSafely('任务信息已保存', 1500);
    } catch (error) {
      showToastSafely('保存任务信息失败：' + (error as Error).message, 2200);
    }
  }

  private runTaskHomeInfoAction(action: (task: WorkflowTask) => void): void {
    if (this.batchPreparing || this.isTaskExecutionBusy() || this.taskHomeInfoHasChanges()) { return; }
    const task = this.findTask(this.taskHomeInfoTaskId);
    if (!task) {
      showToastSafely('任务已不存在，请刷新后重试', 1800);
      return;
    }
    this.taskHomeInfoOpen = false;
    action(task);
  }

  private taskHomeInfoMenu(): MenuElement[] {
    return [
      { value: '编辑 JSON', action: (): void => {
        this.runTaskHomeInfoAction((task: WorkflowTask): void => { this.openEditEditor(task.id, 'json'); });
      } },
      { value: '复制任务', action: (): void => {
        this.runTaskHomeInfoAction((task: WorkflowTask): void => { this.copyWorkflowTask(task); });
      } },
      { value: '删除任务', action: (): void => {
        this.runTaskHomeInfoAction((task: WorkflowTask): void => { this.deleteWorkflowTask(task); });
      } },
    ];
  }

  private taskContextMap(`],
    [/^  private openConfigView\([\s\S]*?(?=^  private closeConfigView\()/m, `  private openConfigView(taskId: string = ''): boolean {
    if (this.isTaskExecutionBusy()) { return false; }
    this.reloadTasks();
    this.cancelConfigTaskScroll();
    this.focusedConfigTaskId = '';
    if (taskId.length > 0) {
      let task = this.findTask(taskId);
      if (task === null) {
        showToastSafely('任务已不存在，请刷新后重试', 1800);
        return false;
      }
      this.taskScene = task.sceneId;
      this.focusedConfigTaskId = task.id;
      this.pendingConfigTaskId = task.id;
    }
    this.editorOpen = false;
    this.pageScroller.scrollTo({ xOffset: 0, yOffset: 0, animation: false });
    this.configViewOpen = true;
    return true;
  }

  private openTaskHomeCreate(): void {
    if (!this.openConfigView()) { return; }
    if (this.taskHomeSceneId !== ALL_TASK_SCENES) {
      this.taskScene = this.taskHomeSceneId;
    }
    this.openCreateEditor();
  }

  private openTaskHomeEdit(taskId: string): void {
    if (this.openConfigView(taskId)) {
      this.openEditEditor(taskId);
    }
  }

`],
    [/^  @Builder SimpleTaskRow\([\s\S]*?(?=^  @Builder TaskContextPanel\()/m, `  @Builder TaskHomeSceneTab(label: string, sceneId: number) {
    Button({ type: ButtonType.Normal }) {
      Column({ space: 6 }) {
        Text(label).fontSize(14).fontWeight(FontWeight.Medium)
          .fontColor(this.taskHomeSceneId === sceneId ? $r('app.color.ui_accent_blue') :
            $r('app.color.ui_text_secondary'))
          .maxLines(1)
        Row().width(24).height(2).borderRadius(1)
          .backgroundColor(this.taskHomeSceneId === sceneId ? $r('app.color.ui_accent_blue') : Color.Transparent)
      }
    }
    .height(44).constraintSize({ minWidth: 44 }).padding({ left: 10, right: 10 })
    .backgroundColor(Color.Transparent).flexShrink(0)
    .accessibilityText(label + (this.taskHomeSceneId === sceneId ? '，已选中' : ''))
    .onClick((): void => { this.taskHomeSceneId = sceneId; })
  }

  @Builder TaskHomeSceneTabs() {
    Scroll() {
      Row({ space: 3 }) {
        this.TaskHomeSceneTab('全部', ALL_TASK_SCENES)
        ForEach(workflowSceneConfigs(), (scene: WorkflowSceneConfig) => {
          this.TaskHomeSceneTab(scene.label, scene.sceneId)
        }, (scene: WorkflowSceneConfig) => scene.tabId)
      }
    }
    .width('92%').constraintSize({ maxWidth: 720 }).height(44)
    .align(Alignment.Start).scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off)
    .margin({ bottom: 10 })
  }

  @Builder private TaskHomeInfoContact(task: WorkflowTask | null) {
    if (task && this.taskHasContext(task)) {
      this.TaskContextPanel(task)
    }
  }

  @Builder private TaskHomeInfoContents() {
    Column({ space: 8 }) {
      Text('任务名称').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      TextInput({ text: this.taskHomeInfoName, placeholder: '输入任务名称' })
        .width('100%').height(44).fontSize(15).borderRadius(10)
        .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
        .enterKeyType(EnterKeyType.Done).accessibilityText('任务名称')
        .onChange((value: string): void => { this.taskHomeInfoName = value; })
      Text('任务分类').fontSize(13).fontColor($r('app.color.ui_text_secondary')).margin({ top: 3 })
      Flex({ wrap: FlexWrap.Wrap }) {
        ForEach(workflowSceneConfigs(), (scene: WorkflowSceneConfig): void => {
          Button(scene.label, { type: ButtonType.Normal }).height(44).padding({ left: 9, right: 9 })
            .fontSize(13).borderRadius(9).margin({ right: 6, bottom: 6 })
            .fontColor(this.taskHomeInfoSceneId === scene.sceneId ?
              $r('app.color.ui_text_on_fill') : $r('app.color.ui_text_primary'))
            .backgroundColor(this.taskHomeInfoSceneId === scene.sceneId ?
              $r('app.color.ui_accent_blue') : $r('app.color.ui_surface_soft'))
            .accessibilityText(scene.label + (this.taskHomeInfoSceneId === scene.sceneId ? '，已选中' : ''))
            .onClick((): void => { this.taskHomeInfoSceneId = scene.sceneId; })
        }, (scene: WorkflowSceneConfig): string => scene.tabId)
      }.width('100%')
      this.TaskHomeInfoContact(this.findTask(this.taskHomeInfoTaskId))
      Row({ space: 8 }) {
        Button('更多任务操作', { type: ButtonType.Normal }).height(44).padding({ left: 8, right: 8 })
          .fontSize(13).fontColor($r('app.color.ui_text_secondary')).backgroundColor(Color.Transparent)
          .enabled(!this.taskHomeInfoHasChanges() && !this.isTaskExecutionBusy() && !this.batchPreparing)
          .bindMenu(this.taskHomeInfoMenu())
        Blank().layoutWeight(1)
        Button('保存', { type: ButtonType.Capsule }).height(44).constraintSize({ minWidth: 64 })
          .fontSize(14).fontColor($r('app.color.ui_text_on_fill')).backgroundColor($r('app.color.ui_accent_blue'))
          .enabled(this.taskHomeInfoName.trim().length > 0 && !this.isTaskExecutionBusy() && !this.batchPreparing)
          .onClick((): void => { this.saveTaskHomeInfo(); })
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private TaskHomeInfoDialog() {
    TaskSettingsDialog({
      title: '任务信息',
      onClose: (): void => { this.taskHomeInfoOpen = false; },
      contentBuilder: (): void => { this.TaskHomeInfoContents(); }
    })
  }

  @Builder TaskHomeCard(task: WorkflowTask) {
    Column({ space: 8 }) {
      Row() {
        TaskAppIcon({ task: task, filesDir: this.filesDir })
        Blank()
        Toggle({ type: ToggleType.Switch, isOn: task.enabled })
          .selectedColor($r('app.color.ui_accent_blue')).width(44).height(28).flexShrink(0)
          .enabled(!this.isTaskExecutionBusy()).accessibilityText('启用任务，' + task.title)
          .onChange((enabled: boolean): void => { this.setTaskEnabled(task, enabled); })
      }.width('100%')

      Button({ type: ButtonType.Normal }) {
        Column({ space: 3 }) {
          Text(task.title).fontSize(16).lineHeight(20).fontWeight(FontWeight.Medium)
            .fontColor($r('app.color.ui_text_primary')).width('100%')
            .constraintSize({ minHeight: 40 }).textAlign(TextAlign.Start)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(this.taskHomeStatus(task)).fontSize(12)
            .fontColor(this.preparingTaskId === task.id || this.runningTaskId === task.id ?
              $r('app.color.ui_accent_blue') : $r('app.color.ui_text_secondary'))
            .width('100%').textAlign(TextAlign.Start).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
      .width('100%').padding(0).backgroundColor(Color.Transparent)
      .enabled(!this.isTaskExecutionBusy() && !this.batchPreparing)
      .accessibilityText('任务信息，' + task.title + '，' + this.taskHomeStatus(task))
      .onClick((): void => { this.openTaskHomeInfo(task); })

      Divider().strokeWidth(0.5).color($r('app.color.ui_border'))

      Row({ space: 8 }) {
        Button('编辑', { type: ButtonType.Normal })
          .layoutWeight(1).height(40).padding(0).fontSize(14).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .enabled(!this.isTaskExecutionBusy()).accessibilityText('编辑任务，' + task.title)
          .onClick((): void => { this.openTaskHomeEdit(task.id); })
        Button({ type: ButtonType.Normal }) {
          if (this.isTaskHomeRunning(task.id)) {
            Text((this.isTaskHomeRunning(task.id) ? '停止' : '运行')).fontSize(12).maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis }).fontColor($r('app.color.ui_text_on_fill'))
          } else {
            Text('▶').fontSize(16).fontColor(this.taskHomeRunEnabled(task) ?
              $r('app.color.ui_accent_blue') : $r('app.color.ui_text_muted'))
          }
        }
        .width(this.isTaskHomeRunning(task.id) ? 72 : 44).height(40).padding(0).borderRadius(10)
        .backgroundColor(this.isTaskHomeRunning(task.id) ? AppTheme.filledBackground('#B42318') :
          $r('app.color.ui_surface_soft'))
        .opacity(this.taskHomeRunEnabled(task) ? 1 : 0.45).enabled(this.taskHomeRunEnabled(task))
        .accessibilityText((this.isTaskHomeRunning(task.id) ? '停止' : '运行') + '，' + task.title)
        .onClick((): void => { this.onTaskHomeRunPressed(task); })
      }.width('100%')
    }
    .width('100%').padding(12).backgroundColor($r('app.color.ui_surface')).borderRadius(16)
    .border({ width: 1, color: $r('app.color.ui_border') })
  }

  @Builder TaskExecutionList() {
    if (this.taskAppsChecked && this.taskHomeTasks().length === 0) {
      Column() {
        Text(this.taskHomeSceneId === ALL_TASK_SCENES ? '暂无任务' : '当前分类暂无任务')
          .fontSize(15).fontColor($r('app.color.ui_text_secondary'))
      }
      .width('92%').constraintSize({ maxWidth: 720 }).padding(24)
      .backgroundColor($r('app.color.ui_surface')).borderRadius(16)
    } else if (this.taskAppsChecked) {
      GridRow({ columns: 2, gutter: { x: 10, y: 12 } }) {
        ForEach(this.taskHomeTasks(), (task: WorkflowTask) => {
          GridCol() {
            this.TaskHomeCard(task)
          }
        }, (task: WorkflowTask) => this.taskRowRenderKey(task))
      }
      .width('92%').constraintSize({ maxWidth: 720 })
    }
  }

  @Builder BatchRunPanel() {
    Column({ space: 6 }) {
      Row({ space: 8 }) {
        Text('已开启 ' + this.enabledTaskCount() + ' / ' + this.tasks.length)
          .fontSize(15).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Button({ type: ButtonType.Normal }) {
          Text(this.batchPreparing && !this.batchRunning ? '正在准备…' : this.batchRunButtonText())
            .fontSize(14).fontWeight(FontWeight.Medium).maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .fontColor($r('app.color.ui_text_on_fill'))
        }
        .height(44).constraintSize({ minWidth: 136 }).padding({ left: 12, right: 12 }).borderRadius(10)
        .backgroundColor(this.batchRunning && !this.batchSyncing ?
          AppTheme.filledBackground('#B42318') : $r('app.color.ui_accent_blue'))
        .opacity(this.batchRunButtonEnabled() ? 1 : 0.45)
        .enabled(this.batchRunButtonEnabled())
        .accessibilityText(this.batchRunning || this.batchSyncing ? this.batchRunButtonText() :
          '回顾你的一天，执行已开启的 ' + this.enabledTaskCount() + ' 项采集任务')
        .onClick(async (): Promise<void> => {
          if (this.batchRunning) { this.stopEnabledTasks(); return; }
          try { await this.runEnabledTasks(this.reminderRequest); } catch (e) {
            showToastSafely('批量任务无法执行：' + (e as Error).message, 2200);
          }
        })
      }.width('100%')
      if (this.batchSyncing || (this.androidCollectedResultsReady && !this.batchRunning)) {
        Divider().strokeWidth(0.5).color($r('app.color.ui_border')).margin({ top: 3 })
        Row({ space: 8 }) {
          Text(this.batchSyncFailed ? '同步失败，结果已保留' : '采集结果待同步')
            .fontSize(13).fontColor($r('app.color.ui_text_secondary')).layoutWeight(1)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          Button(this.batchSyncing ? '正在同步…' : (this.batchSyncFailed ? '重试' : '同步到汇总'),
            { type: ButtonType.Normal })
            .height(44).padding({ left: 8, right: 8 }).fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
            .enabled(!this.batchSyncing && !this.batchPreparing && !this.isTaskExecutionBusy())
            .onClick(async (): Promise<void> => {
              if (this.batchSyncing || this.batchPreparing || this.isTaskExecutionBusy()) { return; }
              await this.syncSavedCollections();
            })
        }.width('100%')
      }
      if (!this.batchSyncing && this.batchRunStatusText.length > 0) {
        Text(this.batchRunStatusText).fontSize(12).fontColor($r('app.color.ui_text_secondary'))
          .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      if (!this.batchRunning && this.reminderRequest.length > 0) {
        Text('点击“回顾你的一天”开始采集').fontSize(12).fontColor($r('app.color.ui_accent_blue'))
          .width('100%')
      }
    }
    .width('92%').constraintSize({ maxWidth: 720 }).padding({ left: 14, right: 12, top: 10, bottom: 10 })
    .backgroundColor($r('app.color.ui_surface')).borderRadius(16)
    .border({ width: 1, color: $r('app.color.ui_border') }).margin({ top: 12, bottom: 8 })
  }

`],
    [/^  @Builder PageHeader\([\s\S]*?(?=^  @Builder PageContent\()/m, `  @Builder PageHeader() {
    if (this.configViewOpen) {
      AppHeader({
        title: '配置任务',
        showBackButton: true,
        onBackClick: (): void => { this.closeConfigView(); },
        actionLabel: '刷新',
        onActionClick: (): void => { this.reloadTasks(); }
      })
    } else {
      Row() {
        Text('任务').fontSize(26).fontWeight(FontWeight.Bold)
          .fontColor($r('app.color.ui_text_primary')).layoutWeight(1).maxLines(1)
        Button('＋ 新建', { type: ButtonType.Normal })
          .height(44).padding({ left: 10, right: 0 }).fontSize(15).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
          .enabled(!this.isTaskExecutionBusy()).accessibilityText('新建任务')
          .onClick((): void => { this.openTaskHomeCreate(); })
      }
      .width('92%').constraintSize({ maxWidth: 720 }).height(APP_HEADER_HEIGHT)
      .bindContentCover($$$$this.taskHomeInfoOpen, this.TaskHomeInfoDialog(), {
        modalTransition: ModalTransition.NONE, enableSafeArea: true
      })
    }
  }

`],
    [`          Column() {
            TaskDeviceControlPanel({ mode: this.taskControlMode,
              busy: this.isTaskExecutionBusy() || SelfHdcTestRunner.shared().snapshot().running,
              onModeChanged: (mode: string): void => { this.taskControlMode = mode; } })
            Divider().strokeWidth(0.5).color($r('app.color.ui_border')).margin({ left: 56, right: 18 })
            CollectionReminderPanel()
          }.width('92%').constraintSize({ maxWidth: 720 })
            .backgroundColor($r('app.color.ui_surface')).borderRadius(22).clip(true)
          this.BatchRunPanel()
          this.TaskExecutionList()`, `          Row() {
            TaskDeviceControlPanel({ mode: this.taskControlMode,
              busy: this.batchPreparing || this.batchSyncing || this.isTaskExecutionBusy() ||
                SelfHdcTestRunner.shared().snapshot().running,
              onModeChanged: (mode: string): void => { this.taskControlMode = mode; } }).layoutWeight(1)
            Divider().vertical(true).height(24).strokeWidth(1).color($r('app.color.ui_border'))
            CollectionReminderPanel().layoutWeight(1)
          }.width('92%').constraintSize({ maxWidth: 720 })
            .backgroundColor($r('app.color.ui_surface')).borderRadius(16)
            .border({ width: 1, color: $r('app.color.ui_border') })
          this.BatchRunPanel()
          this.TaskHomeSceneTabs()
          this.TaskExecutionList()`],
  ]);
}
