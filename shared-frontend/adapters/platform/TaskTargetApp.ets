import { WorkflowStorage } from '../utils/WorkflowStorage';
import { WorkflowStep, WorkflowTask } from '../utils/WorkflowTypes';

function targetInSteps(steps: WorkflowStep[]): string {
  for (const step of steps) {
    const configured = step.package_name?.trim() ?? '';
    if (/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/.test(configured)) { return configured; }
    if (step.action === 'weibo_open_board') { return 'com.sina.weibo'; }
    if (step.action === 'xhs_public_notes') { return 'com.xingin.xhs'; }
    const nested = targetInSteps(step.steps ?? []) || targetInSteps(step.then_steps ?? []) || targetInSteps(step.else_steps ?? []);
    if (nested) { return nested; }
  }
  return '';
}

export function taskTargetPackage(filesDir: string, task: WorkflowTask): string {
  try {
    const raw = WorkflowStorage.readTaskWorkflowJson(filesDir, task);
    return targetInSteps(WorkflowStorage.validateWorkflowJson(raw, false).steps);
  } catch (error) {
    return '';
  }
}
