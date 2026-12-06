import { WorkflowStep } from './WorkflowTypes';

export interface WorkflowConditionChoice {
  label: string;
  value: string;
}

interface WorkflowConditionScope {
  steps: WorkflowStep[];
  index: number;
  parentPath: string;
  branch: string;
}

function childSteps(parent: WorkflowStep, branch: string): WorkflowStep[] {
  if (parent.type === 'loop' && branch === 'steps') { return parent.steps ?? []; }
  if (parent.type === 'if' && branch === 'then') { return parent.then_steps ?? []; }
  if (parent.type === 'if' && branch === 'else') { return parent.else_steps ?? []; }
  return [];
}

function scopesForPath(rootSteps: WorkflowStep[], path: string): WorkflowConditionScope[] {
  const segments = path.split('/');
  const scopes: WorkflowConditionScope[] = [];
  let steps = rootSteps;
  let parentPath = '';
  for (let depth = 0; depth < segments.length; depth++) {
    const segment = /^([a-z]+):(\d+)$/.exec(segments[depth]);
    if (!segment) { return []; }
    const branch = segment[1];
    const index = Number(segment[2]);
    if (depth === 0) {
      if (branch !== 'root') { return []; }
    } else {
      const previous = scopes[depth - 1];
      steps = childSteps(previous.steps[previous.index], branch);
    }
    if (index >= steps.length) { return []; }
    scopes.push({ steps: steps, index: index, parentPath: parentPath, branch: branch });
    parentPath = parentPath.length > 0 ? parentPath + '/' + segments[depth] : segments[depth];
  }
  return scopes;
}

function usableReferenceKey(key: string): boolean {
  return /^[^\s.{}]+$/.test(key);
}

function conditionOutputFields(step: WorkflowStep): WorkflowConditionChoice[] {
  if (step.action === 'collection_read_pages') {
    return [
      { label: '读取页数', value: 'pages' },
      { label: '读取行数', value: 'lines' },
      { label: '是否到达列表末尾', value: 'end' }
    ];
  }
  if (step.action === 'collection_preview' || step.action === 'collection_model_read') {
    return [{ label: '已保存的文字', value: 'response' }];
  }
  if (step.type === 'gui_task' && step.action !== 'collection_open_app' &&
    (step.action !== undefined || !(step.task_description ?? '').startsWith('打开'))) {
    return [{ label: '操作结果', value: 'response' }];
  }
  if (step.type === 'if') {
    return [{ label: '条件是否成立', value: 'matched' }];
  }
  if (step.type === 'loop') {
    return [{ label: '已执行次数', value: 'times' }, { label: '是否提前停止', value: 'broke_early' }];
  }
  if (step.type === 'tool' && step.tool_name === 'vlm_qa' && step.inputs) {
    const schema = step.inputs.json_schema;
    // An asynchronous summary without a schema does not produce its text during the workflow.
    if (step.inputs.mode === 'summary' && step.inputs.blocking !== true && !schema) { return []; }
    const fields: WorkflowConditionChoice[] = [{ label: '返回文字', value: 'response' }];
    if (schema) {
      for (const key of Object.keys(schema)) {
        if (usableReferenceKey(key)) { fields.push({ label: key, value: 'structured_output.' + key }); }
      }
    }
    return fields;
  }
  return [];
}

function addScopeOutputs(
  choices: WorkflowConditionChoice[],
  visibleIds: Set<string>,
  scope: WorkflowConditionScope,
  labelStep: (step: WorkflowStep, path: string) => string,
): void {
  for (let index = scope.index - 1; index >= 0; index--) {
    const step = scope.steps[index];
    const id = String(step.id);
    if (!usableReferenceKey(id) || visibleIds.has(id)) { continue; }
    // A result from the nearest completed step with this ID takes precedence.
    visibleIds.add(id);
    const segment = scope.branch + ':' + String(index);
    const path = scope.parentPath.length > 0 ? scope.parentPath + '/' + segment : segment;
    const title = (step.name?.trim() || labelStep(step, path)) + ' #' + id + ' · ';
    const reference = '${steps.' + id + '.';
    choices.push({ label: title + '执行状态', value: reference + 'status}' });
    for (const field of conditionOutputFields(step)) {
      choices.push({ label: title + field.label, value: reference + 'output.' + field.value + '}' });
    }
  }
}

export function workflowConditionChoices(
  rootSteps: WorkflowStep[],
  selectedPath: string,
  labelStep: (step: WorkflowStep, path: string) => string,
): WorkflowConditionChoice[] {
  const scopes = scopesForPath(rootSteps, selectedPath);
  if (scopes.length === 0) { return []; }
  const selectedScope = scopes[scopes.length - 1];
  const selected = selectedScope.steps[selectedScope.index];
  const choices: WorkflowConditionChoice[] = [];
  const visibleIds = new Set<string>();
  if (selected.type === 'loop') {
    // The break condition is checked before the current loop iteration scope is closed.
    const body = selected.steps ?? [];
    addScopeOutputs(choices, visibleIds, { steps: body, index: body.length, parentPath: selectedPath, branch: 'steps' },
      labelStep);
  } else if (selected.type !== 'if') {
    return [];
  }
  for (let depth = scopes.length - 1; depth >= 0; depth--) {
    addScopeOutputs(choices, visibleIds, scopes[depth], labelStep);
  }
  return choices;
}
