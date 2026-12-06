import { WorkflowStorage } from '../utils/WorkflowStorage';
import { WorkflowStep, WorkflowTask } from '../utils/WorkflowTypes';

function targetInSteps(steps: WorkflowStep[]): string {
  for (const step of steps) {
    if (step.action === 'collection_open_app') {
      const configured = step.package_name?.trim() ?? '';
      if (/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/.test(configured)) { return configured; }
    }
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
