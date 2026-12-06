import { applyPatches } from './source-patches.mjs';

const renameStorage = `  static renameTask(filesDir: string, taskId: string, title: string): WorkflowTask[] {
    return WorkflowStorage.updateTaskInfo(filesDir, taskId, title);
  }

  static updateTaskInfo(filesDir: string, taskId: string, title: string, sceneId: number = -1): WorkflowTask[] {
    const name = title.trim();
    if (name.length === 0) { throw new Error('请输入任务名称'); }
    const tasks = WorkflowStorage.loadTasks(filesDir);
    const task = tasks.find((candidate: WorkflowTask): boolean => candidate.id === taskId);
    if (!task) { throw new Error('任务已不存在'); }
    const titleChanged = task.title !== name;
    const sceneChanged = sceneId !== -1 && task.sceneId !== sceneId;
    if (!titleChanged && !sceneChanged) { return tasks; }
    if (sceneChanged && !workflowSceneConfigs().some((scene: WorkflowSceneConfig): boolean => scene.sceneId === sceneId)) {
      throw new Error('请选择有效的任务分类');
    }

    const previousJson = titleChanged ? WorkflowStorage.readTaskWorkflowJson(filesDir, task) : '';
    if (titleChanged) {
      task.workflowJson = WorkflowStorage.workflowJsonWithDescription(previousJson, name);
      task.title = name;
    }
    if (sceneChanged) {
      task.sceneId = sceneId;
      task.icon = WorkflowStorage.iconForScene(sceneId);
      task.iconColor = WorkflowStorage.colorForScene(sceneId);
    }
    const prepared = titleChanged ? WorkflowStorage.prepareTaskForUpsert(filesDir, task) : task;
    const nextTasks = WorkflowStorage.replaceTaskInList(tasks, prepared);
    if (titleChanged) { WorkflowStorage.writeConfig(filesDir, prepared); }
    try {
      WorkflowStorage.writeTaskIndex(filesDir, nextTasks);
    } catch (error) {
      if (titleChanged) {
        prepared.workflowJson = previousJson;
        try { WorkflowStorage.writeConfig(filesDir, prepared); }
        catch (restoreError) { AppLogger.errorCause('WorkflowStorage', 'Task info rollback failed', restoreError as Error); }
      }
      throw error as Error;
    }
    return nextTasks;
  }

`;

const renamePage = `  private openTaskRename(task: WorkflowTask): void {
    if (this.batchPreparing || this.isTaskExecutionBusy()) { return; }
    this.taskRenameId = task.id;
    this.taskRenameName = task.title;
    this.taskRenameOpen = true;
  }

  private saveTaskRename(): void {
    if (this.batchPreparing || this.isTaskExecutionBusy() || this.taskRenameName.trim().length === 0) { return; }
    try {
      this.flushTaskContextDrafts();
      this.tasks = WorkflowStorage.renameTask(this.filesDir, this.taskRenameId, this.taskRenameName);
      this.taskRenameOpen = false;
      this.invalidateFileStats();
      showToastSafely('任务名称已保存', 1500);
    } catch (error) {
      showToastSafely('重命名失败：' + (error as Error).message, 2000);
    }
  }

  @Builder private TaskRenameContents() {
    Column({ space: 10 }) {
      Text('任务名称').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      TextInput({ text: this.taskRenameName, placeholder: '输入新的任务名称' })
        .width('100%').height(44).fontSize(15).borderRadius(10)
        .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
        .enterKeyType(EnterKeyType.Done).accessibilityText('任务名称')
        .onChange((value: string): void => { this.taskRenameName = value; })
        .onSubmit((): void => { this.saveTaskRename(); })
      Button('保存名称', { type: ButtonType.Normal }).width('100%').height(44).fontSize(14).borderRadius(10)
        .fontColor($r('app.color.ui_text_on_fill')).backgroundColor($r('app.color.ui_accent_blue'))
        .enabled(this.taskRenameName.trim().length > 0).onClick((): void => { this.saveTaskRename(); })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private TaskRenameDialog() {
    TaskSettingsDialog({
      title: '重命名任务',
      onClose: (): void => { this.taskRenameOpen = false; },
      contentBuilder: (): void => { this.TaskRenameContents(); }
    })
  }

`;

export function applyTaskRenameStorage(storage) {
  return applyPatches(storage, [
    ["import { AppLogger } from './AppLogger';", `import { AppLogger } from './AppLogger';
import { workflowSceneConfigs, WorkflowSceneConfig } from './WorkflowSceneConfig';`],
    ['  static duplicateTask(filesDir: string, taskId: string): WorkflowTask {',
      renameStorage + '  static duplicateTask(filesDir: string, taskId: string): WorkflowTask {'],
  ]);
}

export function applyTaskRenamePage(page) {
  return applyPatches(page, [
    ['  @State private editorInfoOpen: boolean = false;', `  @State private editorInfoOpen: boolean = false;
  @State private taskRenameOpen: boolean = false;
  @State private taskRenameName: string = '';
  private taskRenameId: string = '';`],
    ['  private taskActionMenu(task: WorkflowTask): MenuElement[] {',
      renamePage + '  private taskActionMenu(task: WorkflowTask): MenuElement[] {'],
    ["    return [\n      { value: '编辑 JSON', action: (): void => { this.openEditEditor(task.id, 'json'); } },", `    return [
      { value: '重命名任务', action: (): void => { this.openTaskRename(task); } },
      { value: '编辑 JSON', action: (): void => { this.openEditEditor(task.id, 'json'); } },`],
    ["        onActionClick: (): void => { this.reloadTasks(); }\n      })", `        onActionClick: (): void => { this.reloadTasks(); }
      }).bindContentCover($$$$this.taskRenameOpen, this.TaskRenameDialog(), {
        modalTransition: ModalTransition.NONE, enableSafeArea: true
      })`],
    ["        this.FieldLabel('任务标题')", "        this.FieldLabel('任务名称')"],
  ]);
}
