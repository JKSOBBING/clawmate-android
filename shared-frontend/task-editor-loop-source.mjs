import { applyPatches } from './source-patches.mjs';

const loopEditor = `  @Builder LoopEditor() {
    Column() {
      this.FieldLabel('循环方式')
      Flex({ wrap: FlexWrap.Wrap }) {
        ForEach(['固定次数', '条件成立时停止'], (label: string, index: number): void => {
          Button(label, { type: ButtonType.Normal }).height(44).padding({ left: 10, right: 10 })
            .fontSize(13).borderRadius(8).margin({ right: 6, bottom: 6 })
            .fontColor((index === 1) === this.loopConditionModeDraft ?
              $r('app.color.ui_text_on_fill') : $r('app.color.ui_text_primary'))
            .backgroundColor((index === 1) === this.loopConditionModeDraft ?
              $r('app.color.ui_accent_blue') : $r('app.color.ui_surface_soft'))
            .accessibilityText(label + ((index === 1) === this.loopConditionModeDraft ? '，已选中' : ''))
            .onClick((): void => { this.setTaskEditorLoopMode(index === 1); })
        }, (label: string): string => label)
      }.width('100%')
      if (this.loopConditionModeDraft) {
        this.FieldLabelTop('最多次数')
        TextInput({ placeholder: '10', text: this.loopMaxTimesDraft })
          .width('100%').height(44).fontSize(13).fontColor($r('app.color.ui_text_primary'))
          .placeholderColor($r('app.color.ui_text_placeholder')).caretColor($r('app.color.ui_accent_blue'))
          .backgroundColor(AppTheme.inputBackground()).borderRadius(8).padding({ left: 10, right: 10 })
          .accessibilityText('最多次数').onChange((value: string): void => { this.loopMaxTimesDraft = value; })
        this.ConditionEditor('break', '退出条件')
      } else {
        this.FieldLabelTop('固定次数')
        TextInput({ placeholder: '3', text: this.loopTimesDraft })
          .width('100%').height(44).fontSize(13).fontColor($r('app.color.ui_text_primary'))
          .placeholderColor($r('app.color.ui_text_placeholder')).caretColor($r('app.color.ui_accent_blue'))
          .backgroundColor(AppTheme.inputBackground()).borderRadius(8).padding({ left: 10, right: 10 })
          .accessibilityText('固定次数').onChange((value: string): void => { this.loopTimesDraft = value; })
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

`;

const loopMethods = `  private setTaskEditorLoopMode(conditional: boolean): void {
    if (conditional === this.loopConditionModeDraft) { return; }
    if (conditional) {
      if (this.loopMaxTimesDraft.trim().length === 0) { this.loopMaxTimesDraft = '10'; }
      // Equal blank operands would stop after the first iteration.
      if (this.breakLeftDraft.trim().length === 0 && this.breakRightDraft.trim().length === 0) {
        this.breakRightDraft = 'true';
      }
    } else if (this.loopTimesDraft.trim().length === 0) {
      this.loopTimesDraft = '3';
    }
    this.loopConditionModeDraft = conditional;
  }

  private taskEditorLoopSummary(conditional: boolean, count: string): string {
    if (conditional) {
      return count.length > 0 ? '最多 ' + count + ' 次 · 条件成立时停止' : '条件成立时停止';
    }
    return count.length > 0 ? '固定 ' + count + ' 次' : '固定次数';
  }

  private applyTaskEditorLoopDraft(path: string, step: WorkflowStep): void {
    const wasConditional = this.loopUsesBreakCondition(step);
    const countBefore = this.valueText((step.max_times ?? step.times) as WorkflowJsonValue);
    if (!this.loopConditionModeDraft) {
      if (wasConditional || this.loopTimesDraft.trim() !== countBefore.trim()) {
        this.assignNumberOrTextToStep(step, 'times', this.loopTimesDraft);
        step.max_times = undefined;
        step.break_if = undefined;
      }
      return;
    }
    if (!wasConditional || this.loopMaxTimesDraft.trim() !== countBefore.trim()) {
      step.times = undefined;
      this.assignNumberOrTextToStep(step, 'max_times', this.loopMaxTimesDraft);
    }
    if (!wasConditional || this.breakLeftDraft !== this.valueText(step.break_if?.left) ||
      this.breakOperatorDraft !== (step.break_if?.operator || '==') ||
      this.breakRightDraft !== this.valueText(step.break_if?.right)) {
      this.writeConditionAtPath(path, 'break', this.breakLeftDraft, this.breakOperatorDraft, this.breakRightDraft);
    }
  }

`;

export function applyTaskEditorLoop(page) {
  return applyPatches(page, [
    ["  @State loopTimesDraft: string = '';", `  @State private loopConditionModeDraft: boolean = false;
  @State loopTimesDraft: string = '';`],
    ["    this.loopTimesDraft = '';", `    this.loopConditionModeDraft = false;
    this.loopTimesDraft = '';`],
    [`    this.loopTimesDraft = this.valueText(step.times as WorkflowJsonValue);
    this.loopMaxTimesDraft = this.valueText(step.max_times as WorkflowJsonValue);`, `    this.loopConditionModeDraft = this.loopUsesBreakCondition(step);
    const loopCount = this.valueText((step.max_times ?? step.times) as WorkflowJsonValue);
    this.loopTimesDraft = this.loopConditionModeDraft ? this.valueText(step.times as WorkflowJsonValue) : loopCount;
    this.loopMaxTimesDraft = this.loopConditionModeDraft ? loopCount : this.valueText(step.max_times as WorkflowJsonValue);`],
    [`      this.loopTimesDraft, this.loopMaxTimesDraft, this.conditionLeftDraft, this.conditionOperatorDraft,
      this.conditionRightDraft, this.breakLeftDraft, this.breakOperatorDraft, this.breakRightDraft,`, `      String(this.loopConditionModeDraft), this.loopConditionModeDraft ? '' : this.loopTimesDraft,
      this.loopConditionModeDraft ? this.loopMaxTimesDraft : '', this.conditionLeftDraft, this.conditionOperatorDraft,
      this.conditionRightDraft, this.loopConditionModeDraft ? this.breakLeftDraft : '',
      this.loopConditionModeDraft ? this.breakOperatorDraft : '', this.loopConditionModeDraft ? this.breakRightDraft : '',`],
    [/^    \} else if \(step\.type === 'loop'\) \{\n      if \(this\.loopUsesBreakCondition\(step\)\) \{[\s\S]*?(?=^    \} else if \(step\.type === 'if'\) \{)/m,
      `    } else if (step.type === 'loop') {
      this.applyTaskEditorLoopDraft(path, step);
`],
    [/^  private selectedLoopUsesBreakCondition\(\): boolean \{\n    return this\.loopUsesBreakCondition\(this\.selectedStep\(\)\);\n  \}\n\n/m,
      loopMethods],
    ["return this.loopUsesBreakCondition(step) ? 'Until 循环' : 'For 循环';", "return '循环';"],
    [`      if (this.loopUsesBreakCondition(step)) {
        return '最多 ' + String(step.max_times || 0) + ' 次，满足条件后退出';
      }
      return '重复 ' + String(step.times || 0) + ' 次';`,
      `      return this.taskEditorLoopSummary(this.loopUsesBreakCondition(step), String(step.max_times ?? step.times ?? ''));`],
    ['  private taskEditorNodeDetails(item: FlowRenderItem): string {', `  private taskEditorNodeDetails(item: FlowRenderItem): string {
    if (item.step.type === 'loop' && this.selectedPath === item.path) {
      const conditional = this.loopConditionModeDraft;
      const count = conditional ? this.loopMaxTimesDraft : this.loopTimesDraft;
      return this.taskEditorLoopSummary(conditional, count.trim());
    }`],
    [/^  @Builder LoopEditor\([\s\S]*?(?=^  @Builder GraphEditorPanel\()/m, loopEditor],
  ]);
}
