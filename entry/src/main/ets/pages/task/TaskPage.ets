import Bridge from '@arkui-x.bridge';
import { AUTO_SYNC_AFTER_BATCH_TASKS } from '../../config/TaskExecutionConfig';
import { TaskSettingsDialog } from '../../components/TaskSettingsDialog';
import { WorkflowNodeForm } from '../../components/WorkflowNodeForm';
import { WorkflowFormCatalog } from '../../utils/WorkflowFormCatalog';
import { workflowConditionChoices } from '../../utils/WorkflowConditionChoices';
import { SettingsStore } from '../../platform/SettingsStore';
import { taskStatusLabel } from '../../platform/TaskServices';
import { AppTheme } from '../../utils/AppTheme';
import { FrostedPage } from '../../components/FrostedPage';
import { common } from '@kit.AbilityKit';
import { JSON as ArkJSON } from '@kit.ArkTS';
import { promptAction } from '@kit.ArkUI';
import { APP_HEADER_CONTENT_GAP, APP_HEADER_HEIGHT } from '../../components/AppHeader';
import { TaskAppIcon } from '../../components/TaskAppIcon';
import { taskTargetPackage } from '../../platform/TaskTargetApp';
import { WorkflowStorage, SystemResourceManagerReader } from '../../utils/WorkflowStorage';
import { workflowTaskInputs, workflowTaskInputValue, workflowTaskInputError,
  workflowTaskInputLimit } from '../../utils/WorkflowTaskInputs';
import { showToastSafely } from '../../utils/PromptSafe';
import {
  WorkflowCondition,
  WorkflowDefinition,
  WorkflowJsonMap,
  WorkflowJsonValue,
  WorkflowStep,
  WorkflowTask,
  WorkflowTaskInput
} from '../../utils/WorkflowTypes';
import { workflowSceneConfigs, WorkflowSceneConfig } from '../../utils/WorkflowSceneConfig';
import { TaskDeviceControlPanel } from '../../components/TaskDeviceControlPanel';
import { SelfHdcTaskSettings } from '../../utils/selfhdc/SelfHdcTaskSettings';
import { SelfHdcTestRunner } from '../../utils/selfhdc/SelfHdcTestRunner';
import { WorkflowCancellation } from '../../utils/WorkflowCancellation';
import { AppLogger } from '../../utils/AppLogger';
import { CollectionReminderPanel } from '../../components/CollectionReminderPanel';
import {
  COLLECTION_REMINDER_READY_KEY, COLLECTION_REMINDER_REQUEST_KEY, CollectionReminderService
} from '../../utils/CollectionReminderService';
import { HuaweiAccountSession } from '../../utils/HuaweiAccountSession';

interface WorkflowNodeTemplate {
  key: string;
  label: string;
  group: string;
  purpose: string;
}

interface StepPathPart {
  branch: string;
  index: number;
}

interface TaskEditorApp {
  packageName: string;
  label: string;
}

interface TaskEditorNodeBounds {
  top: number;
  height: number;
  version: number;
}

interface FlowRenderItem {
  key: string;
  path: string;
  step: WorkflowStep;
  summary?: WorkflowStep;
  isPair: boolean;
}

const NODE_TEMPLATE_GROUPS: string[] = ['操作应用', '采集与保存', '流程控制'];
const NODE_TEMPLATES: WorkflowNodeTemplate[] = [
  { key: 'open_app', label: '打开应用', group: '操作应用', purpose: '选择应用与入口' },
  { key: 'gui_task', label: '操作界面', group: '操作应用', purpose: '操作、固定滑动或等待' },
  { key: 'collection_read_pages', label: '读取页面文字', group: '采集与保存', purpose: '读取可见文字，可翻页' },
  { key: 'shot_summary', label: '截图并总结', group: '采集与保存', purpose: '从当前截图提取信息' },
  { key: 'collection_preview', label: '保存采集', group: '采集与保存', purpose: '将页面文字保存到本机' },
  { key: 'if', label: '条件分支', group: '流程控制', purpose: '根据条件选择分支' },
  { key: 'for_loop', label: '循环', group: '流程控制', purpose: '按次数或条件重复' }
];

const TASK_EDITOR_ACTION_BAR_HEIGHT: number = 62;
const TASK_EDITOR_ACTION_BAR_BOTTOM_MARGIN: number = 12;
const TASK_EDITOR_BOTTOM_INSET: number = TASK_EDITOR_ACTION_BAR_HEIGHT + TASK_EDITOR_ACTION_BAR_BOTTOM_MARGIN;
const NODE_SWIPE_ACTION_WIDTH: number = 64;
const NODE_SWIPE_OPEN_DISTANCE: number = 28;

const ROOT_BRANCH = 'root';
const CHILD_BRANCH_STEPS = 'steps';
const CHILD_BRANCH_THEN = 'then';
const CHILD_BRANCH_ELSE = 'else';
const CARD_CONTEXT_SAVE_DELAY_MS = 350;
const ALL_TASK_SCENES = -1;

@Component
struct TaskEditorTreeItem {
  @Prop indent: number = 13;
  @Prop anchorY: number = 33;
  @Prop continuesBelow: boolean = false;
  @Prop showJunction: boolean = true;
  @Prop trunkColor: ResourceColor = Color.Transparent;
  @Prop accentColor: ResourceColor = Color.Transparent;
  @BuilderParam contentBuilder: () => void = this.EmptyContent;
  @State private itemHeight: number = 0;

  @Builder private EmptyContent() {}

  @Builder private TreeLines() {
    Stack({ alignContent: Alignment.TopStart }) {
      if (this.itemHeight > 0) {
        Column().width(1).height(this.continuesBelow ? this.itemHeight : this.anchorY + 1)
          .backgroundColor(this.trunkColor).opacity(0.55)
          .position({ x: 1.5, y: 0 })
      }
      if (this.showJunction) {
        Row().width(this.indent - 3).height(1).backgroundColor(this.accentColor).opacity(0.65)
          .position({ x: 2, y: this.anchorY })
        Circle().width(4).height(4).fill(this.accentColor).position({ x: 0, y: this.anchorY - 1.5 })
      }
    }
    .width(this.indent).height(this.itemHeight)
    .hitTestBehavior(HitTestMode.None).accessibilityLevel('no-hide-descendants')
  }

  build() {
    Column() {
      this.contentBuilder()
    }
    .width('100%').padding({ left: this.indent })
    // Lines follow the measured content without keeping a collapsed row at its previous height.
    .overlay(this.TreeLines(), { align: Alignment.TopStart })
    .onSizeChange((_previous: SizeOptions, current: SizeOptions): void => {
      const height = parseFloat(String(current.height));
      if (Number.isFinite(height) && this.itemHeight !== height) { this.itemHeight = height; }
    })
  }
}

// 自定义任务页从 App 沙箱中的 workflow JSON 加载任务配置。
// 新增的图编辑器只改变前端展示和编辑方式，保存结果仍然是一份可执行的 workflow JSON。
@Component
export struct TaskPage {
  @StorageProp('androidWorkflowBackRequested') @Watch('handleAndroidBack') private androidBackRequest: number = 0;
  private pageScroller: Scroller = new Scroller();
  private handleAndroidBack(): void {
    if (!this.active || !this.editorOpen) { return; }
    if (this.editorPaletteOpen) { this.editorPaletteOpen = false; }
    else if (this.editorInfoOpen) { this.editorInfoOpen = false; }
    else if (this.nodeRenameOpen) { this.nodeRenameOpen = false; }
    else if (this.nodeActionsPath) { this.closeTaskEditorNodeActions(); }
    else { this.requestCloseEditor(); }
  }
  private requestCloseEditor(): void {
    if (this.editorSaving || this.editorClosePending) { return; }
    if (!this.editorHasUnsavedChanges()) {
      this.editorOpen = false;
      return;
    }
    this.editorClosePending = true;
    promptAction.showDialog({ alignment: DialogAlignment.Center,
      backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD,
      title: '放弃当前编辑？', message: '未保存的修改将丢失。', buttons: [
        { text: '继续编辑', color: $r('app.color.ui_text_secondary') },
        { text: '放弃修改', color: $r('app.color.ui_accent_red') }
      ] }).then((result: promptAction.ShowDialogSuccessResponse): void => {
        if (result.index === 1) { this.editorOpen = false; }
      }).catch(() => {}).finally((): void => { this.editorClosePending = false; });
  }

  private captureEditorBaseline(): void {
    this.editorWorkflowBaseline = ArkJSON.stringify(this.editorWorkflow);
    this.editorSceneBaseline = this.editorSceneId;
  }

  private editorHasUnsavedChanges(): boolean {
    if (this.editorSceneId !== this.editorSceneBaseline) { return true; }
    try {
      if (this.editorMode === 'json') {
        return ArkJSON.stringify(ArkJSON.parse(this.editorText)) !== this.editorWorkflowBaseline;
      }
      const context: WorkflowJsonMap = this.editorContextText.trim() ?
        ArkJSON.parse(this.editorContextText) as WorkflowJsonMap : {};
      const step = this.stepByPath(this.selectedPath);
      const summary = this.pairSummaryStepByPath(this.selectedPath);
      return ArkJSON.stringify(this.editorWorkflow) !== this.editorWorkflowBaseline ||
        this.workflowNameDraft !== this.workflowNameText() || this.workflowDescriptionDraft !== this.workflowDescriptionText() ||
        this.contextToText(context) !== this.contextToText(this.editorWorkflow.context) ||
        !!this.nodeFormError || !!this.summaryFormError ||
        (step !== null && this.formJson(step) !== this.nodeDraft) ||
        (summary !== null && this.formJson(summary) !== this.summaryDraft);
    } catch (_) {
      return true;
    }
  }

  private onTaskEditorOpenChanged(): void {
    this.pageScroller.scrollTo({ xOffset: 0, yOffset: 0, animation: false });
    this.expandedLoopPaths = [];
    if (this.editorOpen) {
      this.loadTaskEditorAppLabels();
    } else {
      this.cancelTaskEditorNodeDrag();
      this.closeTaskEditorNodeActions();
      this.nodeRenameOpen = false;
      this.editorPaletteOpen = false;
      this.editorInfoOpen = false;
      this.editingTaskId = '';
      this.selectedPath = '';
      this.clearNodeDrafts();
    }
  }

  @Prop @Watch('onActiveChanged') active: boolean = false;
  @Link @Watch('consumeHomeReview') homeReviewRequested: boolean;
  @StorageProp(COLLECTION_REMINDER_REQUEST_KEY) @Watch('onCollectionReminderChanged')
  private reminderRequest: string = '';
  @StorageProp(COLLECTION_REMINDER_READY_KEY) @Watch('onCollectionReminderChanged')
  private reminderWindowReady: boolean = false;
  @Link taskScene: number;
  onEnsureDesktopCompanion: () => Promise<boolean> = async () => true;
  onRunWorkflow: (task: WorkflowTask, cancellation: WorkflowCancellation) => Promise<boolean> = async (): Promise<boolean> => false;
  onRunPhoneWorkflow: (task: WorkflowTask, cancellation: WorkflowCancellation, interactive: boolean, autoSave: boolean, reviewStarted: number) => Promise<boolean> =
    async (): Promise<boolean> => false;
  onSyncCollectedTasks: () => Promise<boolean> = async (): Promise<boolean> => {
    throw new Error('采集结果同步器未连接');
  };
  @State private taskControlMode: string = 'phone';
  @StorageLink('selfHdcRunning') private phoneControlBusy: boolean = false;
  @StorageLink('agentExecutionActive') private agentExecutionBusy: boolean = false;

  @State tasks: WorkflowTask[] = [];
  @State private taskHomeSceneId: number = ALL_TASK_SCENES;
  @State private taskHomeInfoOpen: boolean = false;
  @State private taskHomeInfoName: string = '';
  @State private taskHomeInfoSceneId: number = ALL_TASK_SCENES;
  private taskHomeInfoTaskId: string = '';
  @State private taskAppsChecked: boolean = false;
  @State private taskHomeUnavailableIds: string[] = [];
  @StorageProp('taskAppsRevision') @Watch('onTaskAppsChanged') private taskAppsRevision: number = 0;
  private taskAppsMounted: boolean = false;
  private taskAppsCheckGeneration: number = 0;
  @Link @Watch('onTaskEditorOpenChanged') editorOpen: boolean;
  @State private editorInfoOpen: boolean = false;
  @State private editorPaletteOpen: boolean = false;
  @State private taskEditorAppLabels: Record<string, string> = {};
  private taskEditorAppLabelsGeneration: number = 0;
  private editorPaletteParentPath: string = '';
  private editorPaletteBranch: string = ROOT_BRANCH;
  private editorWorkflowBaseline: string = '';
  private editorSceneBaseline: number = 0;
  private editorClosePending: boolean = false;
  @State private editorSaving: boolean = false;
  @State editorText: string = '';
  @State editorMode: string = 'graph';
  @State editingTaskId: string = '';
  @State editorSceneId: number = 0;
  @State editorWorkflow: WorkflowDefinition = { steps: [] };
  @State selectedPath: string = '';
  @State private expandedLoopPaths: string[] = [];
  @State private taskEditorDragPath: string = '';
  @State private taskEditorDragTargetPath: string = '';
  @State private taskEditorDragPreviewOffset: number = 0;
  @State private nodeActionsPath: string = '';
  @State private nodeSwipePath: string = '';
  @State private nodeSwipeOffset: number = 0;
  @State private nodeRenameOpen: boolean = false;
  @State private nodeRenameDraft: string = '';
  private nodeRenamePath: string = '';
  private taskEditorNodeBounds: Map<string, TaskEditorNodeBounds> = new Map<string, TaskEditorNodeBounds>();
  private taskEditorBoundsVersion: number = -1;
  private taskEditorViewportTop: number = 0;
  private taskEditorViewportHeight: number = 0;
  private taskEditorDragOriginY: number = 0;
  private taskEditorDragInitialScroll: number = 0;
  private taskEditorDragGestureOffset: number = 0;
  private taskEditorDragScrollDelta: number = 0;
  private taskEditorDragScrollTimer: number = -1;
  @State flowGraphVersion: number = 0;
  @State flowCanvasMounted: boolean = true;
  @State flowRenderSteps: WorkflowStep[] = [];
  @State flowStructureBusy: boolean = false;
  @State editorContextText: string = '{}';
  @State cardContextDrafts: Record<string, WorkflowJsonMap> = {};
  @State cardContextRenderVersion: number = 0;
  @State workflowNameDraft: string = '';
  @State workflowDescriptionDraft: string = '';
  @State private formsReady: boolean = false;
  @State private formLoadError: string = '';
  @State private formSession: number = 0;
  @State private nodeDraft: string = '';
  @State private summaryDraft: string = '';
  private nodeFormError: string = '';
  private summaryFormError: string = '';
  @State runningTaskId: string = '';
  @State private preparingTaskId: string = '';
  @State batchRunning: boolean = false;
  @State private batchSyncing: boolean = false;
  @State private batchSyncFailed: boolean = false;
  @StorageLink('androidCollectedResultsReady') private androidCollectedResultsReady: boolean = false;
  @State private batchStopRequested: boolean = false;
  @State batchRunStatusText: string = '';

  private filesDir: string = '';
  private pendingStructureSelectionPath: string = '';
  private pendingTemplateInsertKeys: string[] = [];
  private editingTaskInputId: string = '';
  private cardContextSaveTimerIds: Record<string, number> = {};
  private batchCancellation: WorkflowCancellation | null = null;
  @State private batchPreparing: boolean = false;
  private reminderHandling: boolean = false;
  private lastAutomaticReminderRequest: string = '';
  private reminderStartTimerId: number = -1;

  aboutToAppear(): void {
    let ctx = getContext(this) as common.UIAbilityContext;
    this.filesDir = ctx.filesDir;
    this.taskAppsMounted = true;
    this.taskAppsChecked = false;
    try { this.taskControlMode = SelfHdcTaskSettings.load(this.filesDir).mode; } catch (e) {
      showToastSafely('读取任务控制设置失败：' + (e as Error).message, 2200);
    }
    try {
      WorkflowStorage.installDefaultWorkflowResources(this.filesDir, new SystemResourceManagerReader(ctx.resourceManager));
    } catch (e) {
    }
    this.reloadTasks();
    this.consumeHomeReview();
    this.onCollectionReminderChanged();
  }

  aboutToDisappear(): void {
    this.cancelTaskEditorNodeDrag();
    this.taskAppsMounted = false;
    this.taskAppsCheckGeneration++;
    this.batchCancellation?.cancel();
    if (this.reminderStartTimerId >= 0) { clearTimeout(this.reminderStartTimerId); this.reminderStartTimerId = -1; }
    if (this.filesDir.length > 0) {
      this.flushTaskContextDrafts();
    }
    this.clearAllTaskContextSaveTimers();
  }

  private onActiveChanged(): void {
    // Refresh edits/deletions made in the separate file viewer when returning.
    if (this.active && this.filesDir.length > 0) {
      if (this.isTaskExecutionBusy()) { this.refreshTaskAppAvailability(); }
      else { this.reloadTasks(); }
    }
    this.consumeHomeReview();
    this.onCollectionReminderChanged();
  }

  private consumeHomeReview(): void {
    if (!this.homeReviewRequested || !this.active || !this.filesDir) { return; }
    this.homeReviewRequested = false;
    // A tap on Home uses the same manual batch entry and guards as the task-page button.
    this.runEnabledTasks(this.reminderRequest).catch((e: Error): void => {
      showToastSafely('回顾无法开始：' + e.message, 2200);
    });
  }

  private onCollectionReminderChanged(): void {
    if (!this.active || !this.reminderWindowReady || this.filesDir.length === 0 || this.reminderRequest.length === 0 ||
      this.reminderHandling || this.batchPreparing || this.isTaskExecutionBusy() ||
      this.lastAutomaticReminderRequest === this.reminderRequest) { return; }
    if (this.reminderStartTimerId >= 0) { clearTimeout(this.reminderStartTimerId); }
    this.reminderStartTimerId = setTimeout((): void => {
      this.reminderStartTimerId = -1;
      this.startCollectionFromReminder().catch((e: Error): void => {
        AppLogger.errorCause('CollectionReminder', 'Reminder dispatch failed', e);
        showToastSafely('提醒采集无法开始：' + e.message, 2200);
      });
    }, 0);
  }

  private async startCollectionFromReminder(): Promise<void> {
    let request = this.reminderRequest;
    if (!this.active || !this.reminderWindowReady || this.reminderHandling || request.length === 0 ||
      this.lastAutomaticReminderRequest === request) { return; }
    if (CollectionReminderService.pendingIntent(request) === null) {
      CollectionReminderService.clearRequest(request);
      return;
    }
    this.reminderHandling = true;
    try {
      // Cold notification launches may precede restoration of the Huawei login session.
      await HuaweiAccountSession.refresh(getContext(this) as common.UIAbilityContext);
      if (!this.active || !this.reminderWindowReady || this.reminderRequest !== request) { return; }
      const choice = await promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD,  title: '执行已开启的任务？',
        message: '将依次执行已开启的 Android 任务。可随时停止。',
        buttons: [{ text: '取消', color: $r('app.color.ui_text_secondary') }, { text: '执行任务', color: $r('app.color.ui_accent_blue') }] });
      if (choice.index !== 1) { CollectionReminderService.clearRequest(request); return; }
      if (!this.active || !this.reminderWindowReady || this.reminderRequest !== request) { return; }
      this.lastAutomaticReminderRequest = request;
      await this.runEnabledTasks(request, true);
    } finally { this.reminderHandling = false; }
  }

  private reloadTasks(): void {
    if (this.filesDir.length === 0) {
      return;
    }
    this.flushTaskContextDrafts();
    this.cardContextDrafts = {};
    this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    this.refreshTaskAppAvailability();
    this.refreshCardContextInputs();
  }

  private refreshCardContextInputs(): void {
    this.cardContextRenderVersion = this.cardContextRenderVersion + 1;
  }

  private taskHomeTasks(): WorkflowTask[] {
    const sceneTasks = this.taskHomeSceneId === ALL_TASK_SCENES ? this.tasks : this.tasksForScene(this.taskHomeSceneId);
    return sceneTasks.filter((task: WorkflowTask): boolean => !this.taskHomeUnavailableIds.includes(task.id));
  }

  private onTaskAppsChanged(): void {
    this.refreshTaskAppAvailability();
    if (this.editorOpen) { this.loadTaskEditorAppLabels(); }
  }

  private async loadTaskEditorAppLabels(): Promise<void> {
    const generation = ++this.taskEditorAppLabelsGeneration;
    try {
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('guiCollectionApps') as string;
      if (generation !== this.taskEditorAppLabelsGeneration || !this.editorOpen) { return; }
      const apps = ArkJSON.parse(raw) as TaskEditorApp[];
      const labels: Record<string, string> = {};
      for (const app of apps) { labels[app.packageName] = app.label; }
      this.taskEditorAppLabels = labels;
    } catch (_) {
      // The package name remains visible if the app catalog cannot be read.
    }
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

  private tasksForScene(sceneId: number): WorkflowTask[] {
    let filtered: WorkflowTask[] = [];
    for (let i = 0; i < this.tasks.length; i++) {
      if (this.tasks[i].sceneId === sceneId) {
        filtered.push(this.tasks[i]);
      }
    }
    return filtered;
  }

  private enabledTasks(): WorkflowTask[] {
    let enabled: WorkflowTask[] = [];
    let scenes = workflowSceneConfigs();
    for (let sceneIndex = 0; sceneIndex < scenes.length; sceneIndex++) {
      let sceneTasks = this.tasksForScene(scenes[sceneIndex].sceneId);
      for (let taskIndex = 0; taskIndex < sceneTasks.length; taskIndex++) {
        if (sceneTasks[taskIndex].enabled) {
          enabled.push(sceneTasks[taskIndex]);
        }
      }
    }
    return enabled;
  }

  private enabledTaskCount(): number {
    let count = 0;
    for (let i = 0; i < this.tasks.length; i++) {
      if (this.tasks[i].enabled) {
        count++;
      }
    }
    return count;
  }

  private isTaskExecutionBusy(): boolean {
    return this.batchRunning || this.preparingTaskId.length > 0 || this.runningTaskId.length > 0 ||
      this.phoneControlBusy || this.agentExecutionBusy;
  }

  private isWorkflowCancelledStatus(status: string, message: string): boolean {
    let normalizedStatus = status.trim().toLowerCase();
    if (normalizedStatus === 'cancelled' || normalizedStatus === 'canceled') {
      return true;
    }
    let normalizedMessage = message.trim().toLowerCase();
    return normalizedMessage.indexOf('用户取消') >= 0 || normalizedMessage.indexOf('已终止') >= 0 ||
      normalizedMessage.indexOf('task cancelled') >= 0 || normalizedMessage.indexOf('task canceled') >= 0;
  }

  private isTaskCancelled(taskId: string): boolean {
    let task = this.findTask(taskId);
    if (!task) {
      return false;
    }
    return this.isWorkflowCancelledStatus(task.lastStatus, task.lastMessage);
  }

  private taskCardRenderKey(task: WorkflowTask): string {
    let keyParts: string[] = [
      task.id,
      task.title,
      task.source,
      task.enabled ? '1' : '0',
      task.lastStatus,
      task.lastRun,
      task.lastMessage,
      String(this.cardContextRenderVersion)
    ];
    return ArkJSON.stringify(keyParts);
  }

  private taskRowRenderKey(task: WorkflowTask): string {
    return this.taskCardRenderKey(task) + '|' + (this.runningTaskId === task.id ? 'running' : 'idle');
  }

  private isTaskHomeRunning(taskId: string): boolean {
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
      this.clearTaskContextSaveTimer(this.taskHomeInfoTaskId);
      if (!this.persistTaskContextDraft(this.taskHomeInfoTaskId)) { return; }
      this.tasks = WorkflowStorage.updateTaskInfo(this.filesDir, this.taskHomeInfoTaskId, this.taskHomeInfoName,
        this.taskHomeInfoSceneId);
      this.taskHomeInfoOpen = false;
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

  private taskInputWorkflow(task: WorkflowTask): WorkflowDefinition | null {
    try {
      return WorkflowStorage.validateWorkflowJson((this.findTask(task.id) ?? task).workflowJson, false);
    } catch (e) {
      return null;
    }
  }

  private taskInputs(task: WorkflowTask): WorkflowTaskInput[] {
    const workflow = this.taskInputWorkflow(task);
    return workflow ? workflowTaskInputs(workflow) : [];
  }

  private taskInputError(task: WorkflowTask): string {
    const workflow = this.taskInputWorkflow(task);
    if (!workflow) { return ''; }
    for (const field of workflowTaskInputs(workflow)) {
      const error = workflowTaskInputError(field, workflowTaskInputValue(field, workflow.context));
      if (error) { return error; }
    }
    return '';
  }

  private savedTaskInputValue(task: WorkflowTask, input: WorkflowTaskInput): string {
    return workflowTaskInputValue(input, this.taskInputWorkflow(task)?.context);
  }

  private taskInputDraft(task: WorkflowTask, input: WorkflowTaskInput): string {
    const value = this.cardContextDrafts[task.id]?.[input.key];
    return typeof value === 'string' ? value : this.savedTaskInputValue(task, input);
  }

  private setTaskContextDraft(taskId: string, values: WorkflowJsonMap): void {
    const next: Record<string, WorkflowJsonMap> = {};
    for (const key of Object.keys(this.cardContextDrafts)) {
      if (key !== taskId) { next[key] = this.cardContextDrafts[key]; }
    }
    if (Object.keys(values).length > 0) { next[taskId] = values; }
    this.cardContextDrafts = next;
  }

  private removeTaskContextDraft(taskId: string): void {
    this.setTaskContextDraft(taskId, {});
  }

  private taskContextSaveTimerId(taskId: string): number {
    let timerId = this.cardContextSaveTimerIds[taskId];
    if (timerId === undefined) {
      return -1;
    }
    return timerId;
  }

  private setTaskContextSaveTimerId(taskId: string, timerId: number): void {
    let next: Record<string, number> = {};
    let keys = Object.keys(this.cardContextSaveTimerIds);
    for (let i = 0; i < keys.length; i++) {
      next[keys[i]] = this.cardContextSaveTimerIds[keys[i]];
    }
    next[taskId] = timerId;
    this.cardContextSaveTimerIds = next;
  }

  private removeTaskContextSaveTimerId(taskId: string): void {
    let next: Record<string, number> = {};
    let keys = Object.keys(this.cardContextSaveTimerIds);
    for (let i = 0; i < keys.length; i++) {
      if (keys[i] !== taskId) {
        next[keys[i]] = this.cardContextSaveTimerIds[keys[i]];
      }
    }
    this.cardContextSaveTimerIds = next;
  }

  private clearTaskContextSaveTimer(taskId: string): void {
    let timerId = this.taskContextSaveTimerId(taskId);
    if (timerId !== -1) {
      clearTimeout(timerId);
    }
    this.removeTaskContextSaveTimerId(taskId);
  }

  private clearAllTaskContextSaveTimers(): void {
    let keys = Object.keys(this.cardContextSaveTimerIds);
    for (let i = 0; i < keys.length; i++) {
      let timerId = this.cardContextSaveTimerIds[keys[i]];
      if (timerId !== undefined && timerId !== -1) {
        clearTimeout(timerId);
      }
    }
    this.cardContextSaveTimerIds = {};
  }

  private flushTaskContextDrafts(): boolean {
    const ids = Object.keys(this.cardContextDrafts);
    for (const taskId of ids) {
      this.clearTaskContextSaveTimer(taskId);
      this.persistTaskContextDraft(taskId);
    }
    return ids.length > 0;
  }

  private syncTaskContextDraft(task: WorkflowTask, input: WorkflowTaskInput, value: string): void {
    this.clearTaskContextSaveTimer(task.id);
    const next: WorkflowJsonMap = {};
    const draft = this.cardContextDrafts[task.id] ?? {};
    for (const key of Object.keys(draft)) {
      if (key !== input.key) { next[key] = draft[key]; }
    }
    if (value !== this.savedTaskInputValue(task, input)) { next[input.key] = value; }
    this.setTaskContextDraft(task.id, next);
    if (Object.keys(next).length === 0 || this.editingTaskInputId === task.id || this.isTaskExecutionBusy()) {
      return;
    }
    let taskId = task.id;
    let timerId = setTimeout(() => {
      this.removeTaskContextSaveTimerId(taskId);
      this.persistTaskContextDraft(taskId);
    }, CARD_CONTEXT_SAVE_DELAY_MS);
    this.setTaskContextSaveTimerId(taskId, timerId);
  }

  private persistTaskContextDraft(taskId: string): boolean {
    const values = this.cardContextDrafts[taskId];
    if (!values) { return true; }
    if (this.filesDir.length === 0) { return false; }
    try {
      this.tasks = WorkflowStorage.updateTaskContextValues(this.filesDir, taskId, values);
      this.removeTaskContextDraft(taskId);
      return true;
    } catch (e) {
      let err = e as Error;
      try {
        this.tasks = WorkflowStorage.loadTasks(this.filesDir);
      } catch (innerError) {
      }
      this.refreshCardContextInputs();
      showToastSafely('任务输入保存失败：' + err.message, 2500);
      return false;
    }
  }

  private openTaskHomeCreate(): void {
    if (this.isTaskExecutionBusy()) { return; }
    if (this.taskHomeSceneId !== ALL_TASK_SCENES) { this.taskScene = this.taskHomeSceneId; }
    this.openCreateEditor();
  }

  private openTaskHomeEdit(taskId: string): void {
    if (!this.isTaskExecutionBusy()) { this.openEditEditor(taskId); }
  }

  private batchRunButtonText(): string {
    if (this.batchSyncing) { return '回顾你的一天'; }
    if (this.batchRunning) {
      return this.batchStopRequested ? '正在停止…' : '停止执行';
    }
    let count = this.enabledTaskCount();
    if (count === 0) {
      return '暂无开启任务';
    }
    return '回顾你的一天';
  }

  private batchRunButtonEnabled(): boolean {
    if (this.batchSyncing) { return false; }
    return this.batchRunning ? !this.batchStopRequested :
      this.enabledTaskCount() > 0 && !this.batchPreparing && !this.isTaskExecutionBusy();
  }

  private stopEnabledTasks(): void {
    if (!this.batchRunning || this.batchSyncing || this.batchStopRequested || this.batchCancellation === null) { return; }
    // Set the queue stop flag before cancelling the current asynchronous operation.
    this.batchStopRequested = true;
    this.batchRunStatusText = '正在停止当前任务，后续任务不再下发…';
    this.batchCancellation.cancel();
    AppLogger.info('Workflow.Batch', 'Stop requested currentTask=' + this.runningTaskId);
    if (this.taskControlMode === 'phone' && this.phoneControlBusy) {
      try {
        SelfHdcTestRunner.shared().recordExternal('WORKFLOW_BATCH_STOP: cancel current task; drop remaining queue');
      } catch (e) {
        AppLogger.warnCause('Workflow.Batch', 'Stop log failed; cancellation was already requested', e as Error);
      }
    }
  }

  private openCreateEditor(mode: string = 'graph'): void {
    this.editingTaskId = '';
    this.editorSceneId = this.taskScene;
    if (mode === 'graph') {
      this.openBlankGraphEditor();
      return;
    }
    this.openWorkflowEditor(WorkflowStorage.defaultWorkflowForScene(this.taskScene, this.filesDir), mode, this.taskScene);
  }

  private openEditEditor(taskId: string, mode: string = 'graph'): void {
    let flushedContext = this.flushTaskContextDrafts();
    this.cardContextDrafts = {};
    if (!flushedContext) {
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    }
    this.refreshCardContextInputs();
    let task = this.findTask(taskId);
    if (!task) {
      showToastSafely('Workflow 已不存在，请刷新后重试', 1800);
      return;
    }
    this.editingTaskId = task.id;
    this.openWorkflowEditor(WorkflowStorage.readTaskWorkflowJson(this.filesDir, task), mode, task.sceneId);
  }

  private loadFormDefinitions(): void {
    if (this.formsReady) { return; }
    this.formLoadError = '';
    WorkflowFormCatalog.load(getContext(this) as common.UIAbilityContext).then(() => {
      this.formsReady = true;
    }).catch((e: Error) => {
      this.formLoadError = '读取节点配置失败：' + e.message;
    });
  }

  private openWorkflowEditor(rawJson: string, mode: string, sceneId: number): void {
    try {
      if (mode === 'graph') { this.loadFormDefinitions(); }
      this.editorText = rawJson;
      this.editorWorkflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
      this.editorContextText = this.contextToText(this.editorWorkflow.context);
      this.loadWorkflowMetaDraft();
      this.editorMode = mode;
      this.editorSceneId = sceneId;
      this.selectedPath = '';
      this.flowGraphVersion = this.flowGraphVersion + 1;
      this.flowCanvasMounted = true;
      this.flowStructureBusy = false;
      this.syncFlowRenderSteps();
      this.loadNodeDraft(this.selectedPath);
      this.captureEditorBaseline();
      this.editorOpen = true;
    } catch (e) {
      let err = e as Error;
      showToastSafely('无法打开 Workflow：' + err.message, 2500);
    }
  }

  private openBlankGraphEditor(): void {
    this.loadFormDefinitions();
    this.editorSceneId = this.taskScene;
    this.editorWorkflow = {
      metadata: {
        name: 'custom-workflow',
        description: '自定义 Workflow'
      },
      defaults: {
        device: 'Harmony',
        use_qwen3: true,
        use_e2e: true,
        use_experience: false,
        accept_planner_changes: false
      },
      context: {},
      steps: []
    };
    this.editorText = ArkJSON.stringify(this.editorWorkflow, null, 2);
    this.editorContextText = '{}';
    this.loadWorkflowMetaDraft();
    this.editorMode = 'graph';
    this.selectedPath = '';
    this.flowGraphVersion = this.flowGraphVersion + 1;
    this.flowCanvasMounted = true;
    this.flowStructureBusy = false;
    this.syncFlowRenderSteps();
    this.clearNodeDrafts();
    this.captureEditorBaseline();
    this.editorOpen = true;
  }

  private async saveEditor(): Promise<void> {
    if (this.editorSaving) { return; }
    this.editorSaving = true;
    try {
      if (this.editorMode === 'graph') {
        this.applyWorkflowMetaDraft();
        this.applyNodeDrafts();
        this.applyContextDraft();
        this.syncEditorTextFromWorkflow();
      }
      const raw = this.editorText;
      const error = await Bridge.createBridge('ClawMatePlatform').callMethod('workflowValidateEditor', raw) as string;
      if (error) { throw new Error(error); }
      if (!this.editorOpen) { return; }
      let task = WorkflowStorage.createTaskFromJson(this.filesDir, this.editorSceneId, raw, this.editingTaskId);
      if (this.editingTaskId.length > 0) {
        let existing = this.findTask(this.editingTaskId);
        if (existing) {
          task.enabled = existing.enabled;
          task.lastStatus = existing.lastStatus;
          task.lastRun = existing.lastRun;
          task.lastMessage = existing.lastMessage;
          task.configFileName = existing.configFileName;
        }
      }
      this.tasks = WorkflowStorage.upsertTask(this.filesDir, task);
      this.refreshTaskAppAvailability();
      if (this.editingTaskId.length > 0) {
        this.clearTaskContextSaveTimer(this.editingTaskId);
        this.removeTaskContextDraft(this.editingTaskId);
        this.refreshCardContextInputs();
      }
      this.editorOpen = false;
      this.selectedPath = '';
      this.taskScene = this.editorSceneId;
      showToastSafely('Workflow 已保存', 1500);
    } catch (e) {
      let err = e as Error;
      showToastSafely('保存失败：' + err.message, 2500);
    } finally {
      this.editorSaving = false;
    }
  }

  private switchEditorMode(mode: string): void {
    if (this.editorMode === mode) {
      return;
    }
    try {
      if (mode === 'graph') {
        this.loadFormDefinitions();
        this.editorWorkflow = WorkflowStorage.validateWorkflowJson(this.editorText, false);
        this.editorContextText = this.contextToText(this.editorWorkflow.context);
        this.loadWorkflowMetaDraft();
        if (this.selectedPath.length > 0 && !this.stepByPath(this.selectedPath)) {
          this.selectedPath = '';
          this.clearNodeDrafts();
        }
        if (this.selectedPath.length === 0 && this.editorWorkflow.steps.length > 0) {
          this.selectedPath = this.makePath('', ROOT_BRANCH, 0);
        }
        this.expandedLoopPaths = [];
        this.revealAncestorLoopBodies(this.selectedPath);
        this.flowGraphVersion = this.flowGraphVersion + 1;
        this.flowCanvasMounted = true;
        this.flowStructureBusy = false;
        this.syncFlowRenderSteps();
        this.loadNodeDraft(this.selectedPath);
      } else {
        this.applyWorkflowMetaDraft();
        this.applyNodeDrafts();
        this.applyContextDraft();
        this.syncEditorTextFromWorkflow();
      }
      this.editorMode = mode;
    } catch (e) {
      let err = e as Error;
      showToastSafely('切换失败：' + err.message, 2500);
    }
  }

  private findTask(taskId: string): WorkflowTask | null {
    for (let i = 0; i < this.tasks.length; i++) {
      if (this.tasks[i].id === taskId) {
        return this.tasks[i];
      }
    }
    return null;
  }

  private setTaskEnabled(task: WorkflowTask, enabled: boolean): void {
    if (this.isTaskExecutionBusy()) {
      showToastSafely('Workflow 正在执行，请稍后再调整任务开关', 1500);
      return;
    }
    this.tasks = WorkflowStorage.updateTaskEnabled(this.filesDir, task.id, enabled);
  }

  private async runTask(task: WorkflowTask): Promise<void> {
    if (this.isTaskExecutionBusy() || this.batchPreparing) {
      showToastSafely('已有 workflow 正在执行', 1500); return;
    }
    this.preparingTaskId = task.id;
    let startedAt = Date.now();
    try {
      // Let the preparing state paint before disk/config validation or connection setup.
      await new Promise<void>((resolve): void => { setTimeout(resolve, 16); });
      if (this.taskControlMode !== 'phone' && !await this.onEnsureDesktopCompanion()) { return; }
      if (this.batchRunning || this.phoneControlBusy || this.agentExecutionBusy) { return; }
      this.flushTaskContextDrafts();
      if (this.cardContextDrafts[task.id]) { return; }
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
      let currentTask = this.findTask(task.id);
      if (!currentTask) {
        showToastSafely('Workflow 已不存在，请刷新后重试', 1800); return;
      }
      if (!currentTask.enabled) {
        showToastSafely('任务已停用，请先打开开关', 1500); return;
      }
      const inputError = this.taskInputError(currentTask);
      if (inputError) {
        this.preparingTaskId = '';
        this.openTaskHomeInfo(currentTask);
        showToastSafely(inputError, 2500);
        return;
      }
      this.runningTaskId = currentTask.id;
      this.preparingTaskId = '';
      this.tasks = WorkflowStorage.updateTaskRun(this.filesDir, currentTask.id, '运行中', 'Workflow 正在执行');
      AppLogger.info('Workflow.Launch', 'READY task=' + currentTask.id + ' preparationMs=' + (Date.now() - startedAt));
      this.batchCancellation = new WorkflowCancellation();
      await this.runSelectedWorkflow(currentTask, this.batchCancellation, true);
    } catch (e) {
      AppLogger.errorCause('Workflow.Launch', 'Task launch failed', e as Error);
      let terminal = this.runningTaskId === task.id ? WorkflowStorage.loadTasks(this.filesDir)
        .find((row: WorkflowTask): boolean => row.id === task.id) : undefined;
      let finished = terminal && ['failed', 'blocked', 'not_configured', 'cancelled'].includes(terminal.lastStatus);
      let detail = finished && terminal ? terminal.lastMessage : (e as Error).message;
      showToastSafely(detail || '任务无法启动，请查看任务卡的运行结果', 2500);
    } finally {
      this.preparingTaskId = '';
      this.runningTaskId = '';
      this.batchCancellation = null;
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    }
  }

  private async runEnabledTasks(reminderRequest: string = '', automatic: boolean = false): Promise<void> {
    if (this.batchPreparing) { return; }
    // An explicit button tap remains usable if an old reminder expired or window-state detection is unavailable.
    if (!automatic && reminderRequest.length > 0 && CollectionReminderService.pendingIntent(reminderRequest) === null) {
      CollectionReminderService.clearRequest(reminderRequest);
      reminderRequest = '';
    }
    this.batchPreparing = true;
    try { await this.executeEnabledTasks(reminderRequest, automatic); }
    finally { this.batchPreparing = false; }
  }

  private async executeEnabledTasks(reminderRequest: string, automatic: boolean): Promise<void> {
    if (reminderRequest.length > 0 &&
      (!this.active || (automatic && !this.reminderWindowReady) ||
        CollectionReminderService.pendingIntent(reminderRequest) === null)) {
      return;
    }
    if (this.isTaskExecutionBusy()) {
      showToastSafely('已有 workflow 正在执行', 1500);
      return;
    }
    let flushedContext = this.flushTaskContextDrafts();
    this.cardContextDrafts = {};
    if (!flushedContext) {
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    } else {
      this.refreshCardContextInputs();
    }
    let queue = this.enabledTasks();
    if (queue.length === 0) {
      showToastSafely('请先开启至少一个任务', 1500);
      return;
    }
    if (this.taskControlMode !== 'phone' && !await this.onEnsureDesktopCompanion()) {
      return;
    }
    if (this.isTaskExecutionBusy()) { return; }
    if (reminderRequest.length > 0) {
      if (!this.active || (automatic && !this.reminderWindowReady) || !await CollectionReminderService.claim(reminderRequest)) { return; }
      if (!this.active || (automatic && !this.reminderWindowReady)) { return; }
      AppStorage.setOrCreate('collectionReminderActiveBatch', true);
    }
    let cancellation = new WorkflowCancellation();
    this.batchCancellation = cancellation;
    this.batchStopRequested = false;
    this.batchRunning = true;
    this.batchRunStatusText = '准备执行 ' + queue.length + ' 个任务';
    let stoppedByError = false;
    let stoppedByCancel = false;
    let skippedInputs = 0;
    let collectedSummaries = 0;
    const reviewStarted = Date.now();
    try {
      for (let i = 0; i < queue.length; i++) {
        if (cancellation.isCancelled()) {
          stoppedByCancel = true;
          break;
        }
        let currentTask = this.findTask(queue[i].id);
        if (!currentTask || !currentTask.enabled) {
          continue;
        }
        const inputError = this.taskInputError(currentTask);
        if (inputError) {
          skippedInputs++;
          this.tasks = WorkflowStorage.updateTaskRun(this.filesDir, currentTask.id, 'not_configured', inputError);
          continue;
        }
        this.runningTaskId = currentTask.id;
        this.batchRunStatusText = '正在执行 ' + (i + 1) + '/' + queue.length + '：' + currentTask.title;
        this.tasks = WorkflowStorage.updateTaskRun(this.filesDir, currentTask.id, '运行中', 'Workflow 正在执行');
        try {
          if (await this.runSelectedWorkflow(currentTask, cancellation, false, !automatic, reviewStarted)) { collectedSummaries++; }
          this.tasks = WorkflowStorage.loadTasks(this.filesDir);
          if (cancellation.isCancelled() || this.isTaskCancelled(currentTask.id)) {
            stoppedByCancel = true;
            break;
          }
        } catch (e) {
          let err = e as Error;
          if (cancellation.isCancelled() || this.isWorkflowCancelledStatus('', err.message)) {
            stoppedByCancel = true;
            this.tasks = WorkflowStorage.updateTaskRun(this.filesDir, currentTask.id, 'cancelled', '用户取消 workflow');
          } else {
            stoppedByError = true;
            this.tasks = WorkflowStorage.loadTasks(this.filesDir);
            showToastSafely('任务未完成：' + err.message, 2500);
          }
          if (stoppedByCancel) { break; }
        } finally {
          this.runningTaskId = '';
        }
      }
      if (stoppedByCancel || cancellation.isCancelled()) {
        showToastSafely('批量执行已停止，剩余任务未下发', 1800);
      } else if (collectedSummaries > 0) {
        if (AUTO_SYNC_AFTER_BATCH_TASKS && this.active) { await this.syncSavedCollections(); }
        else { showToastSafely('采集结果已保存，可同步到汇总', 2200); }
      } else if (skippedInputs > 0) {
        showToastSafely('有 ' + skippedInputs + ' 个任务需要填写任务输入', 2200);
      } else if (!stoppedByError) {
        showToastSafely('已完成回顾，没有新增可同步的内容', 1800);
      }
    } finally {
      cancellation.setHandler(null);
      this.batchCancellation = null;
      this.batchStopRequested = false;
      this.batchSyncing = false;
      this.batchRunning = false;
      this.runningTaskId = '';
      this.batchRunStatusText = '';
      AppStorage.setOrCreate('collectionReminderActiveBatch', false);
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
    }
  }

  private async syncSavedCollections(): Promise<void> {
    if (this.batchSyncing) { return; }
    this.batchSyncFailed = false;
    this.batchSyncing = true;
    try { if (await this.onSyncCollectedTasks()) { this.androidCollectedResultsReady = false; } }
    catch (error) {
      this.androidCollectedResultsReady = true;
      this.batchSyncFailed = true;
      showToastSafely((error as Error).message, 2500);
    }
    finally { this.batchSyncing = false; SettingsStore.save(); }
  }
  private async runSelectedWorkflow(task: WorkflowTask, cancellation: WorkflowCancellation,
    interactive: boolean = false, autoSave: boolean = false, reviewStarted: number = 0): Promise<boolean> {
    cancellation.throwIfCancelled();
    const saved = this.taskControlMode === 'phone' ? await this.onRunPhoneWorkflow(task, cancellation, interactive, autoSave, reviewStarted) :
      await this.onRunWorkflow(task, cancellation);
    if (saved) { this.androidCollectedResultsReady = true; SettingsStore.save(); }
    return saved;
  }

  private copyWorkflowTask(task: WorkflowTask): void {
    try {
      this.flushTaskContextDrafts();
      let copied = WorkflowStorage.duplicateTask(this.filesDir, task.id);
      this.reloadTasks();
      showToastSafely('已复制：' + copied.title, 1500);
    } catch (e) {
      let err = e as Error;
      showToastSafely('复制失败：' + err.message, 2500);
    }
  }

  private deleteWorkflowTask(task: WorkflowTask): void {
    if (this.runningTaskId === task.id) {
      showToastSafely('Workflow 正在执行，无法删除', 1500);
      return;
    }
    promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, 
      title: '删除 Workflow',
      message: '将删除“' + task.title + '”及其配置文件。此操作不可恢复。',
      buttons: [
        { text: '取消', color: AppTheme.dialogText('#666666') },
        { text: '删除', color: AppTheme.dialogText('#FF4D4F') }
      ]
    }).then((data: promptAction.ShowDialogSuccessResponse) => {
      if (data.index === 1) {
        this.clearTaskContextSaveTimer(task.id);
        this.removeTaskContextDraft(task.id);
        this.tasks = WorkflowStorage.deleteTask(this.filesDir, task.id);
        this.refreshTaskAppAvailability();
        if (this.editingTaskId === task.id) {
          this.editorOpen = false;
          this.editingTaskId = '';
          this.selectedPath = '';
        }
        showToastSafely('Workflow 已删除', 1500);
      }
    }).catch(() => {});
  }

  private contextToText(context: WorkflowJsonMap | undefined): string {
    if (!context) {
      return '{}';
    }
    return ArkJSON.stringify(context, null, 2);
  }

  private applyContextDraft(): void {
    let text = this.editorContextText.trim();
    if (!this.editorWorkflow.context && (!text || text === '{}')) { return; }
    if (text.length === 0) {
      this.editorWorkflow.context = {};
      return;
    }
    this.editorWorkflow.context = ArkJSON.parse(text) as WorkflowJsonMap;
  }

  private syncEditorTextFromWorkflow(): void {
    this.editorText = ArkJSON.stringify(this.editorWorkflow, null, 2);
  }

  private cloneWorkflow(workflow: WorkflowDefinition): WorkflowDefinition {
    return ArkJSON.parse(ArkJSON.stringify(workflow)) as WorkflowDefinition;
  }

  private cloneStepList(steps: WorkflowStep[]): WorkflowStep[] {
    return ArkJSON.parse(ArkJSON.stringify(steps)) as WorkflowStep[];
  }

  private syncFlowRenderSteps(): void {
    this.flowRenderSteps = this.cloneStepList(this.editorWorkflow.steps);
  }

  private stepListRenderKey(steps: WorkflowStep[]): string {
    return ArkJSON.stringify(steps);
  }

  private flowDisplaySteps(): WorkflowStep[] {
    if (this.stepListRenderKey(this.flowRenderSteps) === this.stepListRenderKey(this.editorWorkflow.steps)) {
      return this.flowRenderSteps;
    }
    return this.editorWorkflow.steps;
  }

  private maxStepDepth(steps: WorkflowStep[], depth: number): number {
    let maxDepth = depth;
    for (let i = 0; i < steps.length; i++) {
      let step = steps[i];
      if (step.steps && step.steps.length > 0) {
        maxDepth = Math.max(maxDepth, this.maxStepDepth(step.steps, depth + 1));
      }
      if (step.then_steps && step.then_steps.length > 0) {
        maxDepth = Math.max(maxDepth, this.maxStepDepth(step.then_steps, depth + 1));
      }
      if (step.else_steps && step.else_steps.length > 0) {
        maxDepth = Math.max(maxDepth, this.maxStepDepth(step.else_steps, depth + 1));
      }
    }
    return maxDepth;
  }

  private flowMaxDepth(): number {
    return this.maxStepDepth(this.flowDisplaySteps(), 0);
  }

  private markWorkflowChanged(): void {
    this.editorWorkflow = this.cloneWorkflow(this.editorWorkflow);
    this.syncEditorTextFromWorkflow();
    this.syncFlowRenderSteps();
  }

  private markWorkflowStructureChanged(expandedLoops: WorkflowStep[]): void {
    this.closeTaskEditorNodeActions();
    this.expandedLoopPaths = expandedLoops.map((step: WorkflowStep): string =>
      this.findTaskEditorNodePath(this.editorWorkflow.steps, step, '', ROOT_BRANCH)).filter((path: string): boolean => !!path);
    this.flowGraphVersion = this.flowGraphVersion + 1;
    this.editorWorkflow = this.cloneWorkflow(this.editorWorkflow);
    this.syncEditorTextFromWorkflow();
    this.syncFlowRenderSteps();
    this.restorePendingStructureSelection();
    this.flowCanvasMounted = true;
    this.flowStructureBusy = false;
    this.flushPendingTemplateInsert();
  }

  private prepareStructureSelectionRestore(path: string): void {
    this.pendingStructureSelectionPath = path;
    this.selectedPath = '';
    this.clearNodeDrafts();
  }

  private restorePendingStructureSelection(): void {
    let path = this.pendingStructureSelectionPath;
    this.pendingStructureSelectionPath = '';
    if (path.length > 0 && this.stepByPath(path)) {
      this.selectedPath = path;
      this.revealAncestorLoopBodies(path);
      this.loadNodeDraft(path);
      return;
    }
    if (this.selectedPath.length > 0 && !this.stepByPath(this.selectedPath)) {
      this.selectedPath = '';
      this.clearNodeDrafts();
    }
  }

  private queueTemplateInsert(templateKey: string): void {
    this.pendingTemplateInsertKeys.push(templateKey);
  }

  private takePendingTemplateInsertKey(): string {
    if (this.pendingTemplateInsertKeys.length === 0) {
      return '';
    }
    let key = this.pendingTemplateInsertKeys[0];
    this.pendingTemplateInsertKeys.splice(0, 1);
    return key;
  }

  private flushPendingTemplateInsert(): void {
    let templateKey = this.takePendingTemplateInsertKey();
    if (templateKey.length > 0) {
      this.insertTemplateAfterSelection(templateKey);
    }
  }

  private clearNodeDrafts(): void {
    this.loadNodeDraft('');
  }

  private loadNodeDraft(path: string): void {
    this.formSession++;
    this.nodeFormError = '';
    this.summaryFormError = '';
    const step = this.stepByPath(path);
    const summary = path ? this.pairSummaryStepByPath(path) : null;
    this.nodeDraft = step ? this.formJson(step) : '';
    this.summaryDraft = summary ? this.formJson(summary) : '';
  }

  // Child nodes are edited by the graph. Keep them out of field-level serialization.
  private formJson(step: WorkflowStep): string {
    const source = step as Object as WorkflowJsonMap;
    const own: WorkflowJsonMap = {};
    for (const key of Object.keys(source)) {
      if (key !== 'steps' && key !== 'then_steps' && key !== 'else_steps') { own[key] = source[key]; }
    }
    return ArkJSON.stringify(own);
  }

  private taskInputsUsedByOtherNodes(): string[] {
    const selected = this.selectedStep();
    if (!selected) { return []; }
    const graph = ArkJSON.stringify(this.editorWorkflow.steps);
    const own = this.formJson(selected);
    return workflowTaskInputs(this.editorWorkflow).filter((input: WorkflowTaskInput): boolean => {
      const token = '$' + '{context.' + input.key + '}';
      return graph.split(token).length > own.split(token).length;
    }).map((input: WorkflowTaskInput): string => input.key);
  }

  private restoreBranches(draft: string, previous: WorkflowStep): WorkflowStep {
    const result = ArkJSON.parse(draft) as WorkflowStep;
    if (previous.steps !== undefined) { result.steps = previous.steps; }
    if (previous.then_steps !== undefined) { result.then_steps = previous.then_steps; }
    if (previous.else_steps !== undefined) { result.else_steps = previous.else_steps; }
    return result;
  }

  // Replace only the selected node(s); the renderer edits the original JSON including unknown keys.
  private applyNodeDrafts(): boolean {
    const invalid = this.nodeFormError || this.summaryFormError;
    if (invalid) { throw new Error(invalid); }
    if (!this.selectedPath || !this.nodeDraft) { return false; }
    const container = this.containerByPath(this.selectedPath);
    const index = this.pathIndex(this.selectedPath);
    if (!container || !container[index]) { return false; }
    const changed = this.formJson(container[index]) !== this.nodeDraft;
    const summaryChanged = this.summaryDraft.length > 0 && this.formJson(container[index + 1]) !== this.summaryDraft;
    if (changed) { container[index] = this.restoreBranches(this.nodeDraft, container[index]); }
    if (summaryChanged) { container[index + 1] = this.restoreBranches(this.summaryDraft, container[index + 1]); }
    return changed || summaryChanged;
  }

  private makePath(parentPath: string, branch: string, index: number): string {
    let part = branch + ':' + index;
    return parentPath.length > 0 ? parentPath + '/' + part : part;
  }

  private parsePath(path: string): StepPathPart[] {
    let parts: StepPathPart[] = [];
    if (path.length === 0) {
      return parts;
    }
    let rawParts = path.split('/');
    for (let i = 0; i < rawParts.length; i++) {
      let pos = rawParts[i].lastIndexOf(':');
      if (pos > 0) {
        let index = Number(rawParts[i].substring(pos + 1));
        if (!isNaN(index)) {
          parts.push({
            branch: rawParts[i].substring(0, pos),
            index: index
          });
        }
      }
    }
    return parts;
  }

  private branchSteps(parentStep: WorkflowStep, branch: string): WorkflowStep[] {
    if (branch === CHILD_BRANCH_THEN) {
      if (!parentStep.then_steps) {
        parentStep.then_steps = [];
      }
      return parentStep.then_steps;
    }
    if (branch === CHILD_BRANCH_ELSE) {
      if (!parentStep.else_steps) {
        parentStep.else_steps = [];
      }
      return parentStep.else_steps;
    }
    if (!parentStep.steps) {
      parentStep.steps = [];
    }
    return parentStep.steps;
  }

  private stepByPath(path: string): WorkflowStep | null {
    let parts = this.parsePath(path);
    if (parts.length === 0) {
      return null;
    }
    let currentSteps = this.editorWorkflow.steps;
    let currentStep: WorkflowStep | null = null;
    for (let i = 0; i < parts.length; i++) {
      if (parts[i].branch === ROOT_BRANCH) {
        currentSteps = this.editorWorkflow.steps;
      } else {
        if (!currentStep) {
          return null;
        }
        currentSteps = this.branchSteps(currentStep, parts[i].branch);
      }
      if (parts[i].index < 0 || parts[i].index >= currentSteps.length) {
        return null;
      }
      currentStep = currentSteps[parts[i].index];
    }
    return currentStep;
  }

  private containerByPath(path: string): WorkflowStep[] | null {
    let parts = this.parsePath(path);
    if (parts.length === 0) {
      return this.editorWorkflow.steps;
    }
    let currentSteps = this.editorWorkflow.steps;
    let currentStep: WorkflowStep | null = null;
    for (let i = 0; i < parts.length; i++) {
      if (parts[i].branch === ROOT_BRANCH) {
        currentSteps = this.editorWorkflow.steps;
      } else {
        if (!currentStep) {
          return null;
        }
        currentSteps = this.branchSteps(currentStep, parts[i].branch);
      }
      if (i === parts.length - 1) {
        return currentSteps;
      }
      if (parts[i].index < 0 || parts[i].index >= currentSteps.length) {
        return null;
      }
      currentStep = currentSteps[parts[i].index];
    }
    return currentSteps;
  }

  private selectedIndex(): number {
    let parts = this.parsePath(this.selectedPath);
    if (parts.length === 0) {
      return -1;
    }
    return parts[parts.length - 1].index;
  }

  private replaceLastPathIndex(path: string, index: number): string {
    let parts = this.parsePath(path);
    if (parts.length === 0) {
      return '';
    }
    parts[parts.length - 1].index = index;
    let next = '';
    for (let i = 0; i < parts.length; i++) {
      next = this.makePath(next, parts[i].branch, parts[i].index);
    }
    return next;
  }

  private finishNodeEdit(): boolean {
    try {
      if (this.applyNodeDrafts()) { this.markWorkflowChanged(); }
      return true;
    } catch (e) {
      showToastSafely((e as Error).message, 2200);
      return false;
    }
  }

  private selectStep(path: string): void {
    if (this.selectedPath === path || !this.finishNodeEdit()) { return; }
    this.selectedPath = path;
    this.loadNodeDraft(path);
  }

  private toggleLoopBody(path: string): void {
    if (this.flowStructureBusy || this.editorSaving || this.taskEditorDragPath) { return; }
    this.closeTaskEditorNodeActions();
    if (!this.expandedLoopPaths.includes(path)) {
      this.expandedLoopPaths = [...this.expandedLoopPaths, path];
      return;
    }
    if (this.selectedPath.startsWith(path + '/')) {
      this.selectStep('');
      if (this.selectedPath.length > 0) { return; }
    }
    this.expandedLoopPaths = this.expandedLoopPaths.filter((openPath: string): boolean => openPath !== path);
  }

  private revealAncestorLoopBodies(path: string): void {
    const parts = this.parsePath(path);
    const expanded = this.expandedLoopPaths.slice();
    let parentPath = '';
    for (let index = 0; index < parts.length - 1; index++) {
      parentPath = this.makePath(parentPath, parts[index].branch, parts[index].index);
      if (parts[index + 1].branch === CHILD_BRANCH_STEPS && !expanded.includes(parentPath)) {
        expanded.push(parentPath);
      }
    }
    if (expanded.length !== this.expandedLoopPaths.length) { this.expandedLoopPaths = expanded; }
  }

  private expandedLoopSteps(): WorkflowStep[] {
    const steps: WorkflowStep[] = [];
    for (const path of this.expandedLoopPaths) {
      const step = this.stepByPath(path);
      if (step?.type === 'loop') { steps.push(step); }
    }
    return steps;
  }

  private currentInsertContainer(): WorkflowStep[] {
    if (this.selectedPath.length === 0) {
      return this.editorWorkflow.steps;
    }
    let container = this.containerByPath(this.selectedPath);
    return container ? container : this.editorWorkflow.steps;
  }

  private currentInsertIndex(container: WorkflowStep[]): number {
    if (this.selectedPath.length === 0) {
      return container.length;
    }
    let index = this.selectedIndex();
    if (index < 0 || index >= container.length) {
      return container.length;
    }
    let groupIndex = this.groupStartIndex(container, index);
    if (this.isShotSummaryPairAt(container, groupIndex)) {
      return groupIndex + 2;
    }
    return groupIndex + 1;
  }

  private nextStepId(container: WorkflowStep[]): number {
    let maxId = 0;
    for (let i = 0; i < container.length; i++) {
      let value = Number(container[i].id);
      if (!isNaN(value) && value > maxId) {
        maxId = value;
      }
    }
    return maxId + 1;
  }

  private defaultImageVariable(container: WorkflowStep[], insertIndex: number): string {
    for (let i = insertIndex - 1; i >= 0; i--) {
      let step = container[i];
      if (step.type === 'gui_action' && step.action === 'screenshot') {
        return '${steps.' + String(step.id) + '.output.image_b64}';
      }
    }
    return '${steps.1.output.image_b64}';
  }

  private shotImageVariable(step: WorkflowStep): string {
    return '${steps.' + String(step.id) + '.output.image_b64}';
  }

  private legacyShotImageVariable(step: WorkflowStep): string {
    return '${steps.' + String(step.id) + '.output.image_path}';
  }

  private isScreenshotStep(step: WorkflowStep): boolean {
    return step.type === 'gui_action' && step.action === 'screenshot';
  }

  private isSummaryStepForImage(step: WorkflowStep, imageVariable: string): boolean {
    if (step.type !== 'tool' || step.tool_name !== 'vlm_qa' || !step.inputs) {
      return false;
    }
    return step.inputs.mode === 'summary' && step.inputs.image === imageVariable;
  }

  private isShotSummaryPairAt(steps: WorkflowStep[], index: number): boolean {
    if (index < 0 || index + 1 >= steps.length) {
      return false;
    }
    let shot = steps[index];
    let summary = steps[index + 1];
    return this.isScreenshotStep(shot) &&
      (this.isSummaryStepForImage(summary, this.shotImageVariable(shot)) ||
        this.isSummaryStepForImage(summary, this.legacyShotImageVariable(shot)));
  }

  private isSummaryPartOfPair(steps: WorkflowStep[], index: number): boolean {
    if (index <= 0) {
      return false;
    }
    return this.isShotSummaryPairAt(steps, index - 1);
  }

  private groupStartIndex(container: WorkflowStep[], index: number): number {
    if (this.isSummaryPartOfPair(container, index)) {
      return index - 1;
    }
    return index;
  }

  private groupStartPath(path: string, container: WorkflowStep[] | null): string {
    if (!container) {
      return path;
    }
    let index = this.pathIndex(path);
    if (index < 0 || index >= container.length) {
      return path;
    }
    let groupIndex = this.groupStartIndex(container, index);
    return groupIndex === index ? path : this.replaceLastPathIndex(path, groupIndex);
  }

  private workflowGroupStartPath(path: string): string {
    return this.groupStartPath(path, this.containerByPath(path));
  }

  private isWorkflowStepPathValid(path: string): boolean {
    let container = this.containerByPath(path);
    let index = this.pathIndex(path);
    return container !== null && index >= 0 && index < container.length;
  }

  private resolvedDeletePath(path: string): string {
    let groupPath = this.workflowGroupStartPath(path);
    if (this.isWorkflowStepPathValid(groupPath)) {
      return groupPath;
    }
    return '';
  }

  private pairSummaryStepByPath(path: string): WorkflowStep | null {
    let container = this.containerByPath(path);
    let index = this.pathIndex(path);
    if (!container || !this.isShotSummaryPairAt(container, index)) {
      return null;
    }
    return container[index + 1];
  }

  private stepGroupLength(container: WorkflowStep[], index: number): number {
    let groupIndex = this.groupStartIndex(container, index);
    return this.isShotSummaryPairAt(container, groupIndex) ? 2 : 1;
  }

  private visibleFlowItems(steps: WorkflowStep[], parentPath: string, branch: string): FlowRenderItem[] {
    let items: FlowRenderItem[] = [];
    for (let i = 0; i < steps.length; i++) {
      if (this.isSummaryPartOfPair(steps, i)) {
        continue;
      }
      let step = steps[i];
      let path = this.makePath(parentPath, branch, i);
      if (this.isShotSummaryPairAt(steps, i)) {
        items.push({
          key: this.flowItemKey(steps, parentPath, branch, step, i),
          path: path,
          step: step,
          summary: steps[i + 1],
          isPair: true
        });
      } else {
        items.push({
          key: this.flowItemKey(steps, parentPath, branch, step, i),
          path: path,
          step: step,
          isPair: false
        });
      }
    }
    return items;
  }

  private flowItemKey(steps: WorkflowStep[], parentPath: string, branch: string, step: WorkflowStep, index: number): string {
    let branchKey = String(this.flowGraphVersion) + ':' + this.makePath(parentPath, branch, index);
    if (this.isShotSummaryPairAt(steps, index)) {
      return branchKey + ':pair:' + String(step.id) + ':' + String(steps[index + 1].id);
    }
    if (this.isSummaryPartOfPair(steps, index)) {
      return branchKey + ':pair-summary:' + String(step.id);
    }
    return branchKey + ':step:' + String(step.id) + ':' + step.type;
  }

  private rootIndexFromPath(path: string): number {
    let parts = this.parsePath(path);
    if (parts.length !== 1 || parts[0].branch !== ROOT_BRANCH) {
      return -1;
    }
    return parts[0].index;
  }

  private isLockedRootFirstPath(path: string): boolean {
    return this.rootIndexFromPath(path) === 0;
  }

  private canDeleteStepAtPath(path: string): boolean {
    let groupPath = this.workflowGroupStartPath(path);
    return this.isWorkflowStepPathValid(groupPath) && !this.isLockedRootFirstPath(groupPath);
  }

  private canMoveStepAtPath(path: string, offset: number): boolean {
    let container = this.renderContainerByPath(path);
    if (!container) {
      container = this.containerByPath(path);
    }
    return this.canMoveStepInContainer(container, path, offset);
  }

  private canMoveStepInContainer(container: WorkflowStep[] | null, path: string, offset: number): boolean {
    let index = this.pathIndex(path);
    if (!container || index < 0 || index >= container.length || offset === 0) {
      return false;
    }
    index = this.groupStartIndex(container, index);
    let groupLength = this.stepGroupLength(container, index);
    if (offset < 0) {
      return index > 0;
    }
    return index + groupLength < container.length;
  }

  private renderContainerByPath(path: string): WorkflowStep[] | null {
    return this.containerByRootSteps(this.flowRenderSteps, path);
  }

  private containerByRootSteps(rootSteps: WorkflowStep[], path: string): WorkflowStep[] | null {
    let parts = this.parsePath(path);
    if (parts.length === 0) {
      return rootSteps;
    }
    let currentSteps = rootSteps;
    let currentStep: WorkflowStep | null = null;
    for (let i = 0; i < parts.length; i++) {
      if (parts[i].branch === ROOT_BRANCH) {
        currentSteps = rootSteps;
      } else {
        if (!currentStep) {
          return null;
        }
        currentSteps = this.readBranchSteps(currentStep, parts[i].branch);
      }
      if (i === parts.length - 1) {
        return currentSteps;
      }
      if (parts[i].index < 0 || parts[i].index >= currentSteps.length) {
        return null;
      }
      currentStep = currentSteps[parts[i].index];
    }
    return currentSteps;
  }

  private readBranchSteps(parentStep: WorkflowStep, branch: string): WorkflowStep[] {
    if (branch === CHILD_BRANCH_THEN) {
      return parentStep.then_steps ? parentStep.then_steps : [];
    }
    if (branch === CHILD_BRANCH_ELSE) {
      return parentStep.else_steps ? parentStep.else_steps : [];
    }
    return parentStep.steps ? parentStep.steps : [];
  }

  private insertTemplateAfterSelection(templateKey: string): void {
    if (this.flowStructureBusy) {
      this.queueTemplateInsert(templateKey);
      return;
    }
    if (!this.finishNodeEdit()) { return; }
    let hasSelectedNode = this.selectedPath.length > 0 && this.stepByPath(this.selectedPath) !== null;
    if (!hasSelectedNode) {
      this.selectedPath = '';
    }
    let container = hasSelectedNode ? this.currentInsertContainer() : this.editorWorkflow.steps;
    let insertIndex = hasSelectedNode ? this.currentInsertIndex(container) : container.length;
    let newPath = hasSelectedNode ?
      this.replaceLastPathIndex(this.selectedPath, insertIndex) : this.makePath('', ROOT_BRANCH, insertIndex);
    this.insertTemplateIntoContainer(container, insertIndex, templateKey, newPath);
  }

  private insertTemplateIntoBranch(parentPath: string, branch: string, templateKey: string): void {
    if (this.flowStructureBusy) {
      this.queueTemplateInsert(templateKey);
      return;
    }
    if (!this.finishNodeEdit()) { return; }
    let parent = this.stepByPath(parentPath);
    if (!parent) {
      return;
    }
    let container = this.branchSteps(parent, branch);
    this.insertTemplateIntoContainer(container, container.length, templateKey,
      this.makePath(parentPath, branch, container.length));
  }

  private insertTemplateIntoContainer(container: WorkflowStep[], insertIndex: number, templateKey: string,
    newPath: string): void {
    const expandedLoops = this.expandedLoopSteps();
    if (templateKey === 'shot_summary') {
      let shotId = this.nextStepId(container);
      let summaryId = shotId + 1;
      let shot = this.createTemplateStep('screenshot', shotId, '');
      let summary = this.createTemplateStep('summary', summaryId, '${steps.' + shotId + '.output.image_b64}');
      container.splice(insertIndex, 0, shot, summary);
      this.prepareStructureSelectionRestore(newPath);
      this.markWorkflowStructureChanged(expandedLoops);
      return;
    }
    let nextId = this.nextStepId(container);
    let imageVariable = this.defaultImageVariable(container, insertIndex);
    let step = this.createTemplateStep(templateKey, nextId, imageVariable);
    container.splice(insertIndex, 0, step);
    this.prepareStructureSelectionRestore(newPath);
    this.markWorkflowStructureChanged(expandedLoops);
  }

  private createTemplateStep(templateKey: string, id: number, imageVariable: string): WorkflowStep {
    if (templateKey === 'open_app') {
      return { id: id, type: 'gui_task', action: 'collection_open_app', on_error: 'stop' };
    }
    if (templateKey === 'gui_task') {
      return { id: id, type: 'gui_task', action: 'gui_operation', operation_mode: 'model', task_description: '', on_error: 'stop' };
    }
    if (templateKey === 'collection_read_pages') {
      return { id: id, type: 'android_accessibility', action: 'collection_read_pages', page_limit: 3, direction: 'down', on_error: 'stop' };
    }
    if (templateKey === 'collection_preview') {
      return { id: id, type: 'android_accessibility', action: 'collection_preview', on_error: 'stop' };
    }
    if (templateKey === 'screenshot') {
      return { id: id, type: 'gui_action', action: 'screenshot', file_name: 'screen_' + id + '.jpg' };
    }
    if (templateKey === 'summary') {
      return {
        id: id,
        type: 'tool',
        tool_name: 'vlm_qa',
        inputs: {
          mode: 'summary',
          image: imageVariable,
          question: '请用一段话总结当前截图中的关键信息，不要使用 Markdown 格式。'
        }
      };
    }
    if (templateKey === 'click') {
      return { id: id, type: 'gui_action', action: 'click', x: 540, y: 1200 };
    }
    if (templateKey === 'input') {
      return { id: id, type: 'gui_action', action: 'input', text: '输入文本' };
    }
    if (templateKey === 'swipe_coords') {
      return { id: id, type: 'gui_action', action: 'swipe_with_coords', start_x: 540, start_y: 1700, end_x: 540, end_y: 650 };
    }
    if (templateKey === 'wait') {
      return { id: id, type: 'gui_action', action: 'sleep', seconds: 1 };
    }
    if (templateKey === 'keyevent') {
      return { id: id, type: 'gui_action', action: 'keyevent', key: 'BACK' };
    }
    if (templateKey === 'if') {
      return {
        id: id,
        type: 'if',
        condition: { type: 'natural_language', text: '' },
        then_steps: [],
        else_steps: []
      };
    }
    if (templateKey === 'until_loop') {
      return {
        id: id,
        type: 'loop',
        max_times: 10,
        break_if: { type: 'natural_language', text: '' },
        steps: []
      };
    }
    return { id: id, type: 'loop', times: 3, steps: [] };
  }

  private deleteStepAtPath(path: string): void {
    if (this.flowStructureBusy) {
      return;
    }
    path = this.resolvedDeletePath(path);
    if (path.length === 0) {
      return;
    }
    if (!this.canDeleteStepAtPath(path)) {
      return;
    }
    if (!this.finishNodeEdit()) { return; }
    let container = this.containerByPath(path);
    let index = this.pathIndex(path);
    if (!container || index < 0 || index >= container.length) {
      return;
    }
    const expandedLoops = this.expandedLoopSteps();
    let count = this.stepGroupLength(container, index);
    container.splice(index, count);
    this.pendingStructureSelectionPath = '';
    this.selectedPath = '';
    this.clearNodeDrafts();
    this.markWorkflowStructureChanged(expandedLoops);
  }

  private measureTaskEditorViewport(area: Area): void {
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
    if (this.taskEditorDragPath || this.nodeSwipePath || this.flowStructureBusy) { return; }
    if (this.nodeActionsPath) {
      const wasOpen = this.nodeActionsPath === path;
      this.closeTaskEditorNodeActions();
      if (wasOpen) { return; }
    }
    this.selectStep(this.selectedPath === path ? '' : path);
  }

  private nodeActionsWidth(path: string): number {
    return NODE_SWIPE_ACTION_WIDTH * (this.canDeleteStepAtPath(path) ? 2 : 1);
  }

  private taskEditorNodeHeaderOffset(path: string): number {
    if (this.nodeSwipePath === path) { return this.nodeSwipeOffset; }
    return this.nodeActionsPath === path ? -this.nodeActionsWidth(path) : 0;
  }

  private closeTaskEditorNodeActions(): void {
    this.nodeActionsPath = '';
    this.nodeSwipePath = '';
    this.nodeSwipeOffset = 0;
  }

  private startTaskEditorNodeSwipe(path: string): void {
    if (this.taskEditorDragPath || this.flowStructureBusy || this.editorSaving) { return; }
    if (this.nodeActionsPath !== path) { this.closeTaskEditorNodeActions(); }
    this.nodeSwipeOffset = this.taskEditorNodeHeaderOffset(path);
    this.nodeSwipePath = path;
  }

  private updateTaskEditorNodeSwipe(path: string, distance: number): void {
    if (this.nodeSwipePath !== path) { return; }
    const width = this.nodeActionsWidth(path);
    const start = this.nodeActionsPath === path ? -width : 0;
    this.nodeSwipeOffset = Math.max(-width, Math.min(0, start + distance));
  }

  private endTaskEditorNodeSwipe(path: string, cancelled: boolean): void {
    if (this.nodeSwipePath !== path) { return; }
    const wasOpen = this.nodeActionsPath === path;
    const remainsOpen = cancelled ? wasOpen :
      this.nodeSwipeOffset <= -(wasOpen ? this.nodeActionsWidth(path) - NODE_SWIPE_OPEN_DISTANCE : NODE_SWIPE_OPEN_DISTANCE);
    this.getUIContext().animateTo({ duration: 160, curve: Curve.EaseOut }, (): void => {
      this.nodeActionsPath = remainsOpen ? path : '';
      this.nodeSwipePath = '';
      this.nodeSwipeOffset = 0;
    });
  }

  private openTaskEditorNodeRename(path: string): void {
    this.closeTaskEditorNodeActions();
    if (!this.finishNodeEdit()) { return; }
    const step = this.stepByPath(path);
    if (!step) { return; }
    this.nodeRenamePath = path;
    this.nodeRenameDraft = step.name || '';
    this.nodeRenameOpen = true;
  }

  private saveTaskEditorNodeRename(): void {
    const path = this.nodeRenamePath;
    const step = this.stepByPath(path);
    const name = this.nodeRenameDraft.trim();
    this.nodeRenameOpen = false;
    if (!step || name === (step.name || '')) { return; }
    step.name = name || undefined;
    this.markWorkflowChanged();
    if (this.selectedPath === path) { this.loadNodeDraft(path); }
  }

  private taskEditorDisplayStep(item: FlowRenderItem): WorkflowStep {
    const current = this.stepByPath(item.path) ?? item.step;
    if (this.selectedPath === item.path && this.nodeDraft.length > 0) {
      try { return ArkJSON.parse(this.nodeDraft) as WorkflowStep; }
      catch (error) { return current; }
    }
    return current;
  }

  private taskEditorNodeTitle(item: FlowRenderItem): string {
    const name = (this.taskEditorDisplayStep(item).name || '').trim();
    return name || this.taskEditorNodeType(item);
  }

  private taskEditorNodeType(item: FlowRenderItem): string {
    if (item.isPair) { return '截图并总结'; }
    return this.nodeLabel(this.taskEditorDisplayStep(item));
  }

  private taskEditorNodeSummary(item: FlowRenderItem): string {
    const step = this.taskEditorDisplayStep(item);
    if (step.type === 'gui_task' && step.action === 'gui_operation') {
      if (step.operation_mode === 'swipe') { return '固定滑动'; }
      if (step.operation_mode === 'wait') { return '等待'; }
      if (step.operation_mode === 'position') { return '定位首尾'; }
      return '按说明操作';
    }
    const type = this.taskEditorNodeType(item);
    const details = this.taskEditorNodeDetails(item);
    return this.taskEditorNodeTitle(item) === type ? details : (details ? type + ' · ' + details : type);
  }

  private taskEditorNodeDetails(item: FlowRenderItem): string {
    if (item.isPair && item.summary) {
      return this.summaryQuestion(item.summary);
    }
    const step = this.taskEditorDisplayStep(item);
    if (step.action === 'collection_open_app') {
      const packageName = step.package_name || '';
      return this.taskEditorAppLabels[packageName] || packageName || step.app_name || '选择目标应用';
    }
    if (step.action === 'collection_read_pages') {
      const pages = step.page_limit ?? 1;
      const direction = step.direction;
      const itemLimit = (step.item_limit ?? 0) > 0 ? ' · 最多 ' + String(step.item_limit) + ' 条' : '';
      const count = '最多 ' + String(pages) + ' 页' + itemLimit;
      if (direction === 'up' || direction === 'down') {
        return (direction === 'up' ? '向上翻页 · ' : '向下翻页 · ') + count;
      }
      return count;
    }
    return this.nodeSummary(step);
  }

  private taskEditorNodeIcon(item: FlowRenderItem): Resource {
    const step = this.taskEditorDisplayStep(item);
    if (item.isPair) { return $r('sys.symbol.camera_aperture'); }
    if (step.type === 'if') { return $r('sys.symbol.arrow_triangle_divide'); }
    if (step.type === 'loop') { return $r('sys.symbol.arrow_2_circlepath'); }
    if (step.type === 'tool') { return $r('sys.symbol.doc_text'); }
    switch (step.action) {
      case 'collection_open_app':
        return $r('sys.symbol.arrow_right_and_square');
      case 'gui_operation':
        if (step.operation_mode === 'swipe') { return $r('sys.symbol.arrow_up_and_down_square_portrait'); }
        if (step.operation_mode === 'wait') { return $r('sys.symbol.clock'); }
        if (step.operation_mode === 'position') { return $r('sys.symbol.arrow_bounce_right'); }
        return $r('sys.symbol.hand_tap');
      case 'click':
        return $r('sys.symbol.hand_tap');
      case 'collection_read_pages':
        return $r('sys.symbol.doc_plaintext');
      case 'collection_preview':
        return $r('sys.symbol.archivebox');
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
      return $r('sys.symbol.hand_tap');
    }
    return $r('sys.symbol.square_dashed');
  }

  private taskEditorCanDrag(path: string): boolean {
    return !this.flowStructureBusy && (this.canMoveStepAtPath(path, -1) || this.canMoveStepAtPath(path, 1));
  }

  private beginTaskEditorNodeDrag(path: string): void {
    const bounds = this.taskEditorNodeBounds.get(path);
    if (!this.taskEditorCanDrag(path) || !bounds || bounds.version !== this.flowGraphVersion) { return; }
    this.closeTaskEditorNodeActions();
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
    if (this.flowStructureBusy || path === targetPath || !this.finishNodeEdit()) { return; }
    const container = this.containerByPath(path);
    const source = this.pathIndex(path);
    const target = this.pathIndex(targetPath);
    if (!container || this.containerByPath(targetPath) !== container || source < 0 || target < 0 ||
      source >= container.length || target >= container.length) { return; }
    const expandedLoops = this.expandedLoopSteps();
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
    this.markWorkflowStructureChanged(expandedLoops);
  }

  private duplicateStepAtPath(path: string): void {
    if (this.flowStructureBusy) {
      return;
    }
    path = this.workflowGroupStartPath(path);
    if (!this.finishNodeEdit()) { return; }
    let container = this.containerByPath(path);
    let index = this.pathIndex(path);
    if (!container || index < 0 || index >= container.length) {
      return;
    }
    const expandedLoops = this.expandedLoopSteps();
    if (this.isShotSummaryPairAt(container, index)) {
      let shotCopy = ArkJSON.parse(ArkJSON.stringify(container[index])) as WorkflowStep;
      let summaryCopy = ArkJSON.parse(ArkJSON.stringify(container[index + 1])) as WorkflowStep;
      let shotId = this.nextStepId(container);
      let summaryId = shotId + 1;
      shotCopy.id = shotId;
      summaryCopy.id = summaryId;
      if (!summaryCopy.inputs) {
        summaryCopy.inputs = {};
      }
      summaryCopy.inputs.image = this.shotImageVariable(shotCopy);
      container.splice(index + 2, 0, shotCopy, summaryCopy);
      this.prepareStructureSelectionRestore(this.replaceLastPathIndex(path, index + 2));
      this.markWorkflowStructureChanged(expandedLoops);
      return;
    }
    let copy = ArkJSON.parse(ArkJSON.stringify(container[index])) as WorkflowStep;
    copy.id = this.nextStepId(container);
    container.splice(index + 1, 0, copy);
    this.prepareStructureSelectionRestore(this.replaceLastPathIndex(path, index + 1));
    this.markWorkflowStructureChanged(expandedLoops);
  }

  private pathIndex(path: string): number {
    let parts = this.parsePath(path);
    if (parts.length === 0) {
      return -1;
    }
    return parts[parts.length - 1].index;
  }

  private selectedStep(): WorkflowStep | null {
    return this.stepByPath(this.selectedPath);
  }

  private workflowNameText(): string {
    if (this.editorWorkflow.metadata && this.editorWorkflow.metadata.name) {
      return this.editorWorkflow.metadata.name;
    }
    return '';
  }

  private workflowDescriptionText(): string {
    if (this.editorWorkflow.metadata && this.editorWorkflow.metadata.description) {
      return this.editorWorkflow.metadata.description;
    }
    return '';
  }

  private loadWorkflowMetaDraft(): void {
    this.workflowNameDraft = this.workflowNameText();
    this.workflowDescriptionDraft = this.workflowDescriptionText();
  }

  private applyWorkflowMetaDraft(): void {
    const nameChanged = this.workflowNameDraft !== this.workflowNameText();
    const descriptionChanged = this.workflowDescriptionDraft !== this.workflowDescriptionText();
    if (!nameChanged && !descriptionChanged) { return; }
    if (!this.editorWorkflow.metadata) { this.editorWorkflow.metadata = {}; }
    if (nameChanged) { this.editorWorkflow.metadata.name = this.workflowNameDraft; }
    if (descriptionChanged) { this.editorWorkflow.metadata.description = this.workflowDescriptionDraft; }
  }

  private updateWorkflowDescription(value: string): void {
    this.workflowDescriptionDraft = value;
  }

  private conditionValueIsMeaningful(value: WorkflowJsonValue | undefined): boolean {
    if (value === undefined || value === null) {
      return false;
    }
    if (typeof value === 'string') {
      return value.trim().length > 0;
    }
    return true;
  }

  private conditionIsMeaningful(condition: WorkflowCondition | undefined): boolean {
    if (!condition) {
      return false;
    }
    return condition.type === 'natural_language' ||
      this.conditionValueIsMeaningful(condition.left) || this.conditionValueIsMeaningful(condition.right);
  }

  private loopUsesBreakCondition(step: WorkflowStep | null): boolean {
    if (!step || step.type !== 'loop' || !step.break_if) {
      return false;
    }
    if (this.conditionIsMeaningful(step.break_if)) {
      return true;
    }
    return step.max_times !== undefined && step.times === undefined;
  }

  private summaryQuestion(step: WorkflowStep): string {
    if (step.inputs && step.inputs.question) {
      return step.inputs.question;
    }
    return '请总结当前截图';
  }

  private nodeLabel(step: WorkflowStep): string {
    if (step.action === 'collection_open_app') { return '打开应用'; }
    if (step.action === 'collection_read_pages') { return '读取页面文字'; }
    if (step.action === 'collection_preview') { return '保存采集'; }
    if (step.type === 'gui_task' && step.action === 'gui_operation') {
      if (step.operation_mode === 'swipe') { return '滑动'; }
      if (step.operation_mode === 'wait') { return '等待'; }
      if (step.operation_mode === 'position') { return '定位页面'; }
      return '操作界面';
    }
    if (step.type === 'android_accessibility') {
      return '采集节点';
    }
    if (step.type === 'gui_task') {
      return '操作界面';
    }
    if (step.type === 'gui_action') {
      if (step.action === 'screenshot') {
        return '截图';
      }
      if (step.action === 'click') {
        return '点击';
      }
      if (step.action === 'input') {
        return '输入';
      }
      if (step.action === 'sleep') {
        return '等待';
      }
      if (step.action === 'keyevent') {
        return '按键';
      }
      if (step.action === 'swipe' || step.action === 'swipe_with_coords') {
        return '滑动';
      }
      return step.action || 'GUI 动作';
    }
    if (step.type === 'tool') {
      return 'Summary';
    }
    if (step.type === 'if') {
      return '条件分支';
    }
    if (step.type === 'loop') {
      return '循环';
    }
    return step.type;
  }

  private nodeSummary(step: WorkflowStep): string {
    if (step.action === 'collection_open_app') { return step.package_name || step.app_name || '选择应用'; }
    if (step.action === 'collection_preview') {
      return step.result_source === 'summaries' ? '将截图总结写入本机记录' : '将采集结果写入本机记录';
    }
    if (step.action === 'collection_read_pages') {
      return '最多 ' + String(step.page_limit ?? 1) + ' 页' + (step.item_limit ? ' · ' + String(step.item_limit) + ' 条' : '');
    }
    if (step.type === 'android_accessibility') {
      return '检查采集节点';
    }
    if (step.type === 'gui_task') {
      return step.task_description || '智能 GUI 操作';
    }
    if (step.type === 'gui_action') {
      if (step.action === 'screenshot') {
        return step.file_name || '截图并传给后续节点';
      }
      if (step.action === 'click') {
        return '坐标 ' + String(step.x || 0) + ', ' + String(step.y || 0);
      }
      if (step.action === 'input') {
        return step.text || '输入文本';
      }
      if (step.action === 'swipe_with_coords') {
        return String(step.start_x || 0) + ', ' + String(step.start_y || 0) + ' 到 ' +
          String(step.end_x || 0) + ', ' + String(step.end_y || 0);
      }
      if (step.action === 'swipe') {
        return '方向 ' + (step.direction || 'up');
      }
      if (step.action === 'keyevent') {
        return step.key || 'BACK';
      }
      if (step.action === 'sleep') {
        return String(step.seconds || 1) + ' 秒';
      }
      return step.action || '执行确定性设备动作';
    }
    if (step.type === 'tool') {
      if (step.inputs && step.inputs.question) {
        return step.inputs.question;
      }
      return step.tool_name || 'vlm_qa';
    }
    if (step.type === 'if') {
      return this.selectedConditionSummary(step.condition);
    }
    if (step.type === 'loop') {
      if (this.loopUsesBreakCondition(step)) {
        return '最多 ' + String(step.max_times || 0) + ' 次 · ' + this.selectedConditionSummary(step.break_if);
      }
      return '重复 ' + String(step.times || 0) + ' 次';
    }
    return '';
  }

  private selectedConditionSummary(condition: WorkflowCondition | string | boolean | undefined): string {
    if (condition === undefined || condition === null) {
      return '条件未设置';
    }
    if (typeof condition === 'string' || typeof condition === 'boolean') {
      return '使用已有条件';
    }
    return condition.type === 'natural_language' ? condition.text?.trim() || '条件未设置' : '使用已有条件';
  }

  private nodeColor(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task') {
      return '#276EF1';
    }
    if (step.type === 'tool' || (step.type === 'gui_action' && step.action === 'screenshot')) {
      return '#148F73';
    }
    if (step.type === 'loop') { return '#7C4DFF'; }
    if (step.type === 'if') { return '#007579'; }
    return '#C76800';
  }

  private nodeBackground(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task') {
      return '#EAF2FF';
    }
    if (step.type === 'tool' || (step.type === 'gui_action' && step.action === 'screenshot')) {
      return '#EAF8F3';
    }
    if (step.type === 'loop') { return '#F0EAFF'; }
    if (step.type === 'if') { return '#E9F7FA'; }
    return '#FFF3E2';
  }

  @Builder FieldLabel(text: string) {
    Text(text)
      .fontSize(11)
      .fontColor(AppTheme.text('#6F7584'))
      .width('100%')
      .margin({ bottom: 6 })
  }

  @Builder FieldLabelTop(text: string) {
    Text(text)
      .fontSize(11)
      .fontColor(AppTheme.text('#6F7584'))
      .width('100%')
      .margin({ top: 10, bottom: 6 })
  }

  @Builder WorkflowMetaPanel() {
    Column() {
      Row() {
        Text('工作流信息')
          .fontSize(15)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
          .layoutWeight(1)
        Text(String(this.editorWorkflow.steps.length) + ' 个主节点')
          .fontSize(11)
          .fontColor(AppTheme.text('#276EF1'))
          .padding({ left: 8, right: 8, top: 4, bottom: 4 })
          .backgroundColor(AppTheme.background('#EAF2FF'))
          .borderRadius(8)
      }
      .width('100%')
      Column() {
        this.FieldLabel('任务名称')
        TextInput({ placeholder: '展示给用户的任务名', text: this.workflowDescriptionDraft })
          .fontColor($r('app.color.ui_text_primary'))
          .placeholderColor($r('app.color.ui_text_placeholder'))
          .caretColor($r('app.color.ui_accent_blue'))
          .height(38)
          .fontSize(12)
          .backgroundColor(AppTheme.inputBackground())
          .borderRadius(8)
          .padding({ left: 10, right: 10 })
          .onChange((val: string) => { this.updateWorkflowDescription(val); })
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .margin({ top: 12 })
      this.WorkflowSceneSelector()
      this.FieldLabelTop('上下文变量')
      TextArea({ placeholder: '{"contact_name":"小赵"}', text: this.editorContextText })
        .fontColor($r('app.color.ui_text_primary'))
        .placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue'))
        .width('100%')
        .height(46)
        .fontSize(11)
        .fontFamily('monospace')
        .backgroundColor(AppTheme.inputBackground())
        .borderRadius(8)
        .padding({ left: 10, right: 10, top: 7, bottom: 7 })
        .onChange((val: string) => { this.editorContextText = val; })
    }
    .width('100%')
    .padding(14)
    .backgroundColor(AppTheme.background(Color.White))
    .borderRadius(14)
    .border({ width: 1, color: AppTheme.border('#E3E8F1') })
  }

  @Builder WorkflowSceneSelector() {
    Column() {
      this.FieldLabelTop('分类')
      Flex({ wrap: FlexWrap.Wrap }) {
        ForEach(workflowSceneConfigs(), (scene: WorkflowSceneConfig) => {
          Text(scene.label)
            .fontSize(11)
            .fontWeight(this.editorSceneId === scene.sceneId ? FontWeight.Bold : FontWeight.Regular)
            .fontColor(AppTheme.text(this.editorSceneId === scene.sceneId ? Color.White : scene.color))
            .height(30)
            .padding({ left: 12, right: 12 })
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background(this.editorSceneId === scene.sceneId ? scene.color : '#F8F9FE'))
            .borderRadius(8)
            .margin({ right: 8, bottom: 8 })
            .onClick(() => { this.editorSceneId = scene.sceneId; })
        }, (scene: WorkflowSceneConfig) => scene.tabId)
      }
      .width('100%')
    }
    .width('100%')
  }

  private openTaskEditorPalette(parentPath: string = '', branch: string = ROOT_BRANCH): void {
    if (this.flowStructureBusy || this.editorSaving || this.taskEditorDragPath.length > 0) { return; }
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
    if (!this.finishNodeEdit()) { return; }
    const root = this.editorWorkflow.steps;
    this.insertTemplateIntoContainer(root, root.length, templateKey, this.makePath('', ROOT_BRANCH, root.length));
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

  private treeBranchAccent(branch: string): Resource {
    if (branch === CHILD_BRANCH_THEN) { return $r('app.color.ui_accent_green'); }
    if (branch === CHILD_BRANCH_ELSE) { return $r('app.color.ui_accent_orange'); }
    return $r('app.color.ui_accent_purple');
  }

  private treeItemIndent(depth: number): number {
    return depth <= 2 ? 13 : depth === 3 ? 9 : 7;
  }

  private treeParentInset(depth: number): number {
    if (depth === 0) { return 18; }
    if (depth === 1) { return 15; }
    return depth === 2 ? 9 : 3;
  }

  private isTaskEditorTree(item: FlowRenderItem, depth: number): boolean {
    return depth > 0 || item.step.type === 'loop' || item.step.type === 'if';
  }

  @Builder FlowStepList(items: FlowRenderItem[], branch: string, depth: number) {
    ForEach(items, (item: FlowRenderItem, index: number) => {
      if (depth === 0) {
        this.TaskEditorNode(item, depth)
      } else {
        TaskEditorTreeItem({
          indent: this.treeItemIndent(depth),
          continuesBelow: index < items.length - 1,
          trunkColor: this.treeBranchAccent(branch),
          accentColor: this.treeBranchAccent(branch),
          contentBuilder: (): void => { this.TaskEditorNode(item, depth); }
        }).zIndex(this.taskEditorDragPath === item.path ? 2 : 0)
      }
    }, (item: FlowRenderItem) => item.key)
  }

  @Builder TaskEditorNodeHeader(item: FlowRenderItem, depth: number) {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 8 }) {
        Stack() {
          SymbolGlyph(this.taskEditorNodeIcon(item)).fontSize(17)
            .fontColor([AppTheme.text(this.nodeColor(item.step, item.path))])
        }
        .width(this.isTaskEditorTree(item, depth) ? 28 : 32)
        .height(this.isTaskEditorTree(item, depth) ? 28 : 32).flexShrink(0).borderRadius(8)
        .backgroundColor(AppTheme.background(this.nodeBackground(item.step, item.path)))
        Column({ space: 3 }) {
          Text(this.taskEditorNodeTitle(item)).fontSize(15).fontWeight(FontWeight.Medium)
            .fontColor($r('app.color.ui_text_primary')).width('100%')
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.taskEditorNodeSummary(item).length > 0) {
            Text(this.taskEditorNodeSummary(item)).fontSize(12).fontColor($r('app.color.ui_text_secondary'))
              .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        SymbolGlyph(this.selectedPath === item.path ? $r('sys.symbol.chevron_down') : $r('sys.symbol.chevron_right'))
          .fontSize(13).fontColor([$r('app.color.ui_text_secondary')]).flexShrink(0)
      }.width('100%')
    }
    .width('100%').constraintSize({ minHeight: 56 })
    .padding({ left: this.isTaskEditorTree(item, depth) ? 7 : 11, right: 11, top: 8, bottom: 8 })
    .backgroundColor(depth > 0 && this.selectedPath === item.path ?
      $r('app.color.ui_soft_blue') : $r('app.color.ui_surface'))
    .borderRadius(0)
    .translate({ x: this.taskEditorNodeHeaderOffset(item.path) })
    .accessibilityText(this.taskEditorNodeTitle(item) + (this.selectedPath === item.path ? '，收起设置' : '，展开设置') +
      '，左滑显示节点操作' + (this.taskEditorCanDrag(item.path) ? '，长按并拖动可调整顺序' : ''))
    .onClick((): void => { this.toggleTaskEditorNode(item.path); })
    .priorityGesture(GestureGroup(GestureMode.Exclusive,
      PanGesture({ direction: PanDirection.Horizontal, distance: 9 })
        .onActionStart((event: GestureEvent): void => {
          this.startTaskEditorNodeSwipe(item.path);
          this.updateTaskEditorNodeSwipe(item.path, event.offsetX);
        })
        .onActionUpdate((event: GestureEvent): void => { this.updateTaskEditorNodeSwipe(item.path, event.offsetX); })
        .onActionEnd((): void => { this.endTaskEditorNodeSwipe(item.path, false); })
        .onActionCancel((): void => { this.endTaskEditorNodeSwipe(item.path, true); }),
      GestureGroup(GestureMode.Sequence,
        LongPressGesture({ duration: 350, repeat: false }).onAction((): void => {
          this.beginTaskEditorNodeDrag(item.path);
        }),
        PanGesture({ direction: PanDirection.Vertical, distance: 3 })
          .onActionStart((event: GestureEvent): void => { this.updateTaskEditorNodeDrag(item.path, event.offsetY); })
          .onActionUpdate((event: GestureEvent): void => { this.updateTaskEditorNodeDrag(item.path, event.offsetY); })
          .onActionEnd((): void => { this.finishTaskEditorNodeDrag(item.path); })
      ).onCancel((): void => {
        if (this.taskEditorDragPath === item.path) { this.cancelTaskEditorNodeDrag(); }
      })
    ))
  }

  @Builder private NodeSwipeActions(path: string) {
    Row() {
      Button('重命名', { type: ButtonType.Normal }).width(NODE_SWIPE_ACTION_WIDTH - 6).height(44).padding(0)
        .margin({ left: 3, right: 3 }).borderRadius(8)
        .fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_on_fill'))
        .backgroundColor($r('app.color.ui_fill_blue'))
        .onClick((): void => { this.openTaskEditorNodeRename(path); })
      if (this.canDeleteStepAtPath(path)) {
        Button('删除', { type: ButtonType.Normal }).width(NODE_SWIPE_ACTION_WIDTH - 6).height(44).padding(0)
          .margin({ left: 3, right: 3 }).borderRadius(8)
          .fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_on_fill'))
          .backgroundColor($r('app.color.ui_fill_red')).accessibilityText('删除节点')
          .onClick((): void => {
            this.closeTaskEditorNodeActions();
            this.deleteStepAtPath(path);
          })
      }
    }
    .opacity(this.nodeActionsPath === path || this.nodeSwipePath === path ? 1 : 0)
    .hitTestBehavior(this.nodeActionsPath === path ? HitTestMode.Default : HitTestMode.None)
    .accessibilityLevel(this.nodeActionsPath === path ? 'auto' : 'no-hide-descendants')
  }

  @Builder private TaskEditorSwipeableHeader(item: FlowRenderItem, depth: number) {
    Stack({ alignContent: Alignment.End }) {
      this.NodeSwipeActions(item.path)
      this.TaskEditorNodeHeader(item, depth)
    }
    .width('100%')
    .borderRadius(depth === 0 ? 12 : 8)
    .clip(true)
  }

  @Builder TaskEditorNode(item: FlowRenderItem, depth: number) {
    Column() {
      Row().width('100%').height(2).borderRadius(1).margin({ bottom: 3 })
        .backgroundColor(this.taskEditorDragTargetPath === item.path &&
          this.pathIndex(item.path) < this.pathIndex(this.taskEditorDragPath) ? $r('app.color.ui_accent_blue') : Color.Transparent)
      Column() {
        this.TaskEditorSwipeableHeader(item, depth)
        if (this.selectedPath === item.path) {
          Column({ space: 8 }) {
            Divider().color($r('app.color.ui_border'))
            this.InlineNodeEditor()
          }.width('100%').padding({ left: depth > 1 ? 7 : 10, right: depth > 1 ? 7 : 10, bottom: 12 })
        }
        if (item.step.type === 'loop') {
          this.LoopTree(item, depth + 1)
        }
        if (item.step.type === 'if') {
          Column() {
            this.ConditionalTreeBranch(item.path, '满足条件', CHILD_BRANCH_THEN, item.step.then_steps || [], depth + 1,
              $r('sys.symbol.checkmark'), $r('app.color.ui_soft_green'))
            this.ConditionalTreeBranch(item.path, '否则执行', CHILD_BRANCH_ELSE, item.step.else_steps || [], depth + 1,
              $r('sys.symbol.arrow_bounce_right'), $r('app.color.ui_soft_orange'))
          }
          .width('100%').padding({ left: this.treeParentInset(depth), bottom: 6 })
        }
      }
      .width('100%').borderRadius(depth === 0 ? 13 : 8)
      .backgroundColor(depth === 0 || this.taskEditorDragPath === item.path ?
        $r('app.color.ui_surface') : Color.Transparent)
      .borderWidth(depth === 0 ? 1 : 0)
      .borderColor(this.selectedPath === item.path || this.taskEditorDragPath === item.path ?
        $r('app.color.ui_accent_blue') : $r('app.color.ui_border'))
      .translate({ y: this.taskEditorDragPath === item.path ? this.taskEditorDragPreviewOffset : 0 })
      .opacity(this.taskEditorDragPath === item.path ? 0.94 : 1)
      Row().width('100%').height(2).borderRadius(1).margin({ top: 3 })
        .backgroundColor(this.taskEditorDragTargetPath === item.path &&
          this.pathIndex(item.path) > this.pathIndex(this.taskEditorDragPath) ? $r('app.color.ui_accent_blue') : Color.Transparent)
    }
    .width('100%').zIndex(this.taskEditorDragPath === item.path ? 2 : 0)
    .onAreaChange((_previous: Area, current: Area): void => { this.measureTaskEditorNode(item.path, current); })
  }

  @Builder private TreeBranchHeading(parentPath: string, label: string, branch: string, icon: Resource,
    accent: Resource, background: ResourceColor) {
    Row({ space: 4 }) {
      if (branch === CHILD_BRANCH_STEPS) {
        Button({ type: ButtonType.Normal }) {
          Row({ space: 6 }) {
            SymbolGlyph(this.expandedLoopPaths.includes(parentPath) ? $r('sys.symbol.chevron_down') : icon)
              .fontSize(13).fontColor([accent]).flexShrink(0)
            Text(label).fontSize(12).fontWeight(FontWeight.Bold).fontColor(accent).maxLines(1)
          }.width('100%')
        }
        .layoutWeight(1).height(38).padding({ left: 6, right: 7 }).backgroundColor(Color.Transparent)
        .accessibilityText((this.expandedLoopPaths.includes(parentPath) ? '收起' : '展开') + label)
        .onClick((): void => { this.toggleLoopBody(parentPath); })
      } else {
        Row() {
          Row({ space: 5 }) {
            SymbolGlyph(icon).fontSize(13).fontColor([accent]).flexShrink(0)
            Text(label).fontSize(12).fontWeight(FontWeight.Bold).fontColor(accent).maxLines(1)
          }.height(25).padding({ left: 6, right: 7 }).backgroundColor(background).borderRadius(6)
        }.layoutWeight(1)
      }
      Button('＋ 添加', { type: ButtonType.Normal }).height(38).padding({ left: 5, right: 5 })
        .fontSize(12).fontColor(accent).backgroundColor(Color.Transparent).flexShrink(0)
        .accessibilityText('在' + label + '中添加节点')
        .onClick((): void => { this.openTaskEditorPalette(parentPath, branch); })
    }
    .width('100%').padding({ right: 6 })
  }

  @Builder private EmptyTreeBranch(depth: number) {
    Text('暂无节点').fontSize(12).fontColor($r('app.color.ui_text_muted')).width('100%')
      .padding({ left: this.treeItemIndent(depth) + 7, bottom: 12 })
  }

  @Builder private LoopTree(item: FlowRenderItem, depth: number) {
    Column() {
      TaskEditorTreeItem({
        indent: this.treeItemIndent(depth),
        anchorY: 19,
        continuesBelow: this.expandedLoopPaths.includes(item.path) && (item.step.steps?.length ?? 0) > 0,
        showJunction: false,
        trunkColor: this.treeBranchAccent(CHILD_BRANCH_STEPS),
        contentBuilder: (): void => {
          this.TreeBranchHeading(item.path, '循环体', CHILD_BRANCH_STEPS, $r('sys.symbol.chevron_right'),
            this.treeBranchAccent(CHILD_BRANCH_STEPS), Color.Transparent);
        }
      })
      if (this.expandedLoopPaths.includes(item.path)) {
        if (item.step.steps && item.step.steps.length > 0) {
          this.FlowStepList(this.visibleFlowItems(item.step.steps, item.path, CHILD_BRANCH_STEPS), CHILD_BRANCH_STEPS, depth)
        } else {
          this.EmptyTreeBranch(depth)
        }
      }
    }.width('100%').padding({ left: this.treeParentInset(depth - 1), bottom: 6 })
  }

  @Builder private ConditionalTreeBranch(parentPath: string, label: string, branch: string,
    steps: WorkflowStep[], depth: number, icon: Resource, background: Resource) {
    TaskEditorTreeItem({
      indent: this.treeItemIndent(depth),
      anchorY: 19,
      continuesBelow: branch === CHILD_BRANCH_THEN,
      trunkColor: $r('app.color.ui_accent_cyan'),
      accentColor: this.treeBranchAccent(branch),
      contentBuilder: (): void => {
        this.ConditionalTreeBranchContents(parentPath, label, branch, steps, depth, icon, background);
      }
    })
  }

  @Builder private ConditionalTreeBranchContents(parentPath: string, label: string, branch: string,
    steps: WorkflowStep[], depth: number, icon: Resource, background: Resource) {
    this.TreeBranchHeading(parentPath, label, branch, icon, this.treeBranchAccent(branch), background)
    if (steps.length > 0) {
      Column() {
        this.FlowStepList(this.visibleFlowItems(steps, parentPath, branch), branch, depth)
      }.width('100%').padding({ left: 4 })
    } else {
      this.EmptyTreeBranch(depth)
    }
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
      this.FlowStepList(this.visibleFlowItems(this.flowDisplaySteps(), '', ROOT_BRANCH), ROOT_BRANCH, 0)
    }
  }

  @Builder InlineNodeEditor() {
    Column() {
      if (this.selectedPath.length > 0 && this.selectedStep()) {
        if (this.formsReady) {
          if (this.summaryDraft) { this.FieldLabelTop('截图') }
          if (WorkflowFormCatalog.fieldsFor(this.selectedStep()!.type).length > 0) {
            WorkflowNodeForm({
              bindingKey: String(this.formSession) + '/node',
              schemaType: this.selectedStep()!.type,
              nodeJson: this.nodeDraft,
              conditionChoices: workflowConditionChoices(this.editorWorkflow.steps, this.selectedPath,
                (step: WorkflowStep): string => this.nodeLabel(step)),
              availableTaskInputs: workflowTaskInputs(this.editorWorkflow),
              reservedTaskInputKeys: this.editorWorkflow.context ? Object.keys(this.editorWorkflow.context) : [],
              protectedTaskInputKeys: this.taskInputsUsedByOtherNodes(),
              onNodeChange: (json: string): void => { this.nodeDraft = json; },
              onValidityChange: (message: string): void => { this.nodeFormError = message; }
            })
          } else {
            Text('此节点的配置可在 JSON 模式中编辑。').fontSize(12)
          }
          if (this.summaryDraft) {
            this.FieldLabelTop('截图摘要')
            WorkflowNodeForm({
              bindingKey: String(this.formSession) + '/summary',
              schemaType: 'tool',
              nodeJson: this.summaryDraft,
              onNodeChange: (json: string): void => { this.summaryDraft = json; },
              onValidityChange: (message: string): void => { this.summaryFormError = message; }
            })
          }
        } else if (this.formLoadError) {
          Text(this.formLoadError).fontSize(12).fontColor($r('app.color.ui_accent_red'))
          Button('重新读取').onClick(() => { this.loadFormDefinitions(); })
        } else {
          Text('正在读取节点配置…').fontSize(12)
        }
      }
    }
    .width('100%')
  }

  @Builder GraphEditorPanel() {
    Column({ space: 9 }) {
      Row({ space: 8 }) {
        Text('流程节点').fontSize(15).fontWeight(FontWeight.Bold)
          .fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
        if (this.flowDisplaySteps().length > 0) {
          Text('左滑管理 · 长按排序').fontSize(11).fontColor($r('app.color.ui_text_secondary'))
        }
      }.width('100%')
      this.FlowCanvas()
      Button('＋ 添加节点', { type: ButtonType.Normal })
        .width('100%').height(44).fontSize(14).fontWeight(FontWeight.Medium).borderRadius(12)
        .backgroundColor($r('app.color.ui_surface_soft')).fontColor($r('app.color.ui_accent_blue'))
        .border({ width: 1, color: $r('app.color.ui_border'), style: BorderStyle.Dashed })
        .enabled(!this.flowStructureBusy && !this.editorSaving && this.taskEditorDragPath.length === 0)
        .onClick((): void => { this.openTaskEditorPalette(); })
        .bindContentCover($$this.editorPaletteOpen, this.EditorPaletteDialog(), {
          modalTransition: ModalTransition.NONE, enableSafeArea: true
        })
    }.width('100%')
    .bindContentCover($$this.nodeRenameOpen, this.TaskEditorNodeRenameDialog(), {
      modalTransition: ModalTransition.NONE, enableSafeArea: true
    })
  }

  @Builder private TaskEditorNodeRenameContents() {
    Column({ space: 12 }) {
      TextInput({ placeholder: '留空使用默认名称', text: this.nodeRenameDraft })
        .width('100%').height(46).borderRadius(12)
        .fontSize(15).fontColor($r('app.color.ui_text_primary'))
        .placeholderColor($r('app.color.ui_text_placeholder'))
        .backgroundColor($r('app.color.ui_surface_muted'))
        .enterKeyType(EnterKeyType.Done).accessibilityText('节点名称')
        .onChange((value: string): void => { this.nodeRenameDraft = value; })
        .onSubmit((): void => { this.saveTaskEditorNodeRename(); })
      Button('保存', { type: ButtonType.Capsule }).width('100%').height(44).fontSize(14)
        .backgroundColor($r('app.color.ui_accent_blue')).fontColor($r('app.color.ui_text_on_fill'))
        .onClick((): void => { this.saveTaskEditorNodeRename(); })
    }.width('100%')
  }

  @Builder private TaskEditorNodeRenameDialog() {
    TaskSettingsDialog({
      title: '重命名节点',
      onClose: (): void => { this.nodeRenameOpen = false; },
      contentBuilder: (): void => { this.TaskEditorNodeRenameContents(); }
    })
  }

  @Builder JsonEditorPanel() {
    Column() {
      TextArea({ placeholder: '请输入 workflow JSON', text: this.editorText })
        .fontColor($r('app.color.ui_text_primary'))
        .placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue'))
        .width('100%')
        .height(360)
        .fontSize(12)
        .fontFamily('monospace')
        .backgroundColor(AppTheme.inputBackground())
        .borderRadius(12)
        .padding(12)
        .onChange((val: string) => { this.editorText = val; })
    }
    .width('100%')
    .padding(14)
    .backgroundColor(AppTheme.background(Color.White))
    .borderRadius(14)
    .border({ width: 1, color: AppTheme.border('#E3E8F1') })
  }

  @Builder EditorPanel() {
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
          .enabled(!this.editorSaving && this.taskEditorDragPath.length === 0)
          .onClick((): void => { this.editorInfoOpen = true; })
          .bindContentCover($$this.editorInfoOpen, this.EditorInfoDialog(), {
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
        .enabled(!this.flowStructureBusy && !this.editorSaving && this.taskEditorDragPath.length === 0)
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
  }

  @Builder TaskHomeSceneTab(label: string, sceneId: number) {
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

  @Builder private TaskHomeInfoInputs(task: WorkflowTask | null) {
    if (task && this.taskInputs(task).length > 0) {
      Column({ space: 10 }) {
        Text('任务输入').fontSize(14).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_text_primary')).width('100%')
        ForEach(this.taskInputs(task), (input: WorkflowTaskInput) => {
          this.TaskInputField(task, input)
        }, (input: WorkflowTaskInput): string => input.key)
      }.width('100%')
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
      this.TaskHomeInfoInputs(this.findTask(this.taskHomeInfoTaskId))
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

  @Builder private ScrollableTaskHomeInfo() {
    Scroll() {
      this.TaskHomeInfoContents()
    }.width('100%').constraintSize({ maxHeight: '68%' }).scrollBar(BarState.Auto)
  }

  @Builder private TaskHomeInfoDialog() {
    TaskSettingsDialog({
      title: '任务信息',
      onClose: (): void => { this.taskHomeInfoOpen = false; },
      contentBuilder: (): void => { this.ScrollableTaskHomeInfo(); }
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

  @Builder TaskInputField(task: WorkflowTask, input: WorkflowTaskInput) {
    Column({ space: 8 }) {
      Text(input.label + (input.required === true ? ' · 必填' : ''))
        .fontSize(13).fontColor($r('app.color.ui_text_secondary')).width('100%')
      TextInput({ placeholder: '请输入' + input.label, text: this.taskInputDraft(task, input) })
        .maxLength(workflowTaskInputLimit(input))
        .accessibilityText(input.label)
        .placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue'))
        .width('100%')
        .height(44)
        .fontSize(15)
        .fontColor($r('app.color.ui_text_primary'))
        .backgroundColor($r('app.color.ui_surface_soft'))
        .borderRadius(12)
        .padding({ left: 12, right: 12 })
        .enabled(!this.isTaskExecutionBusy())
        .onFocus((): void => { this.editingTaskInputId = task.id; this.clearTaskContextSaveTimer(task.id); })
        .onBlur((): void => {
          if (this.editingTaskInputId === task.id) { this.editingTaskInputId = ''; }
          this.clearTaskContextSaveTimer(task.id);
          this.persistTaskContextDraft(task.id);
        })
        .onChange((val: string) => { this.syncTaskContextDraft(task, input, val); })
    }
    .width('100%')
  }

  @Builder PageHeader() {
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
    .bindContentCover($$this.taskHomeInfoOpen, this.TaskHomeInfoDialog(), {
      modalTransition: ModalTransition.NONE, enableSafeArea: true
    })
  }

  @Builder PageContent() {
    Scroll(this.pageScroller) {
      Column() {
        if (this.editorOpen) {
          this.EditorPanel()
          Blank().height(TASK_EDITOR_BOTTOM_INSET + 12)
        } else {
          Row() {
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
          this.TaskExecutionList()
          Blank().height(110)
        }
      }
      .width('100%')
      .padding({ top: APP_HEADER_CONTENT_GAP })
    }
    .width('100%').height('100%')
    .backgroundColor(AppTheme.background('#F4F7FB'))
    .clip(false)
    .align(Alignment.Top)
    .enableScrollInteraction(this.taskEditorDragPath.length === 0)
    .onAreaChange((_oldArea: Area, area: Area): void => { this.measureTaskEditorViewport(area); })
  }

  build() {
    FrostedPage({
      pageBackgroundColor: '#F4F7FB',
      hideHeader: this.editorOpen,
      scrollers: [this.pageScroller],
      headerBuilder: (): void => { this.PageHeader(); },
      contentBuilder: (): void => { this.TaskPageViewport(); }
    })
  }
}
