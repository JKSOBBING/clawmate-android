import { applyPatches } from './source-patches.mjs';

const conditionOutputPicker = `  private taskEditorConditionOutputChoices(kind: string): SegmentOption[] {
    const options: SegmentOption[] = [];
    const visibleIds: Set<string> = new Set<string>();
    if (kind === 'break') {
      // Until tests its condition before leaving this iteration's scope.
      const loopBody = this.selectedStep()?.steps || [];
      this.addTaskEditorConditionOutputs(options, visibleIds, loopBody, this.selectedPath, CHILD_BRANCH_STEPS,
        loopBody.length);
    }
    const parts = this.parsePath(this.selectedPath);
    const segments = this.selectedPath.split('/');
    for (let depth = parts.length - 1; depth >= 0; depth--) {
      const container = this.containerByPath(segments.slice(0, depth + 1).join('/'));
      if (container) {
        const part = parts[depth];
        this.addTaskEditorConditionOutputs(options, visibleIds, container, segments.slice(0, depth).join('/'),
          part.branch, part.index);
      }
    }
    return options;
  }

  private addTaskEditorConditionOutputs(options: SegmentOption[], visibleIds: Set<string>, steps: WorkflowStep[],
    parentPath: string, branch: string, end: number): void {
    for (let index = end - 1; index >= 0; index--) {
      const step = steps[index];
      const id = String(step.id);
      if (!/^[^\\s.{}]+$/.test(id) || visibleIds.has(id)) { continue; }
      // A nearer step with the same ID shadows a step from an outer scope.
      visibleIds.add(id);
      const path = this.makePath(parentPath, branch, index);
      const name = step.name?.trim() || this.nodeLabel(step, path);
      const label = name + ' #' + id + ' · ';
      const reference = '\${steps.' + id + '.';
      options.push({ label: label + '执行状态', value: reference + 'status}' });
      for (const field of this.taskEditorConditionFields(step, path)) {
        options.push({ label: label + field.label, value: reference + 'output.' + field.value + '}' });
      }
    }
  }

  private taskEditorConditionFields(step: WorkflowStep, path: string): SegmentOption[] {
    if (step.action === 'collection_read_pages') {
      return [{ label: '读取页数', value: 'pages' }, { label: '读取行数', value: 'lines' }];
    }
    if (step.action === 'collection_preview' || step.action === 'collection_model_read') {
      return [{ label: '已保存的文字', value: 'response' }];
    }
    if (step.type === 'gui_task' && step.action !== 'collection_open_app' && !this.isOpenAppStep(step, path)) {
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
      // A nonblocking summary without Schema has no text result during this workflow.
      if (step.inputs.mode === 'summary' && step.inputs.blocking !== true && !schema) { return []; }
      const fields: SegmentOption[] = [{ label: '返回文字', value: 'response' }];
      if (schema) {
        for (const key of Object.keys(schema)) {
          if (/^[^\\s.{}]+$/.test(key)) {
            fields.push({ label: key, value: 'structured_output.' + key });
          }
        }
      }
      return fields;
    }
    return [];
  }

  private taskEditorConditionOutputLabel(kind: string, options: SegmentOption[]): string {
    const expression = kind === 'break' ? this.breakLeftDraft : this.conditionLeftDraft;
    const selected = options.find((option: SegmentOption): boolean => option.value === expression);
    return selected ? selected.label : '选择已完成步骤的输出';
  }

  @Builder TaskEditorConditionOutputPicker(kind: string, options: SegmentOption[]) {
    if (options.length > 0) {
      Select(options.map((option: SegmentOption): SelectOption => ({ value: option.label })))
        .width('100%').value(this.taskEditorConditionOutputLabel(kind, options))
        .accessibilityText('引用步骤输出')
        .onSelect((index: number): void => {
          const option = options[index];
          if (option) {
            if (kind === 'break') { this.breakLeftDraft = option.value; }
            else { this.conditionLeftDraft = option.value; }
          }
        })
    }
  }

`;

export function applyTaskEditorCondition(page) {
  return applyPatches(page, [[
    `  @Builder ConditionEditor(kind: string, label: string) {
    Column() {
      this.FieldLabel(label)
      TextInput({ placeholder: '\${steps.2.output.response}',`,
    conditionOutputPicker + `  @Builder ConditionEditor(kind: string, label: string) {
    Column() {
      this.FieldLabel(label)
      this.TaskEditorConditionOutputPicker(kind, this.taskEditorConditionOutputChoices(kind))
      TextInput({ placeholder: '输入数值、文字或变量表达式',`,
  ]]);
}
