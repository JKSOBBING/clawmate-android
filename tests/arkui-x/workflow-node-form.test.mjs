import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { test } from 'node:test';
import { runInArkUIContext } from './arkui-vm.mjs';

function read(file) {
  return fs.readFileSync(new URL('../../entry/src/main/ets/' + file, import.meta.url), 'utf8')
    .replace(/^import\s+[^;]+;\s*/gm, '');
}

const values = read('utils/WorkflowFormValues.ets').replace(/^export /gm, '');
const swipeConfig = read('platform/WorkflowSwipeConfig.ets').replace(/^export /gm, '');
// Execute only the state and validation methods of the form in this source harness.
const formSource = read('components/WorkflowNodeForm.ets');
const formStart = formSource.indexOf('export struct WorkflowNodeForm {');
const formEnd = formSource.indexOf('  @Builder SmallButton', formStart);
assert.ok(formStart >= 0 && formEnd > formStart);
const form = formSource.slice(formStart, formEnd)
  .replace('export struct', 'class')
  .replace(/@(?:Prop|State)\s+|@Watch\('[^']+'\)\s+/g, '');
const schemas = new Map();
const { WorkflowNodeForm, formNeedsJson } = runInArkUIContext(
  stripTypeScriptTypes(values + '\n' + swipeConfig + '\n' + form + '\n}\n({WorkflowNodeForm, formNeedsJson});'),
  { ArkJSON: JSON, WorkflowFormCatalog: { fieldsFor: type => schemas.get(type) ?? [] } });

const releaseForm = new URL('../../.arkui-x-validation/application/project/entry/build/default/cache/default/' +
  'default@CompileArkTS/esmodule/release/entry/src/main/ets/components/WorkflowNodeForm.ts', import.meta.url);

test('the compiled ArkUI release component can render basic and advanced fields on first open',
  { skip: fs.existsSync(releaseForm) ? false : 'Requires the release ArkTS compiler output' }, () => {
    // A source-only test executes TypeScript getters that the ArkUI component compiler may omit.
    const source = fs.readFileSync(releaseForm, 'utf8').replace(/^import\s+[^;]+;\s*/gm, '')
      .replace(/^export class /gm, 'class ');
    const fields = [{ key: 'name' }, { key: 'on_error', advanced: true }];
    const instance = runInArkUIContext(stripTypeScriptTypes(values + '\n' + source) +
      '\nObject.create(WorkflowNodeForm.prototype);',
      { ViewPU: class {}, WorkflowFormCatalog: { fieldsFor: type => type === 'gui_task' ? fields : [] } });
    instance.__schemaType = { get: () => 'gui_task' };
    instance.__values = { get: () => ({ name: '历史记录' }) };
    assert.deepEqual(instance.visibleFields(false), [fields[0]]);
    assert.deepEqual(instance.visibleFields(true), [fields[1]]);
  });

function select(fields, node, type = String(schemas.size)) {
  const form = new WorkflowNodeForm();
  form.schemaType = type;
  schemas.set(form.schemaType, fields);
  form.nodeJson = JSON.stringify(node);
  const changes = [];
  const errors = [];
  form.onValidityChange = message => errors.push(message);
  form.onNodeChange = json => {
    changes.push(JSON.parse(json));
    form.nodeJson = json;
    form.acceptNode();
  };
  form.aboutToAppear();
  return { form, changes, errors };
}

test('fixed swipes retain manual edits and rebuild generated coordinates when the direction changes', () => {
  const node = { action: 'gui_operation', operation_mode: 'swipe', direction: 'down',
    swipe_basis: 'v1:1080x2374@480:window:down', start_x: 540, start_y: 600, end_x: 540, end_y: 1780,
    duration_ms: 900 };
  const manualDuration = select([], node);
  manualDuration.form.setValue('duration_ms', 700);
  assert.equal(manualDuration.changes.at(-1).swipe_basis, node.swipe_basis + ':duration');
  manualDuration.form.setValue('direction', 'right');
  assert.deepEqual(manualDuration.changes.at(-1), { action: 'gui_operation', operation_mode: 'swipe',
    direction: 'right', duration_ms: 700 });
  const manualCoordinate = select([], node);
  manualCoordinate.form.setValue('start_x', 400);
  assert.equal(manualCoordinate.changes.at(-1).swipe_basis, undefined);
  assert.equal(manualCoordinate.changes.at(-1).start_x, 400);
  assert.equal(manualCoordinate.changes.at(-1).end_x, 540);
});

test('opening a form leaves legacy and omitted fields intact; resetting differs from an explicit empty list', () => {
  const value = { future: { settings: [1, 'x'] }, arrival: { all: [{ text: '订单' }] } };
  const { form, changes } = select([], value);
  assert.equal(changes.length, 0);
  form.reset('arrival.ocr_fallback', []);
  assert.deepEqual(changes.at(-1), { ...value, arrival: { ...value.arrival, ocr_fallback: [] } });
  form.reset('arrival.ocr_fallback', undefined);
  assert.deepEqual(changes.at(-1), value);
});

test('field constraints gate drafts without overwriting the last valid value; row removal preserves later drafts', () => {
  const item = { key: 'item', kind: 'number', label: '数量', min: 0, max: 4 };
  const rows = { key: 'rows', kind: 'array', label: '行', item };
  const { form, changes, errors } = select([rows], { rows: [1, 2, 3] });
  form.editText(item, 'rows.1', '5');
  assert.equal(changes.length, 0);
  assert.match(errors.at(-1), /最大值/);
  form.removeItem('rows', 0);
  assert.deepEqual(changes.at(-1), { rows: [2, 3] });
  assert.equal(form.textValue(item, 'rows.0'), '5');
  assert.match(errors.at(-1), /最大值/);
  form.editText(item, 'rows.0', '4');
  assert.equal(errors.at(-1), '');
  assert.deepEqual(changes.at(-1), { rows: [4, 3] });
});

test('region drafts verify all four coordinates; variable-backed numbers and legacy JSON retain their types', () => {
  const region = { key: 'roi', label: '区域', kind: 'region' };
  const times = { key: 'times', label: '循环次数', kind: 'number', allowVariable: true };
  const { form, changes, errors } = select([region, times], { roi: [0, 0, 7, 8] });
  form.editCoordinate(region, 'roi', 0, '9');
  assert.match(errors.at(-1), /右边界/);
  form.editCoordinate(region, 'roi', 2, '10');
  assert.deepEqual(changes.at(-1).roi, [9, 0, 10, 8]);
  const variable = '$' + '{context.limit}';
  form.editText(times, 'times', variable);
  assert.equal(changes.at(-1).times, variable);
  form.editText(times, 'times', '');
  assert.equal('times' in changes.at(-1), false);
  assert.ok(formNeedsJson({ kind: 'object' }, '聊天'));
  assert.ok(formNeedsJson({ kind: 'object' }, true));
});

test('changing an action selects the corresponding definition and clears inactive invalid drafts', () => {
  const base = { key: 'inputs', kind: 'object', label: '设置' };
  const first = { ...base, when: { key: 'action', values: ['first'] },
    fields: [{ key: 'value', kind: 'number', label: '数值', max: 3 }] };
  const other = { ...base, when: { key: 'action', values: ['other'] },
    fields: [{ key: 'text', kind: 'text', label: '说明' }] };
  const { form, errors, changes } = select([first, other], { action: 'first', inputs: { value: 3 } });
  form.editText(first.fields[0], 'inputs.value', '4');
  assert.match(errors.at(-1), /最大值/);
  form.setValue('action', 'other');
  assert.equal(errors.at(-1), '');
  assert.equal(form.visibleFields(false)[0].when.values[0], 'other');
  assert.deepEqual(changes.at(-1).inputs, { value: 3 });
  form.bindingKey = 'other-step';
  form.nodeJson = '{"action":"first","inputs":{"value":2}}';
  form.selectNode();
  assert.equal(form.textValue(first.fields[0], 'inputs.value'), '2');
});

test('switching loop modes writes only the active fields and restores each draft on return', () => {
  const times = { key: 'times', kind: 'number', label: 'Repeat', initial: 3, allowVariable: true };
  const max = { key: 'max_times', kind: 'number', label: 'Maximum', initial: 10, allowVariable: true };
  const condition = { key: 'break_if', kind: 'natural_condition', label: 'Stop if',
    initial: { type: 'natural_language', text: '' } };
  const steps = [{ id: 2, type: 'tool', tool_name: 'echo' }];
  const node = { id: 1, type: 'loop', times: 5, steps };
  const { form, changes } = select([times, max, condition], node, 'loop');
  const visible = () => Array.from(form.visibleFields(false), field => field.key);

  assert.equal(changes.length, 0);
  assert.deepEqual(visible(), ['times']);
  form.configureLoop(true);
  assert.deepEqual(visible(), ['max_times', 'break_if']);
  assert.deepEqual(changes.at(-1), {
    id: 1, type: 'loop', max_times: 10, break_if: { type: 'natural_language', text: '' }, steps
  });
  const limit = '$' + '{context.limit}';
  const output = '读到榜单第 50 名';
  form.editText(max, 'max_times', limit);
  form.editNaturalCondition('break_if', output);
  const conditional = changes.at(-1);
  assert.equal(conditional.max_times, limit);
  assert.deepEqual(conditional.break_if, { type: 'natural_language', text: output });

  form.configureLoop(false);
  assert.deepEqual(visible(), ['times']);
  assert.deepEqual(changes.at(-1), node);
  form.configureLoop(true);
  assert.deepEqual(changes.at(-1), conditional);
});

test('editing the natural-language field replaces a legacy comparison only after the user enters text', () => {
  const node = { id: 3, type: 'if', name: '分支',
    condition: { left: '${steps.2.output.lines}', operator: '>=', right: 50 } };
  const { form, changes } = select([{ key: 'condition', kind: 'natural_condition', label: '分支条件' }], node, 'if');
  form.conditionChoices = [{ label: '读取页面文字 #2 · 读取行数', value: '${steps.2.output.lines}' }];
  assert.equal(form.legacyConditionText('condition'), '读取页面文字的读取行数大于或等于50');
  assert.equal(form.naturalConditionText('condition'), '');
  assert.equal(changes.length, 0);
  form.reset('name', '检查是否采完');
  assert.deepEqual(changes.at(-1).condition, node.condition);
  form.editNaturalCondition('condition', '累计读取了至少 50 条热搜');
  assert.deepEqual(changes.at(-1).condition, { type: 'natural_language', text: '累计读取了至少 50 条热搜' });
  assert.equal(form.legacyConditionText('condition'), '');
  assert.equal(form.naturalConditionText('condition'), '累计读取了至少 50 条热搜');
});
