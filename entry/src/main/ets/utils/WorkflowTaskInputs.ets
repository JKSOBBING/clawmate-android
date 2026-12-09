import { WorkflowDefinition, WorkflowJsonMap, WorkflowStep, WorkflowTaskInput } from './WorkflowTypes';

export const WORKFLOW_TASK_INPUT_MAX_LENGTH: number = 500;

export function isWorkflowTaskInputOperation(step: WorkflowStep): boolean {
  return step.type === 'gui_task' && step.action === 'gui_operation' &&
    (!step.operation_mode || step.operation_mode === 'model');
}

function validTaskInputKey(key: string): boolean {
  return /^[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(key) &&
    key !== '__proto__' && key !== 'constructor' && key !== 'prototype';
}

export function workflowStepTaskInputs(step: WorkflowStep): WorkflowTaskInput[] {
  if (!isWorkflowTaskInputOperation(step) || !Array.isArray(step.task_inputs)) { return []; }
  return step.task_inputs.filter((input: WorkflowTaskInput): boolean =>
    input !== null && input !== undefined && typeof input.key === 'string' && validTaskInputKey(input.key) &&
    typeof input.label === 'string' && input.label.trim().length > 0);
}

function collectTaskInputs(steps: WorkflowStep[], inputs: Map<string, WorkflowTaskInput>): void {
  for (const step of steps) {
    for (const input of workflowStepTaskInputs(step)) {
      if (!inputs.has(input.key)) { inputs.set(input.key, input); }
    }
    collectTaskInputs(step.steps || [], inputs);
    collectTaskInputs(step.then_steps || [], inputs);
    collectTaskInputs(step.else_steps || [], inputs);
  }
}

export function workflowTaskInputs(definition: WorkflowDefinition): WorkflowTaskInput[] {
  const inputs = new Map<string, WorkflowTaskInput>();
  collectTaskInputs(definition.steps || [], inputs);
  return Array.from(inputs.values());
}

export function workflowTaskInputValue(input: WorkflowTaskInput, context?: WorkflowJsonMap): string {
  const value = context?.[input.key];
  if (typeof value === 'string') { return value; }
  return typeof input.default_value === 'string' ? input.default_value : '';
}

export function workflowTaskInputLimit(input: WorkflowTaskInput): number {
  return input.key === 'contact_name' ? 120 : WORKFLOW_TASK_INPUT_MAX_LENGTH;
}

export function workflowTaskInputError(input: WorkflowTaskInput, value: string): string {
  const label = '「' + input.label + '」';
  if (input.required === true && value.trim().length === 0) { return '请填写' + label; }
  const limit = workflowTaskInputLimit(input);
  if (value.trim().length > limit || /[\x00-\x1f\x7f]/.test(value) || value.includes('${')) {
    return label + '需填写不超过 ' + limit.toString() + ' 字的单行文本';
  }
  return '';
}

export function prepareWorkflowTaskInputs(definition: WorkflowDefinition): boolean {
  const inputs = workflowTaskInputs(definition);
  if (inputs.length === 0) { return false; }
  const context: WorkflowJsonMap = definition.context || {};
  const values: WorkflowJsonMap = {};
  let changed = false;
  for (const input of inputs) {
    const value = workflowTaskInputValue(input, context);
    const error = workflowTaskInputError(input, value);
    if (error) { throw new Error(error); }
    values[input.key] = value.trim();
    changed = changed || context[input.key] !== values[input.key];
  }
  if (changed) {
    for (const key of Object.keys(values)) { context[key] = values[key]; }
    definition.context = context;
  }
  return changed;
}
