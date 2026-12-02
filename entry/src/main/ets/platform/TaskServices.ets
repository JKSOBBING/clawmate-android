import { WorkflowDefaults, WorkflowStep } from '../utils/WorkflowTypes';

export const ANDROID_PC_TASK_PENDING: string = '电脑控制待接入 Android 设备桥接。可切换到「手机自己控制」运行本机工作流。';

export function isPublicNotesGraph(steps: WorkflowStep[]): boolean {
  return steps.length === 2 && steps[0]?.task_description === '打开小红书' &&
    steps[1]?.task_description === '搜索「${context.keyword}」的公开笔记，选择「${context.category}」分类。${context.prompt}' &&
    steps.every((step: WorkflowStep): boolean => step.type === 'gui_task' && (!step.on_error || step.on_error === 'stop') &&
      Object.keys(step).every((key: string): boolean => ['id', 'type', 'name', 'on_error', 'task_description'].indexOf(key) >= 0));
}

export function taskStatusLabel(status: string): string {
  switch (status) {
    case 'success': return '已完成';
    case 'failed': return '执行失败';
    case 'cancelled': return '已取消';
    case 'not_configured': return '需要配置';
    case 'blocked': return '无法执行';
    default: return status;
  }
}

/** Describes services a task may call, including steps inside conditions and loops. */
export function taskServiceLabel(steps: WorkflowStep[], defaults?: WorkflowDefaults): string {
  if (!defaults && isPublicNotesGraph(steps)) { return '公开笔记采集 · 按提示词选择本机或模型'; }
  let pending: WorkflowStep[][] = [steps];
  let mika = false;
  let needsDisplay = false;
  let visual = false;
  let other = false;
  let accessibility = false;
  let localCollection = false;
  let modelChoice = false;
  let count = 0;
  while (pending.length > 0) {
    let group = pending.pop();
    if (!Array.isArray(group)) { return '检查任务配置'; }
    for (let step of group) {
      if (!step || ++count > 256) { return '检查任务配置'; }
      let androidGui = step.type === 'gui_task' && (step.action === 'collection_open_app' || step.action === 'collection_model_read');
      const collection = (step.action || '').startsWith('collection_');
      if (collection) { localCollection = true; }
      if (!collection && step.type === 'gui_action' && step.action !== 'sleep') {
        if (step.action === 'screenshot' || step.action === 'swipe' || step.action === 'swipe_with_coords') { needsDisplay = true; }
        else { return '自动 GUI · 待接入'; }
      }
      if (step.type === 'android_accessibility' || androidGui) {
        accessibility = true;
        if (step.action === 'xhs_public_notes' || step.action === 'collection_model_read') { modelChoice = true; }
      } else if (step.type === 'gui_task') {
        mika = true;
      } else if (step.type === 'tool') {
        if (step.tool_name === 'vlm_qa') { visual = true; }
        else if (step.tool_name !== 'echo' && step.tool_name !== 'summary') { other = true; }
      } else if (step.type !== 'gui_action' && step.type !== 'loop' && step.type !== 'if') {
        other = true;
      }
      for (let branch of [step.steps, step.then_steps, step.else_steps]) {
        if (branch !== undefined) { pending.push(branch); }
      }
    }
  }
  if (localCollection && !other) { return '虚拟屏采集 · 按需使用手机助手'; }
  if (needsDisplay && !mika) { return '自动 GUI · 待接入'; }
  if (other) { return '含待适配步骤'; }
  if (mika && accessibility) { return '含不兼容的采集节点'; }
  if (mika) { return '虚拟屏操作'; }
  if (modelChoice) { return 'AI 界面采集 · 单次确认'; }
  if (accessibility) { return '虚拟屏采集'; }
  return visual ? '视觉问答 · 发送前确认' : '本机工作流';
}
