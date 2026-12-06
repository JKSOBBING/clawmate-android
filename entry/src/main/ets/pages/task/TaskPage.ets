import Bridge from '@arkui-x.bridge';
import { AUTO_SYNC_AFTER_BATCH_TASKS } from '../../config/TaskExecutionConfig';
import { TaskSettingsDialog } from '../../components/TaskSettingsDialog';
import { WorkflowNodeForm } from '../../components/WorkflowNodeForm';
import { WorkflowFormCatalog } from '../../utils/WorkflowFormCatalog';
import { SettingsStore } from '../../platform/SettingsStore';
import { taskServiceLabel, taskStatusLabel } from '../../platform/TaskServices';
import { AppTheme } from '../../utils/AppTheme';
import { FrostedPage } from '../../components/FrostedPage';
import { common } from '@kit.AbilityKit';
import { JSON as ArkJSON } from '@kit.ArkTS';
import { promptAction, router } from '@kit.ArkUI';
import { APP_HEADER_CONTENT_GAP, APP_HEADER_HEIGHT, AppHeader } from '../../components/AppHeader';
import { TaskAppIcon } from '../../components/TaskAppIcon';
import { taskTargetPackage } from '../../platform/TaskTargetApp';
import { AiGeneratedBadge } from '../../components/AiGeneratedBadge';
import { MarkdownView } from '../../components/MarkdownView';
import { WorkflowStorage, SystemResourceManagerReader } from '../../utils/WorkflowStorage';
import { WorkflowFileManager } from '../../components/WorkflowFileManager';
import { showToastSafely } from '../../utils/PromptSafe';
import {
  WorkflowCondition,
  WorkflowDefinition,
  WorkflowJsonMap,
  WorkflowJsonValue,
  WorkflowManagedFile,
  WorkflowStep,
  WorkflowTask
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
  shortLabel: string;
  group: string;
  accentColor: string;
  backgroundColor: string;
}

interface StepPathPart {
  branch: string;
  index: number;
}

interface FlowRenderItem {
  key: string;
  path: string;
  step: WorkflowStep;
  summary?: WorkflowStep;
  isPair: boolean;
}

const NODE_TEMPLATES: WorkflowNodeTemplate[] = [
  { key: 'open_app', label: '打开应用', shortLabel: '打开', group: '操作应用', accentColor: '#276EF1', backgroundColor: '#EAF2FF' },
  { key: 'gui_task', label: '操作界面', shortLabel: '操作', group: '操作应用', accentColor: '#276EF1', backgroundColor: '#EAF2FF' },
  { key: 'collection_read_pages', label: '读取页面文字', shortLabel: '读取', group: '采集与保存', accentColor: '#148F73', backgroundColor: '#EAF8F3' },
  { key: 'shot_summary', label: '截图并总结', shortLabel: '截图', group: '采集与保存', accentColor: '#148F73', backgroundColor: '#EAF8F3' },
  { key: 'collection_preview', label: '保存采集', shortLabel: '保存', group: '采集与保存', accentColor: '#148F73', backgroundColor: '#EAF8F3' },
  { key: 'if', label: '条件分支', shortLabel: '条件', group: '流程控制', accentColor: '#7C4DFF', backgroundColor: '#F0EAFF' },
  { key: 'for_loop', label: '循环', shortLabel: '循环', group: '流程控制', accentColor: '#7C4DFF', backgroundColor: '#F0EAFF' }
];

const ROOT_BRANCH = 'root';
const CHILD_BRANCH_STEPS = 'steps';
const CHILD_BRANCH_THEN = 'then';
const CHILD_BRANCH_ELSE = 'else';
const CARD_CONTEXT_SAVE_DELAY_MS = 350;
const ALL_TASK_SCENES = -1;

// 自定义任务页从 App 沙箱中的 workflow JSON 加载任务配置。
// 新增的图编辑器只改变前端展示和编辑方式，保存结果仍然是一份可执行的 workflow JSON。
@Component
export struct TaskPage {
  @StorageProp('androidWorkflowBackRequested') @Watch('handleAndroidBack') private androidBackRequest: number = 0;
  private pageScroller: Scroller = new Scroller();
  private handleAndroidBack(): void { if (this.active && this.configViewOpen) { this.closeConfigView(); } }
  private requestCloseEditor(): void {
    promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD,  title: '放弃当前编辑？', message: '未保存的修改将丢失。', buttons: [
      { text: '继续编辑', color: $r('app.color.ui_text_secondary') }, { text: '放弃修改', color: $r('app.color.ui_accent_red') }
    ] }).then((result: promptAction.ShowDialogSuccessResponse): void => { if (result.index === 1) { this.editorOpen = false; } }).catch(() => {});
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
  onSyncCollectedTasks: () => Promise<void> = async (): Promise<void> => {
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
  @State editorOpen: boolean = false;
  @State private editorSaving: boolean = false;
  @State editorText: string = '';
  @State editorMode: string = 'graph';
  @State editingTaskId: string = '';
  @State editorSceneId: number = 0;
  @State editorWorkflow: WorkflowDefinition = { steps: [] };
  @State selectedPath: string = '';
  @State flowGraphVersion: number = 0;
  @State flowCanvasMounted: boolean = true;
  @State flowRenderSteps: WorkflowStep[] = [];
  @State flowStructureBusy: boolean = false;
  @State editorContextText: string = '{}';
  @State cardContextDrafts: Record<string, string> = {};
  @State cardContextRenderVersion: number = 0;
  @State workflowNameDraft: string = '';
  @State workflowDescriptionDraft: string = '';
  @State private formsReady: boolean = false;
  @State private graphViewportWidth: number = 0;
  @State private formLoadError: string = '';
  @State private formSession: number = 0;
  @State private nodeDraft: string = '';
  @State private summaryDraft: string = '';
  private nodeFormError: string = '';
  private summaryFormError: string = '';
  @State runningTaskId: string = '';
  @State private preparingTaskId: string = '';
  @Link @Watch('onConfigViewChanged') configViewOpen: boolean;
  @State private focusedConfigTaskId: string = '';
  @State batchRunning: boolean = false;
  @State private batchSyncing: boolean = false;
  @State private batchSyncFailed: boolean = false;
  @StorageLink('androidCollectedResultsReady') private androidCollectedResultsReady: boolean = false;
  @State private batchStopRequested: boolean = false;
  @State batchRunStatusText: string = '';
  @State private fileStatsRevision: number = 0;
  @State fileViewerCategory: string = '';
  @State fileViewerOpen: boolean = false;
  @State fileViewerTitle: string = '';
  @State fileViewerFiles: WorkflowManagedFile[] = [];
  @State fileViewerSelectedName: string = '';
  @State fileViewerText: string = '';
  @State fileViewerPreviewMode: boolean = false;

  private filesDir: string = '';
  private pendingStructureSelectionPath: string = '';
  private pendingTemplateInsertKeys: string[] = [];
  private editingContactId: string = '';
  private cardContextSaveTimerIds: Record<string, number> = {};
  private pendingConfigTaskId: string = '';
  private configScrollTimerId: number = -1;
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
      showToastSafely('手机控制配置读取失败，请到“我的 > 手机控制”检查：' + (e as Error).message, 2200);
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
    this.taskAppsMounted = false;
    this.taskAppsCheckGeneration++;
    this.batchCancellation?.cancel();
    if (this.reminderStartTimerId >= 0) { clearTimeout(this.reminderStartTimerId); this.reminderStartTimerId = -1; }
    this.cancelConfigTaskScroll();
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
    this.invalidateFileStats();
  }

  private refreshCardContextInputs(): void {
    this.cardContextRenderVersion = this.cardContextRenderVersion + 1;
  }

  private invalidateFileStats(): void {
    this.fileStatsRevision++;
  }

  private openFileViewer(category: string): void {
    this.fileViewerCategory = category;
    try {
      router.pushUrl({
        url: 'pages/task/WorkflowFileViewer',
        params: { category: category }
      });
    } catch (e) {
      let err = e as Error;
      showToastSafely('打开文件管理失败：' + err.message, 1800);
    }
  }

  private deleteFileCategory(category: string): void {
    if (category === 'config') {
      this.deleteWorkflowConfigs();
      return;
    }
    if (category === 'daily') {
      this.deleteDailyLogs();
      return;
    }
    if (category === 'run') {
      this.deleteRunFiles();
    }
  }

  private sceneTasks(): WorkflowTask[] {
    return this.tasksForScene(this.taskScene);
  }

  private taskHomeTasks(): WorkflowTask[] {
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

  private taskContextMap(task: WorkflowTask): WorkflowJsonMap | null {
    try {
      let workflow = WorkflowStorage.validateWorkflowJson(task.workflowJson, false);
      if (!workflow.context) {
        return null;
      }
      if (Object.keys(workflow.context).length === 0) {
        return null;
      }
      return workflow.context;
    } catch (e) {
      return null;
    }
  }

  private taskHasContext(task: WorkflowTask): boolean {
    let context = this.taskContextMap(task);
    return context !== null && context['contact_name'] !== undefined;
  }

  private taskContactNameOriginalText(task: WorkflowTask): string {
    let context = this.taskContextMap(this.findTask(task.id) ?? task);
    if (!context) {
      return '';
    }
    let value = context['contact_name'];
    if (value === undefined || value === null) {
      return '';
    }
    if (typeof value === 'string') {
      return value;
    }
    return ArkJSON.stringify(value);
  }

  private taskContactNameDraftForTask(task: WorkflowTask): string {
    let draft = this.cardContextDrafts[task.id];
    if (draft !== undefined) {
      return draft;
    }
    return this.taskContactNameOriginalText(task);
  }

  private setTaskContextDraft(taskId: string, value: string): void {
    let next: Record<string, string> = {};
    let keys = Object.keys(this.cardContextDrafts);
    for (let i = 0; i < keys.length; i++) {
      next[keys[i]] = this.cardContextDrafts[keys[i]];
    }
    next[taskId] = value;
    this.cardContextDrafts = next;
  }

  private removeTaskContextDraft(taskId: string): void {
    let next: Record<string, string> = {};
    let keys = Object.keys(this.cardContextDrafts);
    for (let i = 0; i < keys.length; i++) {
      if (keys[i] !== taskId) {
        next[keys[i]] = this.cardContextDrafts[keys[i]];
      }
    }
    this.cardContextDrafts = next;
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
    let keys = Object.keys(this.cardContextDrafts);
    let flushed = keys.length > 0;
    for (let i = 0; i < keys.length; i++) {
      let taskId = keys[i];
      let value = this.cardContextDrafts[taskId];
      this.clearTaskContextSaveTimer(taskId);
      this.persistTaskContextDraft(taskId, value);
    }
    return flushed;
  }

  private syncTaskContextDraft(task: WorkflowTask, value: string): void {
    this.clearTaskContextSaveTimer(task.id);
    if (value === this.taskContactNameOriginalText(task)) {
      this.removeTaskContextDraft(task.id);
      return;
    }
    this.setTaskContextDraft(task.id, value);
    if (this.editingContactId === task.id || this.isTaskExecutionBusy()) {
      return;
    }
    let taskId = task.id;
    let timerId = setTimeout(() => {
      this.removeTaskContextSaveTimerId(taskId);
      this.persistTaskContextDraft(taskId, value);
    }, CARD_CONTEXT_SAVE_DELAY_MS);
    this.setTaskContextSaveTimerId(taskId, timerId);
  }

  private persistTaskContextDraft(taskId: string, value: string): void {
    if (this.filesDir.length === 0) {
      return;
    }
    try {
      this.tasks = WorkflowStorage.updateTaskContextValue(this.filesDir, taskId, 'contact_name', value);
      this.removeTaskContextDraft(taskId);
      this.invalidateFileStats();
    } catch (e) {
      let err = e as Error;
      this.removeTaskContextDraft(taskId);
      try {
        this.tasks = WorkflowStorage.loadTasks(this.filesDir);
      } catch (innerError) {
      }
      this.refreshCardContextInputs();
      showToastSafely('上下文变量保存失败：' + err.message, 2500);
    }
  }

  private openConfigView(taskId: string = ''): boolean {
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

  private closeConfigView(): void {
    if (this.editorOpen) { this.requestCloseEditor(); return; }
    this.configViewOpen = false;
  }

  private onConfigViewChanged(): void {
    if (!this.configViewOpen) {
      // The header button and the system Back key share the same cleanup/save path.
      this.cancelConfigTaskScroll();
      this.focusedConfigTaskId = '';
      this.reloadTasks();
      this.pageScroller.scrollTo({ xOffset: 0, yOffset: 0, animation: false });
    }
  }

  private cancelConfigTaskScroll(): void {
    this.pendingConfigTaskId = '';
    if (this.configScrollTimerId >= 0) {
      clearTimeout(this.configScrollTimerId);
      this.configScrollTimerId = -1;
    }
  }

  private scrollToConfigTask(taskId: string, area: Area): void {
    if (!this.configViewOpen || this.pendingConfigTaskId !== taskId) { return; }
    let top = parseFloat(String(area.position.y));
    if (!Number.isFinite(top)) { return; }
    if (this.configScrollTimerId >= 0) { clearTimeout(this.configScrollTimerId); }
    // Wait until the new card layout has updated Scroll's content bounds.
    this.configScrollTimerId = setTimeout((): void => {
      this.configScrollTimerId = -1;
      if (!this.configViewOpen || this.pendingConfigTaskId !== taskId) { return; }
      this.pendingConfigTaskId = '';
      this.pageScroller.scrollTo({ xOffset: 0, yOffset: Math.max(0, top - APP_HEADER_CONTENT_GAP), animation: false });
    }, 0);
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
      this.selectedPath = this.editorWorkflow.steps.length > 0 ? this.makePath('', ROOT_BRANCH, 0) : '';
      this.flowGraphVersion = this.flowGraphVersion + 1;
      this.flowCanvasMounted = true;
      this.flowStructureBusy = false;
      this.syncFlowRenderSteps();
      this.loadNodeDraft(this.selectedPath);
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
      this.invalidateFileStats();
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
      this.tasks = WorkflowStorage.loadTasks(this.filesDir);
      let currentTask = this.findTask(task.id);
      if (!currentTask) {
        showToastSafely('Workflow 已不存在，请刷新后重试', 1800); return;
      }
      if (!currentTask.enabled) {
        showToastSafely('任务已停用，请先打开开关', 1500); return;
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
      this.invalidateFileStats();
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
      this.invalidateFileStats();
    }
  }

  private async syncSavedCollections(): Promise<void> {
    if (this.batchSyncing) { return; }
    this.batchSyncFailed = false;
    this.batchSyncing = true;
    try { await this.onSyncCollectedTasks(); this.androidCollectedResultsReady = false; }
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
        this.invalidateFileStats();
        showToastSafely('Workflow 已删除', 1500);
      }
    }).catch(() => {});
  }

  private deleteWorkflowConfigs(): void {
    promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, 
      title: '删除 workflow 配置',
      message: '将删除所有沙箱 workflow 配置，并重新生成默认示例任务。',
      buttons: [
        { text: '取消', color: AppTheme.dialogText('#666666') },
        { text: '删除', color: AppTheme.dialogText('#FF4D4F') }
      ]
    }).then((data: promptAction.ShowDialogSuccessResponse) => {
      if (data.index === 1) {
        this.clearAllTaskContextSaveTimers();
        this.cardContextDrafts = {};
        let count = WorkflowStorage.deleteConfigs(this.filesDir);
        this.editorOpen = false;
        this.editingTaskId = '';
        this.selectedPath = '';
        this.reloadTasks();
        showToastSafely('已删除配置项：' + count, 1500);
      }
    }).catch(() => {});
  }

  private deleteDailyLogs(): void {
    promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, 
      title: '删除 daily-log',
      message: '将删除 workflow 生成的所有 daily-log Markdown 文件。',
      buttons: [
        { text: '取消', color: AppTheme.dialogText('#666666') },
        { text: '删除', color: AppTheme.dialogText('#FF4D4F') }
      ]
    }).then((data: promptAction.ShowDialogSuccessResponse) => {
      if (data.index === 1) {
        let count = WorkflowStorage.deleteDailyLogs(this.filesDir);
        this.invalidateFileStats();
        showToastSafely('已删除 daily-log 项：' + count, 1500);
      }
    }).catch(() => {});
  }

  private deleteRunFiles(): void {
    promptAction.showDialog({ alignment: DialogAlignment.Center, backgroundColor: $r('app.color.ui_surface'), shadow: ShadowStyle.OUTER_DEFAULT_MD, 
      title: '删除运行文件',
      message: '将删除 workflow 生成的所有运行摘要和步骤输出文件。',
      buttons: [
        { text: '取消', color: AppTheme.dialogText('#666666') },
        { text: '删除', color: AppTheme.dialogText('#FF4D4F') }
      ]
    }).then((data: promptAction.ShowDialogSuccessResponse) => {
      if (data.index === 1) {
        let count = WorkflowStorage.deleteRunFiles(this.filesDir);
        this.invalidateFileStats();
        showToastSafely('已删除运行文件项：' + count, 1500);
      }
    }).catch(() => {});
  }

  private openConfigFileViewer(): void {
    this.fileViewerCategory = 'config';
    this.fileViewerTitle = 'Workflow 配置文件';
    this.fileViewerFiles = WorkflowStorage.listConfigFiles(this.filesDir);
    this.fileViewerOpen = true;
    if (this.fileViewerFiles.length > 0) {
      this.openManagedFile(this.fileViewerFiles[0]);
    } else {
      this.fileViewerSelectedName = '';
      this.fileViewerText = '暂无 workflow 配置文件';
      this.fileViewerPreviewMode = false;
    }
  }

  private openDailyLogFileViewer(): void {
    this.fileViewerCategory = 'daily';
    this.fileViewerTitle = 'daily-log 文件';
    this.fileViewerFiles = WorkflowStorage.listDailyLogFiles(this.filesDir);
    this.fileViewerOpen = true;
    if (this.fileViewerFiles.length > 0) {
      this.openManagedFile(this.fileViewerFiles[0]);
    } else {
      this.fileViewerSelectedName = '';
      this.fileViewerText = '暂无 daily-log 文件';
      this.fileViewerPreviewMode = false;
    }
  }

  private openRunFileViewer(): void {
    this.fileViewerCategory = 'run';
    this.fileViewerTitle = '运行文件';
    this.fileViewerFiles = WorkflowStorage.listRunFiles(this.filesDir);
    this.fileViewerOpen = true;
    if (this.fileViewerFiles.length > 0) {
      this.openManagedFile(this.fileViewerFiles[0]);
    } else {
      this.fileViewerSelectedName = '';
      this.fileViewerText = '暂无运行文件';
      this.fileViewerPreviewMode = false;
    }
  }

  private openManagedFile(file: WorkflowManagedFile): void {
    this.fileViewerSelectedName = file.name;
    this.fileViewerPreviewMode = this.defaultFileViewerPreviewMode(file);
    try {
      this.fileViewerText = WorkflowStorage.readText(file.path);
    } catch (e) {
      let err = e as Error;
      this.fileViewerText = '读取失败：' + (err.message || String(e));
    }
  }

  private defaultFileViewerPreviewMode(file: WorkflowManagedFile): boolean {
    // 内联文件面板沿用独立查看页的默认规则，保证后续入口恢复时预览/原文行为一致。
    let lowerName = file.name.toLowerCase();
    if (this.fileViewerCategory === 'daily') {
      return true;
    }
    return lowerName.endsWith('.md') || lowerName.endsWith('.markdown');
  }

  private fileViewerContainsAiGeneratedContent(): boolean {
    if (/"source_kind"\s*:\s*"android_workflow"/.test(this.fileViewerText)) { return false; }
    return this.fileViewerCategory === 'daily' || this.fileViewerCategory === 'run';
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

  private flowNeedsHorizontalScroll(): boolean {
    return this.flowMaxDepth() >= 1;
  }

  private flowCanvasMinWidth(): number {
    return 306 + this.flowMaxDepth() * 120;
  }

  private markWorkflowChanged(): void {
    this.editorWorkflow = this.cloneWorkflow(this.editorWorkflow);
    this.syncEditorTextFromWorkflow();
    this.syncFlowRenderSteps();
  }

  private markWorkflowStructureChanged(): void {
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

  private pathParent(path: string): string {
    let pos = path.lastIndexOf('/');
    if (pos < 0) {
      return '';
    }
    return path.substring(0, pos);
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

  private canMoveWorkflowStepAtPath(path: string, offset: number): boolean {
    let container = this.containerByPath(path);
    return this.canMoveStepInContainer(container, path, offset);
  }

  private canMoveStepInContainer(container: WorkflowStep[] | null, path: string, offset: number): boolean {
    let index = this.pathIndex(path);
    if (!container || index < 0 || index >= container.length || offset === 0) {
      return false;
    }
    index = this.groupStartIndex(container, index);
    let groupPath = this.replaceLastPathIndex(path, index);
    let rootIndex = this.rootIndexFromPath(groupPath);
    if (rootIndex === 0) {
      return false;
    }
    if (rootIndex === 1 && offset < 0) {
      return false;
    }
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

  private moveButtonBackground(path: string, offset: number): string {
    return this.canMoveStepAtPath(path, offset) ? '#F6F8FC' : '#F0F2F5';
  }

  private moveButtonColor(path: string, offset: number): string {
    return this.canMoveStepAtPath(path, offset) ? '#4E5666' : '#B7BFCC';
  }

  private deleteButtonBackground(path: string): string {
    return this.canDeleteStepAtPath(path) ? '#FFF0ED' : '#F0F2F5';
  }

  private deleteButtonColor(path: string): string {
    return this.canDeleteStepAtPath(path) ? '#B42318' : '#B7BFCC';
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
    if (templateKey === 'shot_summary') {
      let shotId = this.nextStepId(container);
      let summaryId = shotId + 1;
      let shot = this.createTemplateStep('screenshot', shotId, '');
      let summary = this.createTemplateStep('summary', summaryId, '${steps.' + shotId + '.output.image_b64}');
      container.splice(insertIndex, 0, shot, summary);
      this.prepareStructureSelectionRestore(newPath);
      this.markWorkflowStructureChanged();
      return;
    }
    let nextId = this.nextStepId(container);
    let imageVariable = this.defaultImageVariable(container, insertIndex);
    let step = this.createTemplateStep(templateKey, nextId, imageVariable);
    container.splice(insertIndex, 0, step);
    this.prepareStructureSelectionRestore(newPath);
    this.markWorkflowStructureChanged();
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
        condition: { left: '${steps.2.output.response}', operator: 'contains', right: '关键词' },
        then_steps: [],
        else_steps: []
      };
    }
    if (templateKey === 'until_loop') {
      return {
        id: id,
        type: 'loop',
        max_times: 10,
        break_if: { left: '${steps.2.output.structured_output.contains_today_chat}', operator: '==', right: false },
        steps: []
      };
    }
    return { id: id, type: 'loop', times: 3, steps: [] };
  }

  private deleteSelectedStep(): void {
    this.deleteStepAtPath(this.selectedPath);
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
    let count = this.stepGroupLength(container, index);
    container.splice(index, count);
    this.pendingStructureSelectionPath = '';
    this.selectedPath = '';
    this.clearNodeDrafts();
    this.markWorkflowStructureChanged();
  }

  private moveSelectedStep(offset: number): void {
    this.moveStepAtPath(this.selectedPath, offset);
  }

  private moveStepAtPath(path: string, offset: number): void {
    if (this.flowStructureBusy) {
      return;
    }
    path = this.workflowGroupStartPath(path);
    if (!this.canMoveWorkflowStepAtPath(path, offset)) {
      return;
    }
    if (!this.finishNodeEdit()) { return; }
    let container = this.containerByPath(path);
    let index = this.pathIndex(path);
    if (!container || index < 0 || index >= container.length || offset === 0) {
      return;
    }
    let groupLength = this.stepGroupLength(container, index);
    if (offset < 0) {
      let prevIndex = index - 1;
      if (prevIndex < 0) {
        return;
      }
      if (this.isSummaryPartOfPair(container, prevIndex)) {
        prevIndex = prevIndex - 1;
      }
      let moving: WorkflowStep[] = container.splice(index, groupLength);
      for (let i = 0; i < moving.length; i++) {
        container.splice(prevIndex + i, 0, moving[i]);
      }
      this.prepareStructureSelectionRestore(this.replaceLastPathIndex(path, prevIndex));
      this.markWorkflowStructureChanged();
      return;
    }

    let nextIndex = index + groupLength;
    if (nextIndex >= container.length) {
      return;
    }
    let nextLength = this.stepGroupLength(container, nextIndex);
    let moving: WorkflowStep[] = container.splice(index, groupLength);
    let insertIndex = index + nextLength;
    for (let i = 0; i < moving.length; i++) {
      container.splice(insertIndex + i, 0, moving[i]);
    }
    this.prepareStructureSelectionRestore(this.replaceLastPathIndex(path, insertIndex));
    this.markWorkflowStructureChanged();
  }

  private duplicateSelectedStep(): void {
    this.duplicateStepAtPath(this.selectedPath);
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
      this.markWorkflowStructureChanged();
      return;
    }
    let copy = ArkJSON.parse(ArkJSON.stringify(container[index])) as WorkflowStep;
    copy.id = this.nextStepId(container);
    container.splice(index + 1, 0, copy);
    this.prepareStructureSelectionRestore(this.replaceLastPathIndex(path, index + 1));
    this.markWorkflowStructureChanged();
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

  private isOpenAppStep(step: WorkflowStep, path: string): boolean {
    if (step.type !== 'gui_task') {
      return false;
    }
    if (step.action !== undefined) { return step.action === 'collection_open_app'; }
    let description = step.task_description || '';
    return description.startsWith('打开');
  }

  private openAppNameFromDescription(description: string): string {
    if (description.startsWith('打开')) {
      return description.substring(2);
    }
    return description;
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

  private updateWorkflowName(value: string): void {
    this.workflowNameDraft = value;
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
    return this.conditionValueIsMeaningful(condition.left) || this.conditionValueIsMeaningful(condition.right);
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

  private valueText(value: WorkflowJsonValue | undefined): string {
    if (value === undefined || value === null) {
      return '';
    }
    if (typeof value === 'string') {
      return value;
    }
    return ArkJSON.stringify(value);
  }

  private nodeLabel(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task' && step.action === 'collection_open_app') { return '打开应用'; }
    if (step.type === 'gui_task' && step.action === 'gui_operation') {
      if (step.operation_mode === 'swipe') { return '滑动'; }
      if (step.operation_mode === 'wait') { return '等待'; }
      return '操作界面';
    }
    if (step.type === 'gui_task' && step.action === 'collection_model_read') { return 'GUI 任务'; }
    if (step.type === 'android_accessibility') {
      if (step.action === 'collection_open_app') { return '打开应用'; }
      if (step.action === 'collection_navigate') { return '进入页面'; }
      if (step.action === 'collection_read_pages') { return '读取页面文字'; }
      if (step.action === 'collection_preview') { return '保存采集'; }
      if (step.action === 'weibo_open_board') { return '打开微博榜单'; }
      if (step.action === 'weibo_select_hot') { return '切换热搜标签'; }
      if (step.action === 'weibo_read_hot') { return '读取热搜'; }
      if (step.action === 'weibo_preview') { return '保存榜单'; }
      if (step.action === 'xhs_public_notes') { return '小红书 AI 采集'; }
      return '无障碍采集';
    }
    if (step.type === 'gui_task') {
      return this.isOpenAppStep(step, path) ? '打开应用' : 'GUI 任务';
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
      return 'If 条件';
    }
    if (step.type === 'loop') {
      return this.loopUsesBreakCondition(step) ? 'Until 循环' : 'For 循环';
    }
    return step.type;
  }

  private nodeSummary(step: WorkflowStep, path: string): string {
    if (step.action === 'collection_open_app') { return step.package_name || '选择应用'; }
    if (step.action === 'gui_operation' && step.operation_mode === 'wait') { return String(step.seconds ?? 1) + ' 秒'; }
    if (step.action === 'gui_operation' && step.operation_mode === 'swipe') {
      return '方向 ' + (step.direction || 'down') + (step.duration_ms === undefined ? '' : ' · ' + String(step.duration_ms) + ' 毫秒');
    }
    if (step.type === 'gui_task' && step.action === 'collection_model_read') { return step.task_description || '填写采集提示词'; }
    if (step.type === 'android_accessibility') {
      if (step.action === 'collection_preview') { return '将采集结果写入本机记录'; }
      if (step.action === 'weibo_open_board') { return '打开微博客户端的榜单页面'; }
      if (step.action === 'weibo_select_hot') { return '进入公开榜单'; }
      if (step.action === 'weibo_preview') { return '将榜单写入本机记录'; }
      if (step.action === 'xhs_public_notes') { return '模型选择读取、翻页或结束'; }
      if (step.action === 'weibo_read_hot') { return step.item_limit ? '最多 ' + String(step.item_limit) + ' 条' : '逐页读取公开热搜主榜'; }
      if (step.action === 'collection_navigate') { return step.target_text || step.target_id || '选择入口'; }
      if (step.action === 'collection_read_pages') {
        return '最多 ' + String(step.page_limit ?? 1) + ' 页' + (step.item_limit ? ' · ' + String(step.item_limit) + ' 条' : '');
      }
      return '检查无障碍节点';
    }
    if (step.type === 'gui_task') {
      if (this.isOpenAppStep(step, path)) {
        return this.openAppNameFromDescription(step.task_description || '目标应用');
      }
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
        return '最多 ' + String(step.max_times || 0) + ' 次，满足条件后退出';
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
      return String(condition);
    }
    return this.valueText(condition.left) + ' ' + (condition.operator || '==') + ' ' + this.valueText(condition.right);
  }

  private nodeColor(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task') {
      return '#276EF1';
    }
    if (step.type === 'tool' || (step.type === 'gui_action' && step.action === 'screenshot')) {
      return '#148F73';
    }
    if (step.type === 'if' || step.type === 'loop') {
      return '#7C4DFF';
    }
    return '#C76800';
  }

  private nodeBackground(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task') {
      return '#EAF2FF';
    }
    if (step.type === 'tool' || (step.type === 'gui_action' && step.action === 'screenshot')) {
      return '#EAF8F3';
    }
    if (step.type === 'if' || step.type === 'loop') {
      return '#F0EAFF';
    }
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
        this.FieldLabel('任务标题')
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

  @Builder NodePalette() {
    Column() {
      Row() {
        Text('节点库')
          .fontSize(15)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
          .layoutWeight(1)
        Text(this.selectedPath.length > 0 ? '插入到选中节点后' : '插入到末尾')
          .fontSize(11)
          .fontColor(AppTheme.text('#6F7584'))
      }
      .width('100%')
      Scroll() {
        Row() {
          ForEach(NODE_TEMPLATES, (item: WorkflowNodeTemplate) => {
            Column() {
              Text(item.shortLabel)
                .fontSize(14)
                .fontWeight(FontWeight.Bold)
                .fontColor(AppTheme.text(item.accentColor))
              Text(item.label)
                .fontSize(10)
                .fontColor(AppTheme.text('#4E5666'))
                .margin({ top: 4 })
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
            }
            .width(82)
            .height(58)
            .justifyContent(FlexAlign.Center)
            .backgroundColor(AppTheme.background(item.backgroundColor))
            .borderRadius(10)
            .border({ width: 1, color: AppTheme.border('#FFFFFF') })
            .margin({ right: 10 })
            .onClick(() => { this.insertTemplateAfterSelection(item.key); })
          }, (item: WorkflowNodeTemplate) => item.key)
        }
      }
      .width('100%')
      .height(68)
      .scrollable(ScrollDirection.Horizontal)
      .scrollBar(BarState.Off)
      .margin({ top: 12 })
    }
    .width('100%')
    .padding(14)
    .backgroundColor(AppTheme.background(Color.White))
    .borderRadius(14)
    .border({ width: 1, color: AppTheme.border('#E3E8F1') })
    .margin({ top: 12 })
  }

  @Builder FlowStepList(steps: WorkflowStep[], parentPath: string, branch: string, depth: number) {
    if (steps.length === 0) {
      Row() {
        Row().width(2).height(28).backgroundColor(AppTheme.background('#DCE3EF')).borderRadius(1).margin({ left: depth * 14 + 13, right: 12 })
        Text('空分支')
          .fontSize(12)
          .fontColor(AppTheme.text('#9AA2B1'))
          .height(30)
      }
      .width('100%')
      .margin({ top: 8 })
    } else {
      ForEach(this.visibleFlowItems(steps, parentPath, branch), (item: FlowRenderItem) => {
        if (item.isPair && item.summary) {
          this.FlowShotSummaryCard(item.step, item.summary, item.path, depth)
        } else {
          this.FlowStepCard(item.step, item.path, depth)
        }
      }, (item: FlowRenderItem) => item.key)
    }
  }

  @Builder FlowShotSummaryCard(shot: WorkflowStep, summary: WorkflowStep, path: string, depth: number) {
    Row() {
      Column() {
        Row().width(2).height(18).backgroundColor(AppTheme.background('#DCE3EF'))
        Text(String(shot.id) + '+')
          .fontSize(9)
          .fontColor(AppTheme.text(Color.White))
          .fontWeight(FontWeight.Bold)
          .width(28)
          .height(28)
          .textAlign(TextAlign.Center)
          .backgroundColor(AppTheme.filledBackground('#148F73'))
          .borderRadius(14)
        Row().width(2).height(18).backgroundColor(AppTheme.background('#DCE3EF'))
      }
      .width(32)
      .alignItems(HorizontalAlign.Center)
      .margin({ left: depth * 14, right: 10 })
      Column() {
        Row() {
          Text('截图 + Summary')
            .fontSize(14)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#11182F'))
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text('2 steps')
            .fontSize(10)
            .fontColor(AppTheme.text('#148F73'))
            .padding({ left: 7, right: 7, top: 3, bottom: 3 })
            .backgroundColor(AppTheme.background('#EAF8F3'))
            .borderRadius(7)
        }
        .width('100%')
        Text((shot.file_name || 'screenshot.jpg') + ' / ' + this.summaryQuestion(summary))
          .fontSize(11)
          .fontColor(AppTheme.text('#6F7584'))
          .margin({ top: 6 })
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Scroll() {
          Row() {
            Button(this.selectedPath === path ? '已选中' : '选中')
              .width(74)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.selectedPath === path ? '#148F73' : '#EAF8F3'))
              .fontColor(AppTheme.text(this.selectedPath === path ? Color.White : '#148F73'))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.selectStep(path); })
            Button('上移')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.moveButtonBackground(path, -1)))
              .fontColor(AppTheme.text(this.moveButtonColor(path, -1)))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.moveStepAtPath(path, -1); })
            Button('下移')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.moveButtonBackground(path, 1)))
              .fontColor(AppTheme.text(this.moveButtonColor(path, 1)))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.moveStepAtPath(path, 1); })
            Button('删除')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.deleteButtonBackground(path)))
              .fontColor(AppTheme.text(this.deleteButtonColor(path)))
              .borderRadius(8)
              .onClick(() => { this.deleteStepAtPath(path); })
          }
        }
        .width('100%')
        .height(38)
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .margin({ top: 10 })
        if (this.selectedPath === path) {
          this.InlineNodeEditor()
        }
      }
      .layoutWeight(1)
      .padding(13)
      .backgroundColor(AppTheme.background(this.selectedPath === path ? '#F3FCF8' : Color.White))
      .borderRadius(14)
      .border({ width: this.selectedPath === path ? 2 : 1, color: AppTheme.border(this.selectedPath === path ? '#148F73' : '#E3E8F1') })
    }
    .width('100%')
    .alignItems(VerticalAlign.Top)
    .margin({ bottom: 10 })
  }

  @Builder FlowStepCard(step: WorkflowStep, path: string, depth: number) {
    Row() {
      Column() {
        Row().width(2).height(18).backgroundColor(AppTheme.background('#DCE3EF'))
        Text(String(step.id))
          .fontSize(10)
          .fontColor(AppTheme.text(Color.White))
          .fontWeight(FontWeight.Bold)
          .width(28)
          .height(28)
          .textAlign(TextAlign.Center)
          .backgroundColor(AppTheme.filledBackground(this.nodeColor(step, path)))
          .borderRadius(14)
        Row().width(2).height(18).backgroundColor(AppTheme.background('#DCE3EF'))
      }
      .width(32)
      .alignItems(HorizontalAlign.Center)
      .margin({ left: depth * 14, right: 10 })
      Column() {
        Row() {
          Text(this.nodeLabel(step, path))
            .fontSize(14)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#11182F'))
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(step.type)
            .fontSize(10)
            .fontColor(AppTheme.text(this.nodeColor(step, path)))
            .padding({ left: 7, right: 7, top: 3, bottom: 3 })
            .backgroundColor(AppTheme.background(this.nodeBackground(step, path)))
            .borderRadius(7)
        }
        .width('100%')
        Text(this.nodeSummary(step, path))
          .fontSize(11)
          .fontColor(AppTheme.text('#6F7584'))
          .margin({ top: 6 })
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Scroll() {
          Row() {
            Button(this.selectedPath === path ? '已选中' : '选中')
              .width(74)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.selectedPath === path ? '#276EF1' : '#EEF4FF'))
              .fontColor(AppTheme.text(this.selectedPath === path ? Color.White : '#276EF1'))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.selectStep(path); })
            Button('上移')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.moveButtonBackground(path, -1)))
              .fontColor(AppTheme.text(this.moveButtonColor(path, -1)))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.moveStepAtPath(path, -1); })
            Button('下移')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.moveButtonBackground(path, 1)))
              .fontColor(AppTheme.text(this.moveButtonColor(path, 1)))
              .borderRadius(8)
              .margin({ right: 8 })
              .onClick(() => { this.moveStepAtPath(path, 1); })
            Button('删除')
              .width(68)
              .height(30)
              .fontSize(11)
              .backgroundColor(AppTheme.background(this.deleteButtonBackground(path)))
              .fontColor(AppTheme.text(this.deleteButtonColor(path)))
              .borderRadius(8)
              .onClick(() => { this.deleteStepAtPath(path); })
          }
        }
        .width('100%')
        .height(38)
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .margin({ top: 10 })
        if (this.selectedPath === path) {
          this.InlineNodeEditor()
        }
        if (step.type === 'loop') {
          this.BranchEditor(path, '循环体', CHILD_BRANCH_STEPS, step.steps || [], depth + 1)
        }
        if (step.type === 'if') {
          this.BranchEditor(path, '满足条件', CHILD_BRANCH_THEN, step.then_steps || [], depth + 1)
          this.BranchEditor(path, '否则执行', CHILD_BRANCH_ELSE, step.else_steps || [], depth + 1)
        }
      }
      .layoutWeight(1)
      .padding(13)
      .backgroundColor(AppTheme.background(this.selectedPath === path ? '#F8FBFF' : Color.White))
      .borderRadius(14)
      .border({ width: this.selectedPath === path ? 2 : 1, color: AppTheme.border(this.selectedPath === path ? '#276EF1' : '#E3E8F1') })
    }
    .width('100%')
    .alignItems(VerticalAlign.Top)
    .margin({ bottom: 10 })
  }

  @Builder BranchEditor(parentPath: string, label: string, branch: string, steps: WorkflowStep[], depth: number) {
    Column() {
      Row() {
        Text(label)
          .fontSize(11)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#4E5666'))
          .layoutWeight(1)
        Button('添加节点')
          .height(28)
          .fontSize(10)
          .backgroundColor(AppTheme.background('#F0EAFF'))
          .fontColor(AppTheme.text('#7C4DFF'))
          .borderRadius(8)
          .onClick(() => {
            this.insertTemplateIntoBranch(parentPath, branch, 'gui_task');
          })
      }
      .width('100%')
      .margin({ top: 12, bottom: 6 })
      this.FlowStepList(steps, parentPath, branch, depth)
    }
    .width('100%')
    .padding({ left: 0, right: 0, top: 2, bottom: 2 })
  }

  @Builder FlowCanvas() {
    Column() {
      Row() {
        Text('流程图')
          .fontSize(15)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
          .layoutWeight(1)
        Button('取消选中')
          .height(30)
          .fontSize(11)
          .backgroundColor(AppTheme.background('#F2F5FA'))
          .fontColor(AppTheme.text('#4E5666'))
          .borderRadius(8)
          .onClick(() => {
            this.selectStep('');
          })
      }
      .width('100%')
      .onAreaChange((_old: Area, area: Area): void => { this.graphViewportWidth = Number(area.width); })
      .margin({ bottom: 12 })
      if (!this.flowCanvasMounted) {
        Blank()
          .height(1)
          .width('100%')
      } else if (this.flowGraphVersion % 2 === 0) {
        this.FlowCanvasBodyEven()
      } else {
        this.FlowCanvasBodyOdd()
      }
    }
    .width('100%')
    .padding(14)
    .backgroundColor(AppTheme.background('#FAFBFD'))
    .borderRadius(14)
    .border({ width: 1, color: AppTheme.border('#E3E8F1') })
    .margin({ top: 12 })
  }

  @Builder FlowCanvasBodyEven() {
    this.FlowCanvasBody()
  }

  @Builder FlowCanvasBodyOdd() {
    this.FlowCanvasBody()
  }

  @Builder FlowCanvasBody() {
    if (this.flowDisplaySteps().length === 0) {
      Column() {
        Text('暂无节点')
          .fontSize(15)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
        Text('从上方节点库添加“打开应用”“GUI 任务”“截图+Summary”或控制流节点。')
          .fontSize(12)
          .fontColor(AppTheme.text('#6F7584'))
          .margin({ top: 8 })
          .textAlign(TextAlign.Center)
      }
      .width('100%')
      .padding(24)
      .backgroundColor(AppTheme.background(Color.White))
      .borderRadius(12)
      .border({ width: 1, color: AppTheme.border('#E3E8F1') })
    } else if (this.flowNeedsHorizontalScroll()) {
      Scroll() {
        Column() {
          this.FlowStepList(this.flowDisplaySteps(), '', ROOT_BRANCH, 0)
        }
        .width('100%')
        .constraintSize({ minWidth: this.flowCanvasMinWidth() })
      }
      .width('100%')
      .scrollable(ScrollDirection.Horizontal)
      .scrollBar(BarState.Off)
    } else {
      this.FlowStepList(this.flowDisplaySteps(), '', ROOT_BRANCH, 0)
    }
  }

  @Builder InlineNodeEditor() {
    Column() {
      Row()
        .width('100%')
        .height(1)
        .backgroundColor(AppTheme.background('#DCE3EF'))
        .margin({ top: 12, bottom: 12 })
      Row() {
        Text('节点属性')
          .fontSize(13)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
          .layoutWeight(1)
      }
      .width('100%')
      if (this.selectedPath.length > 0 && this.selectedStep()) {
        Column() {
          this.FieldLabel('在当前节点后添加')
          Scroll() {
            Row() {
              ForEach(NODE_TEMPLATES, (item: WorkflowNodeTemplate) => {
                Button(item.label)
                  .height(30)
                  .fontSize(10)
                  .backgroundColor(AppTheme.background(item.backgroundColor))
                  .fontColor(AppTheme.text(item.accentColor))
                  .borderRadius(8)
                  .margin({ right: 8 })
                  .onClick(() => { this.insertTemplateAfterSelection(item.key); })
              }, (item: WorkflowNodeTemplate) => item.key)
            }
          }
          .height(38)
          .scrollable(ScrollDirection.Horizontal)
          .scrollBar(BarState.Off)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .margin({ top: 8 })
        if (this.formsReady) {
          if (this.summaryDraft) { this.FieldLabelTop('截图') }
          if (WorkflowFormCatalog.fieldsFor(this.selectedStep()!.type).length > 0) {
            WorkflowNodeForm({
              bindingKey: String(this.formSession) + '/node',
              schemaType: this.selectedStep()!.type,
              nodeJson: this.nodeDraft,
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
    // The canvas can pan to nested branches; the property form still fits a phone viewport.
    // The ID column and gap use 42vp; the selected card reserves 15vp at each edge.
    .constraintSize({ maxWidth: this.graphViewportWidth > 72 ? this.graphViewportWidth - 72 : '100%' })
    .alignSelf(ItemAlign.Start)
    .margin({ top: 12 })
  }

  @Builder GraphEditorPanel() {
    Column() {
      this.WorkflowMetaPanel()
      this.NodePalette()
      this.FlowCanvas()
    }
    .width('100%')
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
    if (this.editorOpen) {
      Column() {
        Row() {
          Text(this.editingTaskId.length > 0 ? '编辑 Workflow' : '新建 Workflow')
            .fontSize(18)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#11182F'))
            .layoutWeight(1)
          Button('关闭')
            .height(32)
            .fontSize(12)
            .backgroundColor(AppTheme.background('#F2F5FA'))
            .fontColor(AppTheme.text('#4E5666'))
            .borderRadius(8)
            .onClick(() => { this.requestCloseEditor(); })
        }
        .width('100%')
        Row() {
          Button('图编辑')
            .height(34)
            .layoutWeight(1)
            .fontSize(12)
            .backgroundColor(AppTheme.background(this.editorMode === 'graph' ? '#276EF1' : '#EEF4FF'))
            .fontColor(AppTheme.text(this.editorMode === 'graph' ? Color.White : '#276EF1'))
            .borderRadius(8)
            .onClick(() => { this.switchEditorMode('graph'); })
          Button('JSON')
            .height(34)
            .layoutWeight(1)
            .fontSize(12)
            .backgroundColor(AppTheme.background(this.editorMode === 'json' ? '#276EF1' : '#EEF4FF'))
            .fontColor(AppTheme.text(this.editorMode === 'json' ? Color.White : '#276EF1'))
            .borderRadius(8)
            .margin({ left: 10 })
            .onClick(() => { this.switchEditorMode('json'); })
        }
        .width('100%')
        .margin({ top: 14, bottom: 14 })
        if (this.editorMode === 'graph') {
          this.GraphEditorPanel()
        } else {
          this.JsonEditorPanel()
        }
        Row() {
          Button(this.editorSaving ? '正在核实配置…' : '保存 Workflow')
            .height(42)
            .layoutWeight(1)
            .fontSize(13)
            .backgroundColor(AppTheme.background('#276EF1'))
            .borderRadius(10)
            .onClick(() => { this.saveEditor(); })
        }
        .width('100%')
        .margin({ top: 14 })
      }
      .enabled(!this.editorSaving)
      .width('92%')
      .padding(16)
      .backgroundColor(AppTheme.background('#F4F7FB'))
      .borderRadius(18)
      .border({ width: 1, color: AppTheme.border('#DCE3EF') })
      .margin({ bottom: 18 })
    }
  }

  private androidTaskService(task: WorkflowTask): string {
    try {
      const raw = WorkflowStorage.readTaskWorkflowJson(this.filesDir, task);
      if (raw.length > 256000) { return '检查任务配置'; }
      let definition = WorkflowStorage.validateWorkflowJson(raw);
      return taskServiceLabel(definition.steps);
    } catch (error) { return '检查任务配置'; }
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

  @Builder TaskContextPanel(task: WorkflowTask) {
    Column({ space: 8 }) {
      Text('联系人').fontSize(13).fontColor($r('app.color.ui_text_secondary')).width('100%')
      TextInput({ placeholder: '请输入联系人名称', text: this.taskContactNameDraftForTask(task) })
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
        .onFocus((): void => { this.editingContactId = task.id; this.clearTaskContextSaveTimer(task.id); })
        .onBlur((): void => {
          if (this.editingContactId === task.id) { this.editingContactId = ''; }
          const value = this.cardContextDrafts[task.id];
          if (value !== undefined) { this.clearTaskContextSaveTimer(task.id); this.persistTaskContextDraft(task.id, value); }
        })
        .onChange((val: string) => { this.syncTaskContextDraft(task, val); })
    }
    .width('100%')
  }

  private taskActionMenu(task: WorkflowTask): MenuElement[] {
    return [
      { value: '编辑 JSON', action: (): void => { this.openEditEditor(task.id, 'json'); } },
      { value: '复制任务', action: (): void => { this.copyWorkflowTask(task); } },
      { value: '删除任务', action: (): void => { this.deleteWorkflowTask(task); } }
    ];
  }

  @Builder TaskCard(task: WorkflowTask) {
    Column({ space: 12 }) {
      Row({ space: 16 }) {
        Text(task.title).fontSize(17).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
          .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
        Toggle({ type: ToggleType.Switch, isOn: task.enabled })
          .selectedColor($r('app.color.ui_accent_blue')).width(44).height(28).flexShrink(0)
          .accessibilityText(task.title).enabled(!this.isTaskExecutionBusy())
          .onChange((value: boolean): void => { this.setTaskEnabled(task, value); })
      }.width('100%')
      Text(this.androidTaskService(task)).fontSize(12).fontColor($r('app.color.ui_text_secondary')).width('100%')
      Text((task.enabled ? taskStatusLabel(task.lastStatus) : '已暂停') + ' · ' + task.lastRun)
        .fontSize(12).fontColor($r('app.color.ui_text_secondary')).width('100%')
        .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      if (task.lastMessage.length > 0) {
        Text(task.lastMessage).fontSize(12).fontColor($r('app.color.ui_text_secondary'))
          .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      if (this.taskHasContext(task)) {
        this.TaskContextPanel(task)
      }
      Row({ space: 10 }) {
        Button(this.preparingTaskId === task.id ? '准备中' : this.runningTaskId === task.id ? '停止' : '运行')
          .layoutWeight(1).height(40).fontSize(14).fontWeight(FontWeight.Medium)
          .fontColor($r('app.color.ui_text_on_fill')).backgroundColor(AppTheme.filledBackground('#276EF1'))
          .borderRadius(20).enabled(this.runningTaskId === task.id || !this.isTaskExecutionBusy())
          .onClick((): void => { if (this.runningTaskId === task.id) { this.batchCancellation?.cancel(); } else { this.runTask(task); } })
        Button('编辑任务').layoutWeight(1).height(40).fontSize(14)
          .fontColor($r('app.color.ui_text_primary')).backgroundColor($r('app.color.ui_surface_soft'))
          .borderRadius(20).enabled(!this.isTaskExecutionBusy())
          .onClick((): void => { this.openEditEditor(task.id, 'graph'); })
        Button('···').width(44).height(44).padding(0).fontSize(24)
          .fontColor($r('app.color.ui_text_secondary')).backgroundColor(Color.Transparent)
          .enabled(!this.isTaskExecutionBusy()).accessibilityText('更多任务操作')
          .bindMenu(this.taskActionMenu(task))
      }.width('100%')
    }
    .width('92%').constraintSize({ maxWidth: 720 }).padding(18)
    .backgroundColor($r('app.color.ui_surface')).borderRadius(22)
    .border({ width: this.focusedConfigTaskId === task.id ? 1 : 0, color: $r('app.color.ui_accent_blue') })
    .margin({ bottom: 16 })
    .onAreaChange((_oldArea: Area, newArea: Area): void => { this.scrollToConfigTask(task.id, newArea); })
  }

  @Builder TaskSceneTab(scene: WorkflowSceneConfig) {
    Text(scene.label)
      .fontSize(14)
      .fontWeight(this.taskScene === scene.sceneId ? FontWeight.Medium : FontWeight.Regular)
      .fontColor(this.taskScene === scene.sceneId ? $r('app.color.ui_accent_blue') : $r('app.color.ui_text_secondary'))
      .height(38)
      .padding({ left: 16, right: 16 })
      .textAlign(TextAlign.Center)
      .backgroundColor(this.taskScene === scene.sceneId ? $r('app.color.ui_surface_soft') : Color.Transparent)
      .borderRadius(19)
      .margin({ left: scene.sceneId === 0 ? 0 : 10 })
      .onClick(() => {
        this.cancelConfigTaskScroll();
        this.focusedConfigTaskId = '';
        this.taskScene = scene.sceneId;
      })
  }

  @Builder CreatePanel() {
    Row({ space: 12 }) {
      Image($r('app.media.settings_automation')).width(24).height(24).objectFit(ImageFit.Contain)
      Text('新建任务').fontSize(17).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
      Button('新建').height(40).fontSize(14).padding({ left: 18, right: 18 })
        .fontColor($r('app.color.ui_text_on_fill')).backgroundColor(AppTheme.filledBackground('#276EF1'))
        .enabled(!this.isTaskExecutionBusy())
        .onClick((): void => { this.openCreateEditor('graph'); })
      Button('···').width(40).height(40).padding(0).fontSize(24)
        .fontColor($r('app.color.ui_text_secondary')).backgroundColor(Color.Transparent)
        .accessibilityText('更多新建方式').enabled(!this.isTaskExecutionBusy())
        .bindMenu([{ value: '通过 JSON 新建', action: (): void => { this.openCreateEditor('json'); } }])
    }.width('92%').constraintSize({ maxWidth: 720 }).padding(18)
      .backgroundColor($r('app.color.ui_surface')).borderRadius(22)
  }

  @Builder TaskSceneList() {
    if (this.sceneTasks().length === 0) {
      Column() {
        Text('当前场景暂无任务')
          .fontSize(16)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#11182F'))
        Text('点击上方“新建”添加任务')
          .fontSize(12)
          .fontColor(AppTheme.text('#7B8290'))
          .margin({ top: 8 })
      }
      .width('92%').constraintSize({ maxWidth: 720 })
      .padding(22)
      .backgroundColor(AppTheme.background(Color.White))
      .borderRadius(22)
      .margin({ bottom: 18 })
    } else {
      ForEach(this.sceneTasks(), (task: WorkflowTask) => {
        this.TaskCard(task)
        if (this.editorOpen && this.editingTaskId === task.id) {
          this.EditorPanel()
        }
      }, (task: WorkflowTask) => this.taskCardRenderKey(task))
    }
  }

  @Builder FileManagerPanel() {
    WorkflowFileManager({
      filesDir: this.filesDir,
      revision: this.fileStatsRevision,
      busy: this.isTaskExecutionBusy(),
      onOpen: (category: string): void => { this.openFileViewer(category); },
      onDelete: (category: string): void => { this.deleteFileCategory(category); }
    })
  }

  @Builder FileViewerPanel() {
    if (this.fileViewerOpen) {
      Column() {
        Row() {
          Text(this.fileViewerTitle)
            .fontSize(16)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#11182F'))
            .layoutWeight(1)
          if (this.fileViewerContainsAiGeneratedContent()) {
            AiGeneratedBadge({ compact: true })
              .margin({ right: 8 })
          }
          Button('关闭')
            .height(30)
            .fontSize(11)
            .backgroundColor(AppTheme.background('#F2F5FA'))
            .fontColor(AppTheme.text('#4E5666'))
            .borderRadius(8)
            .onClick(() => { this.fileViewerOpen = false; })
        }
        .width('100%')
        if (this.fileViewerFiles.length > 0) {
          Scroll() {
            Row() {
              ForEach(this.fileViewerFiles, (file: WorkflowManagedFile) => {
                Button(file.name + ' (' + WorkflowStorage.formatSize(file.size) + ')')
                  .height(32)
                  .fontSize(11)
                  .backgroundColor(AppTheme.background(this.fileViewerSelectedName === file.name ? '#276EF1' : '#F3F5FA'))
                  .fontColor(AppTheme.text(this.fileViewerSelectedName === file.name ? Color.White : '#4E5666'))
                  .borderRadius(9)
                  .margin({ right: 8 })
                  .onClick(() => { this.openManagedFile(file); })
              }, (file: WorkflowManagedFile) => file.path)
            }
          }
          .width('100%')
          .height(40)
          .scrollable(ScrollDirection.Horizontal)
          .margin({ top: 12 })
          Text('当前文件：' + this.fileViewerSelectedName)
            .fontSize(12)
            .fontColor(AppTheme.text('#6F7584'))
            .margin({ top: 10 })
            .width('100%')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Row() {
            Button('预览')
              .width(54)
              .height(30)
              .fontSize(12)
              .fontColor(AppTheme.text(this.fileViewerPreviewMode ? Color.White : '#5968FF'))
              .backgroundColor(AppTheme.background(this.fileViewerPreviewMode ? '#5968FF' : '#F3F5FA'))
              .borderRadius(10)
              .onClick(() => { this.fileViewerPreviewMode = true; })
            Button('原文')
              .width(54)
              .height(30)
              .fontSize(12)
              .fontColor(AppTheme.text(!this.fileViewerPreviewMode ? Color.White : '#5968FF'))
              .backgroundColor(AppTheme.background(!this.fileViewerPreviewMode ? '#5968FF' : '#F3F5FA'))
              .borderRadius(10)
              .margin({ left: 8 })
              .onClick(() => { this.fileViewerPreviewMode = false; })
          }
          .width('100%')
          .margin({ top: 8 })
          Scroll() {
            if (this.fileViewerPreviewMode) {
              MarkdownView({ text: this.fileViewerText, variant: 'file_preview' })
            } else {
              Text(this.fileViewerText)
                .fontSize(11)
                .fontFamily('monospace')
                .fontColor(AppTheme.text('#2F3645'))
                .width('100%')
            }
          }
          .width('100%')
          .height(280)
          .padding(12)
          .backgroundColor(AppTheme.background('#F6F8FC'))
          .borderRadius(12)
          .margin({ top: 8 })
        } else {
          Text(this.fileViewerText)
            .fontSize(13)
            .fontColor(AppTheme.text('#7B8290'))
            .margin({ top: 14 })
            .width('100%')
        }
      }
      .width('86%')
      .padding(18)
      .backgroundColor(AppTheme.background(Color.White))
      .borderRadius(14)
      .margin({ bottom: 18 })
    }
  }

  @Builder PageHeader() {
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
      .bindContentCover($$this.taskHomeInfoOpen, this.TaskHomeInfoDialog(), {
        modalTransition: ModalTransition.NONE, enableSafeArea: true
      })
    }
  }

  @Builder PageContent() {
    Scroll(this.pageScroller) {
      Column() {
        if (this.configViewOpen) {
          this.CreatePanel()
          if (this.editorOpen && this.editingTaskId.length === 0) {
            this.EditorPanel()
          }

          Scroll() {
            Row() {
              ForEach(workflowSceneConfigs(), (scene: WorkflowSceneConfig) => {
                this.TaskSceneTab(scene)
              }, (scene: WorkflowSceneConfig) => scene.tabId)
            }
            .padding({ left: 24, right: 24 })
          }
          .width('100%')
          .height(42)
          .scrollable(ScrollDirection.Horizontal)
          .scrollBar(BarState.Off)
          .margin({ top: 20, bottom: 16 })

          this.TaskSceneList()
          this.FileManagerPanel()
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
        }
        Blank().height(110)
      }
      .width('100%')
      .padding({ top: APP_HEADER_CONTENT_GAP })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppTheme.background('#F4F7FB'))
    .clip(false)
  }

  build() {
    FrostedPage({
      pageBackgroundColor: '#F4F7FB',
      scrollers: [this.pageScroller],
      headerBuilder: (): void => { this.PageHeader(); },
      contentBuilder: (): void => { this.PageContent(); }
    })
  }
}
