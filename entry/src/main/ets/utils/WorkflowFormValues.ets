import { JSON as ArkJSON } from '@kit.ArkTS';
import { WorkflowFormField } from './WorkflowFormCatalog';
import { WorkflowJsonMap, WorkflowJsonValue } from './WorkflowTypes';

type FieldValue = WorkflowJsonValue | undefined;

export function readFormValue(root: WorkflowJsonMap, path: string): FieldValue {
  let value: FieldValue = root;
  for (const key of path.split('.')) {
    if (value === null || typeof value !== 'object') { return undefined; }
    value = Array.isArray(value) ? (value as WorkflowJsonValue[])[Number(key)] :
      (value as WorkflowJsonMap)[key];
  }
  return value;
}

// Clone only ancestors of the edited value. All other keys, including newer or
// unrecognised configuration, survive an edit without backfilling defaults.
function replaceAtPath(current: FieldValue, keys: string[], depth: number, value: FieldValue): FieldValue {
  if (depth === keys.length) { return value; }
  const key = keys[depth];
  if (Array.isArray(current)) {
    const items = (current as WorkflowJsonValue[]).slice();
    const index = Number(key);
    const child = replaceAtPath(items[index], keys, depth + 1, value);
    if (child === undefined) { items.splice(index, 1); } else { items[index] = child; }
    return items;
  }
  const source: WorkflowJsonMap = current as WorkflowJsonMap;
  const next: WorkflowJsonMap = {};
  const child = replaceAtPath(source[key], keys, depth + 1, value);
  for (const name of Object.keys(source)) {
    if (name === key) {
      if (child !== undefined) { next[name] = child; }
    } else { next[name] = source[name]; }
  }
  if (source[key] === undefined && child !== undefined) { next[key] = child; }
  return next;
}

export function writeFormValue(root: WorkflowJsonMap, path: string, value: FieldValue): WorkflowJsonMap {
  return replaceAtPath(root, path.split('.'), 0, value) as WorkflowJsonMap;
}

export function formFieldVisible(field: WorkflowFormField, root: WorkflowJsonMap): boolean {
  if (!field.when) { return true; }
  const value = readFormValue(root, field.when.key);
  return field.when.values.indexOf(value === undefined ? '' : String(value)) >= 0;
}

export function initialFormValue(field: WorkflowFormField): WorkflowJsonValue {
  if (field.initial !== undefined) { return field.initial; }
  if (field.kind === 'object') {
    const object: WorkflowJsonMap = {};
    for (const child of field.fields ?? []) {
      if (child.required) { object[child.key] = initialFormValue(child); }
    }
    return object;
  }
  if (field.kind === 'array') {
    const items: WorkflowJsonValue[] = [];
    if (field.item) {
      for (let i = 0; i < (field.min ?? 0); i++) { items.push(initialFormValue(field.item)); }
    }
    return items;
  }
  if (field.kind === 'region') { return [0, 0, 999, 999]; }
  if (field.kind === 'interval') { return [0, 999]; }
  if (field.kind === 'number') { return field.min ?? 0; }
  if (field.kind === 'boolean') { return false; }
  if (field.kind === 'select') { return field.options?.[0]?.value ?? ''; }
  if (field.kind === 'json') { return null; }
  return '';
}

export function formNeedsJson(field: WorkflowFormField, value: FieldValue): boolean {
  if (field.kind === 'json') { return true; }
  if (value === undefined) { return false; }
  if (field.kind === 'object') { return value === null || typeof value !== 'object' || Array.isArray(value); }
  if (field.kind === 'array') { return !Array.isArray(value); }
  if (field.kind === 'region' || field.kind === 'interval') {
    const count = field.kind === 'region' ? 4 : 2;
    return !Array.isArray(value) || (value as WorkflowJsonValue[]).length !== count;
  }
  if (field.kind === 'boolean') { return typeof value !== 'boolean'; }
  if (field.kind === 'number') { return typeof value !== 'number' && !(field.allowVariable && typeof value === 'string'); }
  return typeof value !== 'string';
}

export function formDisplayValue(value: FieldValue, json: boolean): string {
  if (value === undefined) { return ''; }
  return json ? ArkJSON.stringify(value, null, 2) : String(value);
}

export function parseFormNumber(field: WorkflowFormField, text: string): WorkflowJsonValue {
  const raw = text.trim();
  if (field.allowVariable && /^\$\{[^{}]+\}$/.test(raw)) { return raw; }
  if (!/^[+-]?\d+$/.test(raw) || !Number.isSafeInteger(Number(raw))) { throw new Error('请输入有效整数'); }
  const value = Number(raw);
  if (field.min !== undefined && value < field.min) { throw new Error('最小值为 ' + field.min); }
  if (field.max !== undefined && value > field.max) { throw new Error('最大值为 ' + field.max); }
  return value;
}

export function parseFormCoordinates(kind: string, coordinates: string[]): number[] {
  if (coordinates.some((coordinate: string): boolean => !/^\d+$/.test(coordinate) || Number(coordinate) > 999)) {
    throw new Error('坐标须为 0 到 999 之间的整数');
  }
  const values = coordinates.map((coordinate: string): number => Number(coordinate));
  if (kind === 'region' && (values[0] >= values[2] || values[1] >= values[3])) {
    throw new Error('右边界须大于左边界，下边界须大于上边界');
  }
  if (kind === 'interval' && values[0] > values[1]) { throw new Error('最小值须小于或等于最大值'); }
  return values;
}
