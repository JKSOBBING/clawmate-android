import { WorkflowStep } from '../utils/WorkflowTypes';

export const ANDROID_PC_TASK_PENDING: string = '电脑控制待接入 Android 设备桥接。可切换到「手机自己控制」运行本机工作流。';

const SCREEN_ACTIONS: string[] = [
  'app_start', 'app_stop', 'screenshot', 'click', 'click_input', 'input',
  'swipe', 'swipe_with_coords', 'keyevent', 'back', 'press_back',
  'collection_open_app', 'collection_navigate', 'collection_read_pages', 'collection_model_read', 'collection_preview'
];

export function isAndroidScreenStep(step: WorkflowStep): boolean {
  return (step.type === 'gui_task' && !(step.action === 'gui_operation' && step.operation_mode === 'wait')) ||
    step.type === 'android_accessibility' ||
    (step.type === 'gui_action' && SCREEN_ACTIONS.includes(step.action || ''));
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
export function taskServiceLabel(steps: WorkflowStep[]): string {
  let pending: WorkflowStep[][] = [steps];
  let screen = false;
  let visual = false;
  let other = false;
  let count = 0;
  while (pending.length > 0) {
    let group = pending.pop();
    if (!Array.isArray(group)) { return '检查任务配置'; }
    for (let step of group) {
      if (!step || ++count > 256) { return '检查任务配置'; }
      if (isAndroidScreenStep(step)) {
        screen = true;
      } else if (step.type === 'gui_action' && step.action !== 'sleep') {
        return '自动 GUI · 待接入';
      } else if (step.type === 'tool') {
        if (step.tool_name === 'vlm_qa') { visual = true; }
        else if (step.tool_name !== 'echo' && step.tool_name !== 'summary') { other = true; }
      } else if (step.type !== 'gui_action' && step.type !== 'gui_task' && step.type !== 'loop' && step.type !== 'if') {
        other = true;
      }
      for (let branch of [step.steps, step.then_steps, step.else_steps]) {
        if (branch !== undefined) { pending.push(branch); }
      }
    }
  }
  if (other) { return '含待适配步骤'; }
  if (screen) { return 'ADB 后台屏 · Decider'; }
  return visual ? '视觉问答 · 发送前确认' : '本机工作流';
}
