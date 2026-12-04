import Bridge from '@arkui-x.bridge';
import { JSON as ArkJSON } from '@kit.ArkTS';
import { AppTheme } from '../utils/AppTheme';
import { WorkflowFormCatalog, WorkflowFormField, WorkflowFormOption } from '../utils/WorkflowFormCatalog';
import { formDisplayValue, formFieldVisible, formNeedsJson, initialFormValue, parseFormCoordinates,
  parseFormNumber, readFormValue, writeFormValue } from '../utils/WorkflowFormValues';
import { WorkflowJsonMap, WorkflowJsonValue } from '../utils/WorkflowTypes';

interface InstalledApp {
  label: string;
  packageName: string;
}

const REGION_LABELS: string[] = ['左', '上', '右', '下'];
const INTERVAL_LABELS: string[] = ['最小', '最大'];

@Component
export struct WorkflowNodeForm {
  @Prop schemaType: string = '';
  @Prop @Watch('acceptNode') nodeJson: string = '{}';
  @Prop @Watch('selectNode') bindingKey: string = '';
  onNodeChange: (json: string) => void = (_json: string): void => {};
  onValidityChange: (message: string) => void = (_message: string): void => {};

  @State private values: WorkflowJsonMap = {};
  @State private drafts: Record<string, string> = {};
  @State private errors: Record<string, string> = {};
  @State private advanced: boolean = false;
  @State private openGroups: string[] = [];
  @State private apps: InstalledApp[] = [];
  @State private appPicker: string = '';
  @State private appMessage: string = '';
  private lastJson: string = '';

  aboutToAppear(): void { this.selectNode(); }

  private formFields(): WorkflowFormField[] { return WorkflowFormCatalog.fieldsFor(this.schemaType); }

  private selectNode(): void {
    this.advanced = false;
    this.openGroups = [];
    this.appPicker = '';
    this.appMessage = '';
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
      (field.advanced === true) === advanced && formFieldVisible(field, this.values));
  }

  private fieldKey(field: WorkflowFormField): string {
    return field.key + (field.when ? ':' + field.when.key + ':' + field.when.values.join(',') : '');
  }

  private advancedTitle(): string {
    const configured = this.visibleFields(true).filter((field: WorkflowFormField): boolean =>
      !field.readOnly && readFormValue(this.values, field.key) !== undefined).length;
    const count = configured > 0 ? ' · 已配置 ' + configured + ' 项' : '';
    return (this.advanced ? '收起高级设置' : '高级设置') + count;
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
    for (const field of this.formFields()) {
      if (field.when?.key === path && formFieldVisible(field, previous) !== formFieldVisible(field, this.values)) {
        this.drafts = this.copyExcept(this.drafts, field.key);
        this.errors = this.copyExcept(this.errors, field.key);
      }
    }
    this.lastJson = ArkJSON.stringify(this.values);
    if (clearErrors) { this.errors = this.copyExcept(this.errors, path); }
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
    this.appMessage = '';
    if (this.apps.length) { return; }
    const binding = this.bindingKey;
    this.appMessage = '正在读取应用列表';
    try {
      const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('guiCollectionApps') as string;
      if (binding !== this.bindingKey || this.appPicker !== path) { return; }
      this.apps = ArkJSON.parse(raw) as InstalledApp[];
      this.appMessage = this.apps.length ? '' : '没有可选择的应用，可直接输入包名';
    } catch (_error) {
      if (binding === this.bindingKey && this.appPicker === path) { this.appMessage = '读取失败，可直接输入包名'; }
    }
  }

  @Builder SmallButton(label: string | (() => string), tap: () => void) {
    Button(typeof label === 'string' ? label : label()).height(32).fontSize(12).padding({ left: 10, right: 10 })
      .fontColor(AppTheme.text('#276EF1')).backgroundColor(AppTheme.background('#EAF2FF'))
      .borderRadius(8).onClick(tap)
  }

  @Builder TextEditor(field: WorkflowFormField, path: string) {
    if (field.kind === 'multiline' || formNeedsJson(field, this.value(path))) {
      TextArea({ text: this.textValue(field, path), placeholder: formNeedsJson(field, this.value(path)) ? 'JSON' : '' })
        .width('100%').height(88).fontSize(14).fontColor(AppTheme.text('#1E2633'))
        .backgroundColor(AppTheme.inputBackground()).onChange((raw: string) => { this.editText(field, path, raw); })
    } else {
      TextInput({ text: this.textValue(field, path), placeholder: field.allowVariable ? '整数或工作流变量' : '' })
        .width('100%').height(38).fontSize(14).fontColor(AppTheme.text('#1E2633'))
        .backgroundColor(AppTheme.inputBackground()).onChange((raw: string) => { this.editText(field, path, raw); })
    }
  }

  @Builder AppEditor(field: WorkflowFormField, path: string) {
    this.TextEditor(field, path)
    if (this.appPicker === path && this.apps.length) {
      Select(this.apps.map((app: InstalledApp): SelectOption => ({ value: app.label + ' · ' + app.packageName })))
        .value('选择已安装的应用').onSelect((index: number) => {
          if (this.apps[index]) { this.reset(path, this.apps[index].packageName); }
        })
    } else {
      this.SmallButton('选择已安装的应用', () => { void this.chooseApp(path); })
    }
    if (this.appPicker === path && this.appMessage) {
      Text(this.appMessage).fontSize(12).fontColor(AppTheme.text('#687385'))
    }
  }

  @Builder Coordinates(field: WorkflowFormField, path: string) {
    Row({ space: 4 }) {
      ForEach(field.kind === 'region' ? REGION_LABELS : INTERVAL_LABELS, (label: string, i: number) => {
        Column({ space: 4 }) {
          Text(label).fontSize(12).fontColor(AppTheme.text('#687385'))
          TextInput({ text: this.coordinateValue(path, i) }).fontSize(13).height(36).type(InputType.Number)
            .padding({ left: 4, right: 4 }).backgroundColor(AppTheme.inputBackground())
            .accessibilityText(field.label + label).onChange((raw: string) => { this.editCoordinate(field, path, i, raw); })
        }.layoutWeight(1)
      }, (label: string) => label)
    }.width('100%')
  }

  @Builder ArrayFields(field: WorkflowFormField, path: string) {
    if (field.item) {
      ForEach(this.indices(path), (i: number) => {
        Column({ space: 4 }) {
          Row() {
            Text('第 ' + String(i + 1) + ' 项').fontSize(12).fontColor(AppTheme.text('#687385')).layoutWeight(1)
            if (this.arraySize(path) > (field.min ?? 0)) {
              this.SmallButton('移除', () => { this.removeItem(path, i); })
            }
          }.width('100%')
          this.Field(field.item as WorkflowFormField, path + '.' + i, true)
        }.width('100%').padding(8).border({ width: 1, color: AppTheme.border('#DCE3EF') }).borderRadius(8)
      }, (i: number) => path + '.' + i)
      if (field.max === undefined || this.arraySize(path) < field.max) {
        this.SmallButton('添加一项', () => {
          this.setValue(path + '.' + this.arraySize(path), initialFormValue(field.item as WorkflowFormField));
        })
      }
    }
  }

  @Builder Field(field: WorkflowFormField, path: string, arrayItem: boolean) {
    Column({ space: 5 }) {
      if (this.foldable(field, arrayItem)) {
        Text(field.label).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#1E2633')).width('100%')
        if (this.has(path) || this.errors[path]) {
          Flex({ wrap: FlexWrap.Wrap, alignItems: ItemAlign.Center }) {
            if (this.has(path) && !formNeedsJson(field, this.value(path))) {
              Row() {
                this.SmallButton(() => this.openGroups.includes(path) ? '收起' : '展开' +
                  (field.kind === 'array' ? '（' + this.arraySize(path) + '）' : ''), () => { this.toggleGroup(path); })
              }.margin({ right: 5 })
            }
            if (!field.readOnly) {
              this.SmallButton('恢复默认', () => { this.reset(path, undefined); })
            }
          }.width('100%')
        }
      } else {
        Row({ space: 5 }) {
          Text(field.label).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#1E2633')).layoutWeight(1)
          if ((this.has(path) || this.errors[path]) && !arrayItem && !field.required && !field.readOnly) {
            this.SmallButton('恢复默认', () => { this.reset(path, undefined); })
          }
        }.width('100%')
      }
      if (field.hint) { Text(field.hint).fontSize(12).fontColor(AppTheme.text('#687385')) }
      if (field.readOnly) {
        Text(formDisplayValue(this.value(path), false) || '—').fontSize(14).fontColor(AppTheme.text('#687385'))
      } else if (!this.has(path) && (field.kind === 'object' || field.kind === 'array' ||
        field.kind === 'region' || field.kind === 'interval' || field.kind === 'boolean')) {
        this.SmallButton('设置' + field.label, () => { this.configure(field, path); })
      } else if (formNeedsJson(field, this.value(path))) {
        this.TextEditor(field, path)
      } else if (field.kind === 'object') {
        if (!this.foldable(field, arrayItem) || this.openGroups.includes(path)) {
          ForEach(field.fields ?? [], (child: WorkflowFormField) => {
            if (formFieldVisible(child, this.values) && (!child.advanced || this.advanced)) {
              this.Field(child, path + '.' + child.key, false)
            }
          }, (child: WorkflowFormField) => this.fieldKey(child))
        }
      } else if (field.kind === 'array') {
        if (!this.foldable(field, arrayItem) || this.openGroups.includes(path)) { this.ArrayFields(field, path) }
      } else if (field.kind === 'region' || field.kind === 'interval') {
        this.Coordinates(field, path)
      } else if (field.kind === 'boolean') {
        Toggle({ type: ToggleType.Switch, isOn: this.value(path) === true })
          .accessibilityText(field.label).onChange((value: boolean) => { this.setValue(path, value); })
      } else if (field.kind === 'select') {
        Select((field.options ?? []).map((entry: WorkflowFormOption): SelectOption => ({ value: entry.label })))
          .value(field.options?.find((entry: WorkflowFormOption): boolean => entry.value === this.value(path))?.label ??
            (this.has(path) ? String(this.value(path)) : '使用默认值'))
          .onSelect((index: number) => {
            const entry = field.options?.[index];
            if (entry) { this.reset(path, entry.value); }
          })
      } else if (field.kind === 'package') {
        this.AppEditor(field, path)
      } else {
        this.TextEditor(field, path)
      }
      if (this.errors[path]) { Text(this.errors[path]).fontSize(12).fontColor(AppTheme.text('#B42318')) }
    }.width('100%').alignItems(HorizontalAlign.Start).margin({ top: 7 })
  }

  build() {
    Column({ space: 6 }) {
      if (this.visibleFields(true).length) {
        this.SmallButton(() => this.advancedTitle(), () => { this.advanced = !this.advanced; })
      }
      ForEach(this.visibleFields(false), (field: WorkflowFormField) => {
        this.Field(field, field.key, false)
      }, (field: WorkflowFormField) => this.bindingKey + '.' + this.fieldKey(field))
      if (this.advanced) {
        ForEach(this.visibleFields(true), (field: WorkflowFormField) => {
          this.Field(field, field.key, false)
        }, (field: WorkflowFormField) => this.bindingKey + '.' + this.fieldKey(field))
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }
}
