import Bridge from '@arkui-x.bridge';
import { JSON as ArkJSON } from '@kit.ArkTS';
import { AppTheme } from '../utils/AppTheme';
import { TaskSettingsDialog } from './TaskSettingsDialog';
import { WorkflowConditionChoice } from '../utils/WorkflowConditionChoices';
import { WorkflowSwipeConfig } from '../platform/WorkflowSwipeConfig';
import { WorkflowFormCatalog, WorkflowFormField, WorkflowFormOption } from '../utils/WorkflowFormCatalog';
import { showToastSafely } from '../utils/PromptSafe';
import { formDisplayValue, formFieldVisible, formNeedsJson, initialFormValue, parseFormCoordinates,
  parseFormNumber, readFormValue, writeFormValue } from '../utils/WorkflowFormValues';
import { isWorkflowTaskInputOperation, workflowStepTaskInputs, workflowTaskInputError,
  workflowTaskInputLimit, WORKFLOW_TASK_INPUT_MAX_LENGTH } from '../utils/WorkflowTaskInputs';
import { WorkflowCondition, WorkflowJsonMap, WorkflowJsonValue, WorkflowStep, WorkflowTaskInput } from '../utils/WorkflowTypes';

interface InstalledApp {
  label: string;
  packageName: string;
}

const REGION_LABELS: string[] = ['左', '上', '右', '下'];
const INTERVAL_LABELS: string[] = ['最小', '最大'];

@Component
struct FormInstalledAppIcon {
  @Prop @Watch('onPackageChanged') packageName: string = '';
  @Prop iconSize: number = 38;
  @Prop loadImmediately: boolean = false;
  @State private uri: string = '';
  private requestedPackage: string = '';
  private request: number = 0;
  private visible: boolean = false;

  aboutToAppear(): void { if (this.loadImmediately) { this.loadIcon(); } }
  aboutToDisappear(): void {
    this.request++;
    this.visible = false;
    this.requestedPackage = '';
  }

  private onPackageChanged(): void {
    this.request++;
    this.requestedPackage = '';
    this.uri = '';
    if (this.loadImmediately || this.visible) { this.loadIcon(); }
  }

  private async loadIcon(): Promise<void> {
    const packageName = this.packageName;
    if (!packageName || this.requestedPackage === packageName) { return; }
    this.requestedPackage = packageName;
    const request = ++this.request;
    try {
      const uri = await Bridge.createBridge('ClawMatePlatform').callMethod('taskAppIcon', packageName) as string;
      if (request === this.request) { this.uri = uri || ''; }
    } catch (_error) {
      // Keep the placeholder when Android cannot load this app's icon.
    }
  }

  build() {
    Stack() {
      if (this.uri) {
        Image(this.uri).width('100%').height('100%').borderRadius(9).objectFit(ImageFit.Contain)
          .onError((): void => { this.uri = ''; })
      } else {
        SymbolGlyph($r('sys.symbol.rectangle_stack')).fontSize(18)
          .fontColor([$r('app.color.ui_accent_blue')])
      }
    }
    .width(this.iconSize).height(this.iconSize).flexShrink(0).borderRadius(9)
    .backgroundColor($r('app.color.ui_surface_soft')).accessibilityLevel('no')
    .onVisibleAreaChange([0.0], (visible: boolean): void => {
      this.visible = visible;
      if (visible) { this.loadIcon(); }
    })
  }
}

@Component
export struct WorkflowNodeForm {
  @Prop schemaType: string = '';
  @Prop @Watch('acceptNode') nodeJson: string = '{}';
  @Prop @Watch('selectNode') bindingKey: string = '';
  @Prop conditionChoices: WorkflowConditionChoice[] = [];
  @Prop availableTaskInputs: WorkflowTaskInput[] = [];
  @Prop reservedTaskInputKeys: string[] = [];
  @Prop protectedTaskInputKeys: string[] = [];
  onNodeChange: (json: string) => void = (_json: string): void => {};
  onValidityChange: (message: string) => void = (_message: string): void => {};

  @State private values: WorkflowJsonMap = {};
  @State private drafts: Record<string, string> = {};
  @State private errors: Record<string, string> = {};
  @State private advanced: boolean = false;
  @State private openGroups: string[] = [];
  @State private apps: InstalledApp[] = [];
  @State private appPicker: string = '';
  @State private appPickerOpen: boolean = false;
  @State private appMessage: string = '';
  @State private manualPackagePath: string = '';
  @State private numericTextPath: string = '';
  @State private taskInputEditorOpen: boolean = false;
  @State private taskInputLabel: string = '';
  @State private taskInputRequired: boolean = true;
  @State private taskInputDefault: string = '';
  @State private taskInputMessage: string = '';
  @State private editingTaskInputKey: string = '';
  private selectionPath: string = '';
  private selectionStart: number = 0;
  private selectionEnd: number = 0;
  private appRequest: number = 0;
  private fixedLoopTimes?: WorkflowJsonValue;
  private conditionalLoopTimes?: WorkflowJsonValue;
  private loopExitCondition?: WorkflowJsonValue;
  private lastJson: string = '';

  aboutToAppear(): void { this.selectNode(); }
  aboutToDisappear(): void { this.appRequest++; }

  private formFields(): WorkflowFormField[] { return WorkflowFormCatalog.fieldsFor(this.schemaType); }

  private selectNode(): void {
    this.advanced = false;
    this.openGroups = [];
    this.closeAppPicker();
    this.manualPackagePath = '';
    this.numericTextPath = '';
    this.taskInputEditorOpen = false;
    this.selectionPath = '';
    this.fixedLoopTimes = undefined;
    this.conditionalLoopTimes = undefined;
    this.loopExitCondition = undefined;
    this.lastJson = '';
    this.values = {};
    this.drafts = {};
    this.errors = {};
    this.acceptNode();
  }

  private acceptNode(): void {
    if (this.nodeJson === this.lastJson) { return; }
    this.lastJson = this.nodeJson;
    this.values = this.nodeJson ? ArkJSON.parse(this.nodeJson) as WorkflowJsonMap : {};
    this.drafts = {};
    this.errors = {};
    this.onValidityChange('');
  }

  private visibleFields(advanced: boolean): WorkflowFormField[] {
    return this.formFields().filter((field: WorkflowFormField): boolean =>
      (field.advanced === true) === advanced && formFieldVisible(field, this.values) &&
      this.editorFieldVisible(field.key));
  }

  private editorFieldVisible(key: string): boolean {
    if (key === 'name') { return false; }
    if (this.schemaType === 'loop') {
      if (key === 'times') { return !this.isConditionalLoop(); }
      if (key === 'max_times' || key === 'break_if') { return this.isConditionalLoop(); }
    }
    const mode = this.value('operation_mode');
    if (this.schemaType === 'gui_task' && this.value('action') === 'gui_operation' &&
      (mode === 'swipe' || mode === 'wait' || mode === 'position')) {
      return key !== 'task_description' && key !== 'allow_text_input' && key !== 'ready_text' &&
        key !== 'conversation_title';
    }
    return true;
  }

  private isConditionalLoop(): boolean { return this.has('max_times') || this.has('break_if'); }

  private configureLoop(conditional: boolean): void {
    if (conditional === this.isConditionalLoop()) { return; }
    const times = this.formFields().find((field: WorkflowFormField): boolean => field.key === 'times');
    const max = this.formFields().find((field: WorkflowFormField): boolean => field.key === 'max_times');
    const condition = this.formFields().find((field: WorkflowFormField): boolean => field.key === 'break_if');
    if (!times || !max || !condition) { return; }
    if (conditional) {
      this.fixedLoopTimes = this.value('times');
      this.values = writeFormValue(this.values, 'times', undefined);
      this.values = writeFormValue(this.values, 'max_times', this.conditionalLoopTimes ?? initialFormValue(max));
      this.values = writeFormValue(this.values, 'break_if', this.loopExitCondition ?? initialFormValue(condition));
    } else {
      this.conditionalLoopTimes = this.value('max_times');
      this.loopExitCondition = this.value('break_if');
      this.values = writeFormValue(this.values, 'max_times', undefined);
      this.values = writeFormValue(this.values, 'break_if', undefined);
      this.values = writeFormValue(this.values, 'times', this.fixedLoopTimes ?? initialFormValue(times));
    }
    for (const key of ['times', 'max_times', 'break_if']) {
      this.drafts = this.copyExcept(this.drafts, key);
      this.errors = this.copyExcept(this.errors, key);
    }
    this.publishValues();
  }

  private fieldKey(field: WorkflowFormField): string {
    return field.key + (field.when ? ':' + field.when.key + ':' + field.when.values.join(',') : '');
  }

  private value(path: string): WorkflowJsonValue | undefined { return readFormValue(this.values, path); }
  private arrayValues(path: string): WorkflowJsonValue[] {
    const value = this.value(path);
    return Array.isArray(value) ? value as WorkflowJsonValue[] : [];
  }
  private arraySize(path: string): number { return this.arrayValues(path).length; }
  private indices(path: string): number[] {
    return this.arrayValues(path).map((_v: WorkflowJsonValue, i: number): number => i);
  }

  private has(path: string): boolean { return this.value(path) !== undefined; }

  private foldable(field: WorkflowFormField, arrayItem: boolean): boolean {
    return !arrayItem && !field.required && (field.kind === 'object' || field.kind === 'array');
  }

  private toggleGroup(path: string): void {
    this.openGroups = this.openGroups.includes(path) ?
      this.openGroups.filter((item: string): boolean => item !== path) : this.openGroups.concat([path]);
  }

  private textValue(field: WorkflowFormField, path: string): string {
    const draft = this.drafts[path];
    return draft ?? formDisplayValue(this.value(path), formNeedsJson(field, this.value(path)));
  }

  private copyExcept(map: Record<string, string>, path: string): Record<string, string> {
    const result: Record<string, string> = {};
    for (const key of Object.keys(map)) {
      if (key !== path && !key.startsWith(path + '.')) { result[key] = map[key]; }
    }
    return result;
  }

  private activePath(path: string): boolean {
    const keys = path.split('.');
    if (!this.editorFieldVisible(keys[0])) { return false; }
    let fields = this.formFields();
    let field: WorkflowFormField | undefined;
    for (const key of keys) {
      if (field?.kind === 'array') { field = field.item; }
      else { field = fields.find((entry: WorkflowFormField): boolean => entry.key === key &&
        formFieldVisible(entry, this.values)); }
      if (!field || !formFieldVisible(field, this.values)) { return false; }
      fields = field.fields ?? [];
    }
    return true;
  }

  private reportErrors(): void {
    const first = Object.keys(this.errors).find((key: string): boolean => this.activePath(key));
    this.onValidityChange(first ? this.errors[first] : '');
  }

  private setValue(path: string, value: WorkflowJsonValue | undefined, clearErrors: boolean = true): void {
    const previous = this.values;
    this.values = writeFormValue(previous, path, value);
    this.updateGeneratedSwipe(path, value, previous);
    for (const field of this.formFields()) {
      if (field.when?.key === path && formFieldVisible(field, previous) !== formFieldVisible(field, this.values)) {
        this.drafts = this.copyExcept(this.drafts, field.key);
        this.errors = this.copyExcept(this.errors, field.key);
      }
    }
    if (clearErrors) { this.errors = this.copyExcept(this.errors, path); }
    this.publishValues();
  }

  private updateGeneratedSwipe(path: string, value: WorkflowJsonValue | undefined, previous: WorkflowJsonMap): void {
    const basis = previous['swipe_basis'];
    if (previous['action'] !== 'gui_operation' || previous['operation_mode'] !== 'swipe' ||
      typeof basis !== 'string' || !WorkflowSwipeConfig.isGeneratedBasis(basis) ||
      previous[path] === value) { return; }
    const coordinates = ['start_x', 'start_y', 'end_x', 'end_y'];
    if (path === 'direction') {
      const derivedFields = coordinates.concat('swipe_basis');
      if (!basis.endsWith(':duration')) { derivedFields.push('duration_ms'); }
      for (const key of derivedFields) {
        this.values = writeFormValue(this.values, key, undefined);
        this.drafts = this.copyExcept(this.drafts, key);
        this.errors = this.copyExcept(this.errors, key);
      }
    } else if (path === 'duration_ms') {
      const automatic = basis.replace(/:duration$/, '');
      this.values = writeFormValue(this.values, 'swipe_basis', value === undefined ? automatic : automatic + ':duration');
    } else if (coordinates.includes(path)) {
      this.values = writeFormValue(this.values, 'swipe_basis', undefined);
    }
  }

  private publishValues(): void {
    this.lastJson = ArkJSON.stringify(this.values);
    this.reportErrors();
    this.onNodeChange(this.lastJson);
  }

  private reset(path: string, value: WorkflowJsonValue | undefined): void {
    this.drafts = this.copyExcept(this.drafts, path);
    this.setValue(path, value);
  }

  private configure(field: WorkflowFormField, path: string): void {
    if ((field.kind === 'object' || field.kind === 'array') && !this.openGroups.includes(path)) {
      this.openGroups = this.openGroups.concat([path]);
    }
    this.reset(path, initialFormValue(field));
  }

  private invalid(path: string, field: WorkflowFormField, reason: string): void {
    const next = this.copyExcept(this.errors, path);
    next[path] = field.label + ' · ' + reason;
    this.errors = next;
    this.reportErrors();
  }

  private remember(path: string, raw: string): void {
    const next = this.copyExcept(this.drafts, path);
    next[path] = raw;
    this.drafts = next;
  }

  private editText(field: WorkflowFormField, path: string, raw: string): void {
    this.remember(path, raw);
    const json = formNeedsJson(field, this.value(path));
    if (!field.required && raw.length === 0 && (field.kind === 'number' || json) &&
      !/^\d+$/.test(path.split('.').pop() ?? '')) {
      this.reset(path, undefined);
      return;
    }
    try {
      let value: WorkflowJsonValue;
      if (json) { value = ArkJSON.parse(raw) as WorkflowJsonValue; }
      else if (field.kind === 'number') { value = parseFormNumber(field, raw); }
      else { value = raw; }
      if (field.required && typeof value === 'string' && !value.trim()) {
        this.invalid(path, field, '请填写此项');
        return;
      }
      if (typeof value === 'string' && !json && field.kind !== 'number' &&
        field.max !== undefined && value.length > field.max) {
        this.invalid(path, field, '最多 ' + field.max + ' 个字符');
        return;
      }
      this.setValue(path, value);
    } catch (err) {
      this.invalid(path, field, json ? '请输入有效 JSON' : (err as Error).message);
    }
  }

  private naturalConditionText(path: string): string {
    const value = this.value(path);
    const condition = value && typeof value === 'object' ? value as WorkflowCondition : undefined;
    return condition?.type === 'natural_language' ? condition.text ?? '' : '';
  }

  private editNaturalCondition(path: string, raw: string): void {
    const condition: WorkflowJsonMap = {};
    condition['type'] = 'natural_language';
    condition['text'] = raw;
    this.setValue(path, condition);
  }

  private legacyConditionText(path: string): string {
    const value = this.value(path);
    if (value === undefined || value === null) { return ''; }
    if (typeof value === 'boolean') { return value ? '始终成立' : '始终不成立'; }
    if (typeof value === 'string') { return '根据' + this.conditionOperand(value) + '判断'; }
    const condition = value as WorkflowCondition;
    if (condition.type === 'natural_language') { return ''; }
    const labels: Record<string, string> = { '==': '等于', '!=': '不等于', 'contains': '包含',
      'not_contains': '不包含', '<': '小于', '>': '大于', '<=': '小于或等于', '>=': '大于或等于' };
    return this.conditionOperand(condition.left) + (labels[condition.operator || '=='] || '与以下内容比较') +
      this.conditionOperand(condition.right);
  }

  private conditionOperand(value: WorkflowJsonValue | undefined): string {
    if (value === '' || value === undefined || value === null) { return '空值'; }
    if (typeof value === 'boolean') { return value ? '成立' : '不成立'; }
    const reference = this.conditionChoices.find((choice: WorkflowConditionChoice): boolean => choice.value === value);
    if (reference) { return reference.label.replace(/ #[^ ]+ · /, '的'); }
    if (value === '${loop.index}') { return '当前循环次数'; }
    if (typeof value === 'string' && value.includes('${')) { return '工作流变量'; }
    return formDisplayValue(value, false);
  }

  private coordinateValue(path: string, index: number): string {
    return this.drafts[path + '.' + index] ?? String(this.arrayValues(path)[index] ?? '');
  }

  private editCoordinate(field: WorkflowFormField, path: string, index: number, raw: string): void {
    this.remember(path + '.' + index, raw);
    const coords = this.indices(path).map((i: number): string => this.coordinateValue(path, i));
    try { this.setValue(path, parseFormCoordinates(field.kind, coords)); }
    catch (err) { this.invalid(path, field, (err as Error).message); }
  }

  private removeItem(path: string, index: number): void {
    // Drop drafts for the removed row and shift the remaining draft/error paths
    // alongside their values, so a partially entered field stays with its row.
    this.drafts = this.shiftRows(this.drafts, path, index);
    this.errors = this.shiftRows(this.errors, path, index);
    this.openGroups = this.openGroups.filter((group: string): boolean => !group.startsWith(path + '.'));
    this.setValue(path + '.' + index, undefined, false);
  }

  private shiftRows(map: Record<string, string>, path: string, removed: number): Record<string, string> {
    const result: Record<string, string> = {};
    for (const key of Object.keys(map)) {
      if (!key.startsWith(path + '.')) { result[key] = map[key]; continue; }
      const parts = key.substring(path.length + 1).split('.');
      const index = Number(parts[0]);
      if (index === removed) { continue; }
      if (index > removed) { parts[0] = String(index - 1); }
      result[path + '.' + parts.join('.')] = map[key];
    }
    return result;
  }

  private async chooseApp(path: string): Promise<void> {
    this.appPicker = path;
    this.appPickerOpen = true;
    this.appMessage = '';
    const request = ++this.appRequest;
    try {
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('guiCollectionApps') as string;
      if (request !== this.appRequest) { return; }
      this.apps = ArkJSON.parse(raw) as InstalledApp[];
      this.appMessage = this.apps.length ? '' : '没有可选择的应用，可直接输入包名';
    } catch (_error) {
      if (request === this.appRequest) {
        this.apps = [];
        this.appMessage = '读取失败，可直接输入包名';
      }
    }
  }

  private closeAppPicker(): void {
    this.appRequest++;
    this.appPickerOpen = false;
    this.appPicker = '';
    this.appMessage = '';
  }

  private choosePackage(app: InstalledApp): void {
    const path = this.appPicker;
    if (!this.appPickerOpen || !this.activePath(path)) { return; }
    this.closeAppPicker();
    this.reset(path, app.packageName);
  }

  private packageName(path: string): string {
    const value = this.value(path);
    return typeof value === 'string' ? value : '';
  }

  private packageLabel(path: string): string {
    const name = this.packageName(path);
    return this.apps.find((app: InstalledApp): boolean => app.packageName === name)?.label || name || '选择已安装的应用';
  }

  private isSelectedOption(field: WorkflowFormField, path: string, option: WorkflowFormOption): boolean {
    return (this.value(path) ?? field.initial) === option.value;
  }

  private fixedPageLimit(field: WorkflowFormField, path: string): number {
    const value = this.value(path);
    const initial = typeof field.initial === 'number' ? field.initial : field.min ?? 1;
    return Math.min(field.max ?? initial, Math.max(field.min ?? initial, typeof value === 'number' ? value : initial));
  }

  private ownsTaskInputs(): boolean {
    return isWorkflowTaskInputOperation(this.values as Object as WorkflowStep);
  }

  private declaredTaskInputs(): WorkflowTaskInput[] {
    return workflowStepTaskInputs(this.values as Object as WorkflowStep);
  }

  private taskInputChoices(): WorkflowTaskInput[] {
    const fields = new Map<string, WorkflowTaskInput>();
    for (const field of this.declaredTaskInputs().concat(this.availableTaskInputs)) {
      if (!fields.has(field.key)) { fields.set(field.key, field); }
    }
    return Array.from(fields.values());
  }

  private nextTaskInputKey(): string {
    const keys = this.taskInputChoices().map((field: WorkflowTaskInput): string => field.key)
      .concat(this.reservedTaskInputKeys);
    let suffix = 1;
    while (keys.includes('text_input_' + suffix.toString())) { suffix++; }
    return 'text_input_' + suffix.toString();
  }

  private taskInputReference(key: string): string { return '$' + '{context.' + key + '}'; }

  private taskInputLine(field: WorkflowTaskInput): string {
    return field.label + '：' + this.taskInputReference(field.key);
  }

  private taskInputMenu(field: WorkflowFormField, path: string): MenuElement[] {
    return this.taskInputChoices().map((input: WorkflowTaskInput): MenuElement => ({
      value: input.label, action: (): void => { this.insertTaskInputReference(field, path, input.key); }
    }));
  }

  private hasTaskInputMenu(path: string): boolean {
    return this.ownsTaskInputs() && this.taskInputChoices().length > 0 &&
      (path === 'task_description' || path === 'ready_text' || path === 'conversation_title');
  }

  private rememberTaskInputSelection(path: string, start: number, end: number): void {
    if (path !== 'task_description' && path !== 'ready_text' && path !== 'conversation_title') { return; }
    this.selectionPath = path;
    this.selectionStart = start;
    this.selectionEnd = end;
  }

  private insertTaskInputReference(field: WorkflowFormField, path: string, key: string): void {
    const text = this.textValue(field, path);
    const token = this.taskInputReference(key);
    const start = this.selectionPath === path ? Math.min(this.selectionStart, text.length) : text.length;
    const end = this.selectionPath === path ? Math.min(this.selectionEnd, text.length) : text.length;
    this.editText(field, path, text.slice(0, start) + token + text.slice(end));
    this.selectionPath = '';
  }

  private openTaskInputEditor(input?: WorkflowTaskInput): void {
    this.editingTaskInputKey = input?.key ?? '';
    this.taskInputLabel = input?.label ?? '';
    this.taskInputRequired = input ? input.required === true : true;
    this.taskInputDefault = input?.default_value ?? '';
    this.taskInputMessage = '';
    this.taskInputEditorOpen = true;
  }

  private taskInputDefaultLimit(): number {
    const current = this.declaredTaskInputs().find((input: WorkflowTaskInput): boolean =>
      input.key === this.editingTaskInputKey);
    return current ? workflowTaskInputLimit(current) : WORKFLOW_TASK_INPUT_MAX_LENGTH;
  }

  private saveTaskInput(): void {
    const label = this.taskInputLabel.trim();
    if (!label) { return; }
    const inputs = this.declaredTaskInputs();
    const previous = inputs.find((input: WorkflowTaskInput): boolean => input.key === this.editingTaskInputKey);
    const input: WorkflowTaskInput = { key: previous?.key ?? this.nextTaskInputKey(), label,
      required: this.taskInputRequired };
    const defaultValue = this.taskInputDefault.trim();
    if (defaultValue) {
      const error = workflowTaskInputError(input, defaultValue);
      if (error) { this.taskInputMessage = error; return; }
      input.default_value = defaultValue;
    }

    const description = this.formFields().find((field: WorkflowFormField): boolean => field.key === 'task_description');
    if (description) {
      const text = this.textValue(description, 'task_description');
      const line = this.taskInputLine(input);
      const next = previous ?
        text.split('\n').map((row: string): string => row === this.taskInputLine(previous) ? line : row).join('\n') :
        (text.trimEnd().length > 0 ? text.trimEnd() + '\n' + line : line);
      if (next !== text && (description.max === undefined || next.length <= description.max)) {
        this.values = writeFormValue(this.values, 'task_description', next);
        this.drafts = this.copyExcept(this.drafts, 'task_description');
        this.errors = this.copyExcept(this.errors, 'task_description');
      } else if (!previous && next !== text) {
        showToastSafely('操作说明已满，可在说明中手动插入引用');
      }
    }
    this.taskInputEditorOpen = false;
    this.setValue('task_inputs', previous ? inputs.map((field: WorkflowTaskInput): WorkflowTaskInput =>
      field.key === input.key ? input : field) : inputs.concat([input]));
  }

  private removeTaskInput(input: WorkflowTaskInput): void {
    const description = this.formFields().find((field: WorkflowFormField): boolean => field.key === 'task_description');
    const text = description ? this.textValue(description, 'task_description') : '';
    const next = text.split('\n').filter((row: string): boolean => row !== this.taskInputLine(input)).join('\n');
    const token = this.taskInputReference(input.key);
    if (this.protectedTaskInputKeys.includes(input.key) || next.includes(token) ||
      Object.keys(this.values).some((key: string): boolean => key !== 'task_inputs' && key !== 'task_description' &&
        ArkJSON.stringify(this.values[key]).includes(token))) {
      showToastSafely('请先移除流程中对「' + input.label + '」的引用');
      return;
    }
    if (next !== text) {
      this.values = writeFormValue(this.values, 'task_description', next);
      this.drafts = this.copyExcept(this.drafts, 'task_description');
      this.errors = this.copyExcept(this.errors, 'task_description');
    }
    const inputs = this.declaredTaskInputs().filter((field: WorkflowTaskInput): boolean => field.key !== input.key);
    this.setValue('task_inputs', inputs);
  }

  @Builder SmallButton(label: string | (() => string), tap: () => void, destructive: boolean = false,
    height: number = 36) {
    Button(typeof label === 'string' ? label : label(), { type: ButtonType.Normal })
      .height(height).fontSize(12).padding({ left: 6, right: 6 }).borderRadius(8)
      .fontColor(destructive ? $r('app.color.ui_accent_red') : $r('app.color.ui_accent_blue'))
      .backgroundColor(Color.Transparent).onClick(tap)
  }

  @Builder TextEditor(field: WorkflowFormField, path: string) {
    if (field.kind === 'multiline' || formNeedsJson(field, this.value(path))) {
      TextArea({ text: this.textValue(field, path), placeholder: formNeedsJson(field, this.value(path)) ? 'JSON' : '' })
        .width('100%').height(86).fontSize(14).fontColor($r('app.color.ui_text_primary'))
        .placeholderColor($r('app.color.ui_text_placeholder')).caretColor($r('app.color.ui_accent_blue'))
        .padding({ left: 12, right: 12, top: 10, bottom: 10 }).borderRadius(12)
        .backgroundColor(AppTheme.inputBackground()).accessibilityText(field.label)
        .onChange((raw: string) => { this.editText(field, path, raw); })
        .onTextSelectionChange((start: number, end: number) => { this.rememberTaskInputSelection(path, start, end); })
    } else {
      TextInput({ text: this.textValue(field, path), placeholder: field.allowVariable ? '整数或工作流变量' :
        (path === 'seconds' || path === 'duration_ms') && typeof field.initial === 'number' ? String(field.initial) : '' })
        .width('100%').height(42).fontSize(14).fontColor($r('app.color.ui_text_primary'))
        .placeholderColor($r('app.color.ui_text_placeholder')).caretColor($r('app.color.ui_accent_blue'))
        .padding({ left: 12, right: 12 }).borderRadius(12)
        .backgroundColor(AppTheme.inputBackground()).accessibilityText(field.label)
        .onChange((raw: string) => { this.editText(field, path, raw); })
        .onTextSelectionChange((start: number, end: number) => { this.rememberTaskInputSelection(path, start, end); })
    }
  }

  @Builder private TaskInputsPanel() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Column({ space: 3 }) {
          Text('任务输入').fontSize(14).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
          Text('在「任务信息」中填写').fontSize(11).fontColor($r('app.color.ui_text_secondary'))
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Button('＋ 添加文本框', { type: ButtonType.Normal }).height(36).fontSize(12).flexShrink(0)
          .padding({ left: 7, right: 7 }).borderRadius(8).fontColor($r('app.color.ui_accent_blue'))
          .backgroundColor($r('app.color.ui_soft_blue')).onClick((): void => { this.openTaskInputEditor(); })
          .bindContentCover($$this.taskInputEditorOpen, this.TaskInputDialog(),
            { modalTransition: ModalTransition.NONE, enableSafeArea: true })
      }.width('100%')
      ForEach(this.declaredTaskInputs(), (input: WorkflowTaskInput) => {
        Divider().strokeWidth(1).color($r('app.color.ui_border'))
        Row({ space: 4 }) {
          Text(input.label).fontSize(14).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          if (input.required) {
            Text('必填').fontSize(11).fontColor($r('app.color.ui_text_secondary'))
              .padding({ left: 5, right: 5, top: 2, bottom: 2 }).flexShrink(0)
              .backgroundColor($r('app.color.ui_surface_muted')).borderRadius(5)
          }
          this.SmallButton('编辑', () => { this.openTaskInputEditor(input); }, false, 34)
          this.SmallButton('移除', () => { this.removeTaskInput(input); }, true, 34)
        }.width('100%')
      }, (input: WorkflowTaskInput): string => this.bindingKey + '/' + input.key + '/' +
        input.label + '/' + String(input.required) + '/' + (input.default_value ?? ''))
    }.width('100%').padding(10).backgroundColor($r('app.color.ui_surface_soft'))
      .border({ width: 1, color: $r('app.color.ui_border') }).borderRadius(12)
  }

  @Builder private TaskInputDialog() {
    TaskSettingsDialog({
      title: this.editingTaskInputKey.length > 0 ? '编辑任务输入' : '添加文本框',
      onClose: (): void => { this.taskInputEditorOpen = false; },
      contentBuilder: (): void => { this.TaskInputDialogFields(); }
    })
  }

  @Builder private TaskInputDialogFields() {
    Column({ space: 8 }) {
      this.TaskInputTextBox('显示名称', '例如：搜索关键词', this.taskInputLabel, 48,
        (value: string): void => { this.taskInputLabel = value; })
      this.TaskInputTextBox('默认值（可选）', '用户未配置时使用', this.taskInputDefault, this.taskInputDefaultLimit(),
        (value: string): void => { this.taskInputDefault = value; this.taskInputMessage = ''; })
      Row() {
        Text('必填').fontSize(14).fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.taskInputRequired })
          .selectedColor($r('app.color.ui_accent_blue')).accessibilityText('必填')
          .onChange((required: boolean): void => { this.taskInputRequired = required; })
      }.width('100%').height(42)
      if (this.taskInputMessage) {
        Text(this.taskInputMessage).fontSize(12).fontColor($r('app.color.ui_accent_red')).width('100%')
      }
      Button('保存', { type: ButtonType.Capsule }).width('100%').height(44)
        .fontColor($r('app.color.ui_text_on_fill')).backgroundColor($r('app.color.ui_accent_blue'))
        .enabled(this.taskInputLabel.trim().length > 0).onClick((): void => { this.saveTaskInput(); })
    }.width('100%')
  }

  @Builder private TaskInputTextBox(label: string, placeholder: string, value: string, limit: number,
    onChange: (raw: string) => void) {
    Text(label).fontSize(13).fontColor($r('app.color.ui_text_secondary')).width('100%')
    TextInput({ text: value, placeholder: placeholder }).maxLength(limit).width('100%').height(42)
      .fontSize(14).fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
      .caretColor($r('app.color.ui_accent_blue')).backgroundColor(AppTheme.inputBackground()).borderRadius(10)
      .accessibilityText(label).onChange(onChange)
  }

  @Builder AppEditor(field: WorkflowFormField, path: string) {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 8 }) {
        FormInstalledAppIcon({ packageName: this.packageName(path), iconSize: 30, loadImmediately: true })
        Text(this.packageLabel(path)).fontSize(14).fontColor(this.packageName(path) ?
          $r('app.color.ui_text_primary') : $r('app.color.ui_text_placeholder'))
          .layoutWeight(1).textAlign(TextAlign.Start).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        SymbolGlyph($r('sys.symbol.chevron_right')).fontSize(13).fontColor([$r('app.color.ui_text_secondary')])
      }.width('100%')
    }
    .width('100%').height(48).padding({ left: 8, right: 12 }).borderRadius(12)
    .backgroundColor(AppTheme.inputBackground()).accessibilityText(field.label + '，' + this.packageLabel(path))
    .onClick((): void => { this.chooseApp(path); })
    .bindContentCover($$this.appPickerOpen, this.AppPickerDialog(), {
      modalTransition: ModalTransition.NONE,
      enableSafeArea: true,
      onWillDismiss: (action: DismissContentCoverAction): void => { action.dismiss(); this.closeAppPicker(); }
    })
    this.SmallButton(this.manualPackagePath === path ? '收起手动输入' : '手动输入包名', () => {
      this.manualPackagePath = this.manualPackagePath === path ? '' : path;
    })
    if (this.manualPackagePath === path) { this.TextEditor(field, path) }
  }

  @Builder private AppPickerDialog() {
    TaskSettingsDialog({
      title: '选择应用',
      onClose: (): void => { this.closeAppPicker(); },
      contentBuilder: (): void => { this.AppPickerContents(); }
    })
  }

  @Builder private AppPickerContents() {
    Column({ space: 8 }) {
      if (this.apps.length > 0) {
        Grid() {
          ForEach(this.apps, (app: InstalledApp): void => {
            GridItem() {
              this.AppTile(app, app.packageName === this.packageName(this.appPicker))
            }
          }, (app: InstalledApp): string => app.packageName)
        }.width('100%').height(Math.min(358, Math.ceil(this.apps.length / 4) * 84))
          .columnsTemplate('1fr 1fr 1fr 1fr').columnsGap(4).rowsGap(4).scrollBar(BarState.Auto)
      } else {
        Text(this.appMessage || '正在读取已安装应用').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
          .width('100%').height(44).textAlign(TextAlign.Center)
        if (this.appMessage) {
          this.SmallButton('重新读取', () => { void this.chooseApp(this.appPicker); })
        }
      }
    }.width('100%')
  }

  @Builder private AppTile(app: InstalledApp, selected: boolean) {
    Button({ type: ButtonType.Normal }) {
      Column({ space: 3 }) {
        FormInstalledAppIcon({ packageName: app.packageName })
        Text(app.label || app.packageName).width('100%').fontSize(12).textAlign(TextAlign.Center)
          .fontColor($r('app.color.ui_text_primary')).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      }.width('100%')
    }
    .width('100%').height(80).padding({ left: 2, right: 2, top: 4, bottom: 4 }).borderRadius(12)
    .backgroundColor(selected ? $r('app.color.ui_soft_blue') : Color.Transparent)
    .accessibilityText((app.label || app.packageName) + (selected ? '，已选择' : ''))
    .onClick((): void => { this.choosePackage(app); })
  }

  @Builder private ChoiceButton(label: string, selected: () => boolean, choose: () => void) {
    Button({ type: ButtonType.Normal }) {
      Text(label).fontSize(13).fontWeight(FontWeight.Medium).textAlign(TextAlign.Center)
        .fontColor(selected() ? $r('app.color.ui_accent_blue') : $r('app.color.ui_text_secondary'))
    }
      .layoutWeight(1).constraintSize({ minHeight: 36 }).borderRadius(8)
      .padding({ left: 4, right: 4, top: 5, bottom: 5 })
      .backgroundColor(selected() ? $r('app.color.ui_soft_blue') : $r('app.color.ui_surface'))
      .borderWidth(1).borderColor(selected() ? $r('app.color.ui_accent_blue') : $r('app.color.ui_border'))
      .accessibilityText(label + (selected() ? '，已选中' : '')).onClick(choose)
  }

  @Builder private OperationChoices(field: WorkflowFormField, path: string) {
    Flex({ wrap: FlexWrap.Wrap }) {
      ForEach(field.options ?? [], (option: WorkflowFormOption): void => {
        Row() {
          this.ChoiceButton(option.label, () => this.isSelectedOption(field, path, option), () => {
            if (!this.isSelectedOption(field, path, option)) { this.reset(path, option.value); }
          })
        }.width(path === 'operation_mode' ? '50%' : '25%').padding(2)
      }, (option: WorkflowFormOption): string => option.value)
    }.width('100%')
  }

  @Builder private LoopModeChoices() {
    Column({ space: 6 }) {
      Text('循环方式').fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
      Row({ space: 4 }) {
        this.ChoiceButton('固定次数', () => !this.isConditionalLoop(), () => { this.configureLoop(false); })
        this.ChoiceButton('条件成立时停止', () => this.isConditionalLoop(), () => { this.configureLoop(true); })
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private SettingSelect(options: SelectOption[], label: string, value: () => string,
    selected: () => number, choose: (index: number) => void) {
    Select(options).selected(selected()).value(value()).width('100%').height(42).borderRadius(12)
      .font({ size: 14 }).fontColor($r('app.color.ui_text_primary')).backgroundColor(AppTheme.inputBackground())
      .menuBackgroundColor($r('app.color.ui_surface')).optionFontColor($r('app.color.ui_text_primary'))
      .selectedOptionFontColor($r('app.color.ui_accent_blue')).selectedOptionBgColor($r('app.color.ui_soft_blue'))
      .optionWidth(OptionWidthMode.FIT_TRIGGER)
      .accessibilityText(label + '，' + value()).onSelect(choose)
  }

  @Builder private NaturalConditionEditor(field: WorkflowFormField, path: string) {
    if (this.legacyConditionText(path)) {
      this.FieldHint('当前条件：' + this.legacyConditionText(path) + '。输入后将替换这个条件。')
    }
    TextArea({ text: this.naturalConditionText(path), placeholder: path === 'break_if' ?
      '例如：读到榜单第 50 名' : '例如：当前页显示没有更多内容' })
      .width('100%').height(86).fontSize(14).maxLength(field.max ?? 800)
      .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
      .caretColor($r('app.color.ui_accent_blue')).padding({ left: 12, right: 12, top: 10, bottom: 10 }).borderRadius(12)
      .backgroundColor(AppTheme.inputBackground()).accessibilityText(field.label)
      .onChange((raw: string): void => { this.editNaturalCondition(path, raw); })
  }

  @Builder private ReadPageLimit(field: WorkflowFormField, path: string) {
    if (field.allowVariable && (this.numericTextPath === path || typeof this.value(path) === 'string')) {
      this.TextEditor(field, path)
      this.SmallButton('使用页数滑块', () => {
        if (typeof this.value(path) === 'string') { this.reset(path, this.fixedPageLimit(field, path)); }
        this.numericTextPath = '';
      })
    } else {
      Column() {
        Row({ space: 8 }) {
          Slider({ value: this.fixedPageLimit(field, path), min: field.min, max: field.max, step: 1,
            style: SliderStyle.OutSet })
            .layoutWeight(1).height(40).showSteps(true).trackThickness(4)
            .trackColor($r('app.color.ui_surface_muted')).selectedColor($r('app.color.ui_accent_blue'))
            .blockColor($r('app.color.ui_accent_blue')).accessibilityText(field.label)
            .onChange((value: number, mode: SliderChangeMode): void => {
              const pages = Math.round(value);
              if (mode !== SliderChangeMode.Begin && pages !== this.fixedPageLimit(field, path)) {
                this.reset(path, pages);
              }
            })
          Text(String(this.fixedPageLimit(field, path)) + ' 页').textAlign(TextAlign.End)
            .fontSize(14).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_accent_blue'))
        }.width('100%')
        Text(String(field.min) + '–' + String(field.max) + ' 页').width('100%')
          .fontSize(12).fontColor($r('app.color.ui_text_secondary'))
      }.width('100%').padding({ left: 12, right: 12, bottom: 8 }).borderRadius(12)
        .backgroundColor(AppTheme.inputBackground())
      if (field.allowVariable) {
        this.SmallButton('输入页数或变量', () => { this.numericTextPath = path; })
      }
    }
  }

  @Builder Coordinates(field: WorkflowFormField, path: string) {
    Row({ space: 6 }) {
      ForEach(field.kind === 'region' ? REGION_LABELS : INTERVAL_LABELS, (label: string, i: number) => {
        Column({ space: 4 }) {
          Text(label).fontSize(12).fontColor($r('app.color.ui_text_secondary'))
          TextInput({ text: this.coordinateValue(path, i) }).fontSize(14).height(42).type(InputType.Number)
            .fontColor($r('app.color.ui_text_primary')).caretColor($r('app.color.ui_accent_blue'))
            .padding({ left: 6, right: 6 }).backgroundColor(AppTheme.inputBackground()).borderRadius(12)
            .accessibilityText(field.label + label).onChange((raw: string) => { this.editCoordinate(field, path, i, raw); })
        }.layoutWeight(1)
      }, (label: string) => label)
    }.width('100%')
  }

  @Builder ArrayFields(field: WorkflowFormField, path: string, compact: boolean) {
    if (field.item) {
      ForEach(this.indices(path), (i: number) => {
        Column({ space: 8 }) {
          Row() {
            Text('第 ' + String(i + 1) + ' 项').fontSize(12).fontWeight(FontWeight.Medium)
              .fontColor($r('app.color.ui_text_secondary')).layoutWeight(1)
            if (this.arraySize(path) > (field.min ?? 0)) {
              this.SmallButton('移除', () => { this.removeItem(path, i); }, true)
            }
          }.width('100%')
          this.Field(field.item as WorkflowFormField, path + '.' + i, true, compact)
        }.width('100%').padding(10).backgroundColor($r('app.color.ui_surface'))
          .border({ width: 1, color: $r('app.color.ui_border') }).borderRadius(12)
      }, (i: number) => path + '.' + i)
      if (field.max === undefined || this.arraySize(path) < field.max) {
        this.SmallButton('＋ 添加一项', () => {
          this.setValue(path + '.' + this.arraySize(path), initialFormValue(field.item as WorkflowFormField));
        })
      }
    }
  }

  @Builder private FieldHint(hint: string) {
    Text(hint).fontSize(12).lineHeight(18).fontColor($r('app.color.ui_text_secondary')).width('100%')
  }

  @Builder Field(field: WorkflowFormField, path: string, arrayItem: boolean, compact: boolean) {
    Column({ space: compact ? 4 : 6 }) {
      Row({ space: 4 }) {
        Text(field.label).fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
          .layoutWeight(1)
        if (this.foldable(field, arrayItem) && this.has(path) && !formNeedsJson(field, this.value(path))) {
          this.SmallButton(() => this.openGroups.includes(path) ? '收起' : '展开' +
            (field.kind === 'array' ? '（' + this.arraySize(path) + '）' : ''),
            () => { this.toggleGroup(path); }, false, 30)
        }
        if ((this.has(path) || this.errors[path]) && !arrayItem && !field.required && !field.readOnly) {
          this.SmallButton('恢复默认', () => { this.reset(path, undefined); }, false, 30)
        }
        if (field.kind === 'boolean' && !field.readOnly) {
          if (!this.has(path)) {
            this.SmallButton('设置', () => { this.configure(field, path); }, false, 30)
          } else if (typeof this.value(path) === 'boolean') {
            Toggle({ type: ToggleType.Switch, isOn: this.value(path) === true })
              .selectedColor($r('app.color.ui_accent_blue')).width(44).height(28).flexShrink(0)
              .accessibilityText(field.label).onChange((value: boolean) => { this.setValue(path, value); })
          }
        }
      }.width('100%').constraintSize({ minHeight: 24 })
      if (field.readOnly) {
        Text(formDisplayValue(this.value(path), false) || '—').fontSize(14).fontColor($r('app.color.ui_text_secondary'))
      } else if (field.kind === 'natural_condition') {
        this.NaturalConditionEditor(field, path)
      } else if (!this.has(path) && (field.kind === 'object' || field.kind === 'array' ||
        field.kind === 'region' || field.kind === 'interval')) {
        this.SmallButton('设置' + field.label, () => { this.configure(field, path); })
      } else if (formNeedsJson(field, this.value(path))) {
        this.TextEditor(field, path)
      } else if (field.kind === 'object') {
        if (!this.foldable(field, arrayItem) || this.openGroups.includes(path)) {
          Column({ space: 12 }) {
            ForEach(field.fields ?? [], (child: WorkflowFormField) => {
              if (formFieldVisible(child, this.values) && (!child.advanced || this.advanced)) {
                this.Field(child, path + '.' + child.key, false, compact || child.advanced === true)
              }
            }, (child: WorkflowFormField) => this.fieldKey(child))
          }.width('100%').padding({ left: 10, right: 10, top: 8, bottom: 8 })
            .border({ width: 1, color: $r('app.color.ui_border') }).borderRadius(12)
        }
      } else if (field.kind === 'array') {
        if (!this.foldable(field, arrayItem) || this.openGroups.includes(path)) { this.ArrayFields(field, path, compact) }
      } else if (field.kind === 'region' || field.kind === 'interval') {
        this.Coordinates(field, path)
      } else if (field.kind === 'select' && (field.key === 'operation_mode' ||
        field.key === 'direction' && this.value('operation_mode') === 'swipe')) {
        this.OperationChoices(field, path)
      } else if (field.kind === 'number' && field.key === 'page_limit' &&
        this.value('action') === 'collection_read_pages' && field.min !== undefined && field.max !== undefined) {
        this.ReadPageLimit(field, path)
      } else if (field.kind === 'select') {
        this.SettingSelect((field.options ?? []).map((entry: WorkflowFormOption): SelectOption => ({ value: entry.label })),
          field.label, () => field.options?.find((entry: WorkflowFormOption): boolean => entry.value === this.value(path))?.label ??
            (this.has(path) ? String(this.value(path)) : '使用默认值'),
          () => field.options?.findIndex((entry: WorkflowFormOption): boolean => entry.value === this.value(path)) ?? -1,
          (index: number): void => {
            const entry = field.options?.[index];
            if (entry) { this.reset(path, entry.value); }
          })
      } else if (field.kind === 'package') {
        this.AppEditor(field, path)
      } else if (field.kind !== 'boolean') {
        this.TextEditor(field, path)
      }
      if (this.errors[path]) { Text(this.errors[path]).fontSize(12).fontColor($r('app.color.ui_accent_red')) }
      if (this.hasTaskInputMenu(path)) {
        Button('插入任务输入', { type: ButtonType.Normal }).height(32).fontSize(12)
          .padding({ left: 8, right: 8 }).borderRadius(8).fontColor($r('app.color.ui_accent_blue'))
          .backgroundColor($r('app.color.ui_soft_blue')).bindMenu(this.taskInputMenu(field, path))
      }
      if (field.hint) { this.FieldHint(field.hint) }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private AdvancedSection() {
    Column({ space: 1 }) {
      Button({ type: ButtonType.Normal }) {
        Row({ space: 8 }) {
          Text('高级配置').fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_primary'))
            .layoutWeight(1)
          SymbolGlyph($r('sys.symbol.chevron_down')).fontSize(12).fontColor([$r('app.color.ui_text_secondary')])
            .rotate({ angle: this.advanced ? 180 : 0 })
        }.width('100%')
      }
      .width('100%').height(44).padding({ left: 10, right: 10 }).borderRadius(10)
      .backgroundColor(Color.Transparent).accessibilityText(this.advanced ? '收起高级配置' : '展开高级配置')
      .onClick((): void => { this.advanced = !this.advanced; })
      if (this.advanced) {
        Column() {
          ForEach(this.visibleFields(true), (field: WorkflowFormField) => {
            Divider().strokeWidth(1).color($r('app.color.ui_border'))
            Column() { this.Field(field, field.key, false, true) }
              .width('100%').padding({ top: 8, bottom: 8 })
          }, (field: WorkflowFormField) => this.bindingKey + '.' + this.fieldKey(field))
        }.width('100%').padding({ left: 10, right: 10, bottom: 3 })
      }
    }.width('100%').backgroundColor($r('app.color.ui_surface_soft'))
      .border({ width: 1, color: $r('app.color.ui_border') }).borderRadius(12)
  }

  build() {
    Column({ space: 14 }) {
      if (this.schemaType === 'loop' || this.visibleFields(false).length > 0) {
        Column({ space: 12 }) {
          if (this.schemaType === 'loop') { this.LoopModeChoices() }
          ForEach(this.visibleFields(false), (field: WorkflowFormField) => {
            this.Field(field, field.key, false, false)
          }, (field: WorkflowFormField) => this.bindingKey + '.' + this.fieldKey(field))
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
      if (this.ownsTaskInputs()) { this.TaskInputsPanel() }
      if (this.visibleFields(true).length > 0) {
        this.AdvancedSection()
      }
    }.width('100%').alignItems(HorizontalAlign.Start).padding({ top: 6, bottom: 8 })
  }
}
