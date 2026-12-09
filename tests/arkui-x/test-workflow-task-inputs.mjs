import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

function load(file, names, ports = {}) {
  const source = fs.readFileSync('entry/src/main/ets/' + file, 'utf8')
    .replace(/^import\s+[^;]+;\s*/gm, '');
  return runInNewContext(stripTypeScriptTypes(source).replace(/^export /gm, '') + '\n({' + names + '});', ports);
}

const core = load('utils/WorkflowTaskInputs.ets', 'workflowTaskInputs, workflowTaskInputValue, ' +
  'workflowTaskInputError, prepareWorkflowTaskInputs');
const { workflowTaskInputs, workflowTaskInputValue, workflowTaskInputError, prepareWorkflowTaskInputs } = core;
const keyword = { key: 'keyword', label: '搜索关键词', required: true };
const category = { key: 'category', label: '分类', default_value: ' 全部 ' };
const optional = { key: 'excluded', label: '排除词', default_value: '广告' };
const guiOperation = (id, inputs, mode = 'model') =>
  ({ id, type: 'gui_task', action: 'gui_operation', operation_mode: mode, task_inputs: inputs });
const nested = {
  steps: [
    guiOperation(1, [category]),
    guiOperation(2, [{ key: 'ignored', label: '无效声明' }], 'swipe'),
    { id: 3, type: 'if', then_steps: [
      { id: 1, type: 'loop', steps: [guiOperation(1, [keyword, { ...category, label: '重复分类' }])] }
    ], else_steps: [guiOperation(2, [optional])] }
  ],
  context: { keyword: '  城市漫步  ', excluded: '', untouched: 7 }
};

assert.deepEqual(Array.from(workflowTaskInputs(nested), input => input.label), ['分类', '搜索关键词', '排除词']);
assert.equal(workflowTaskInputValue(optional, nested.context), '');
assert.equal(prepareWorkflowTaskInputs(nested), true);
assert.deepEqual(nested.context, { keyword: '城市漫步', category: '全部', excluded: '', untouched: 7 });
assert.equal(prepareWorkflowTaskInputs(nested), false);
const unconfigured = { steps: nested.steps, context: { untouched: 7 } };
assert.throws(() => prepareWorkflowTaskInputs(unconfigured), /请填写「搜索关键词」/);
assert.deepEqual(unconfigured.context, { untouched: 7 });
assert.match(workflowTaskInputError(keyword, '城市\n漫步'), /单行文本/);
assert.match(workflowTaskInputError(keyword, '${context.category}'), /单行文本/);
assert.deepEqual(Array.from(workflowTaskInputs({ steps: [guiOperation(1, [{ key: '__proto__', label: '无效键' }])] })), []);
assert.equal(prepareWorkflowTaskInputs({ steps: [{ id: 1, type: 'tool' }] }), false);
console.log('PASS declaration scanning, saved values, defaults, and validation');

const flow = { steps: [{ ...guiOperation(1, [keyword, category]), task_description: '搜索 ${context.keyword}' }] };
let accessRequests = 0;
const runUpdates = [];
const starts = [];
const { AndroidWorkflow } = load('platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
  ...core,
  isAndroidScreenStep: () => true,
  ensureCollectionAccess: async () => { accessRequests++; },
  WorkflowStorage: {
    readTaskWorkflowJson: () => JSON.stringify(flow),
    updateTaskRun: (_file, _task, status, message) => { runUpdates.push([status, message]); }
  },
  Bridge: { createBridge: () => ({
    async registerMethod() {},
    async callMethod(method, raw) {
      if (method === 'workflowStartCollection') { starts.push(JSON.parse(raw)); }
      throw new Error('fixture ends at the native boundary');
    }
  }) }
});
const signal = { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} };
await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'sample' }, signal), /请填写「搜索关键词」/);
assert.equal(accessRequests, 0);
assert.equal(starts.length, 0);
assert.deepEqual(runUpdates.at(-1), ['failed', '请填写「搜索关键词」']);
flow.context = { keyword: '城市漫步' };
await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'sample' }, signal), /fixture ends at the native boundary/);
assert.equal(accessRequests, 1);
assert.equal(starts.length, 1);
assert.deepEqual(starts[0].context, { keyword: '城市漫步', category: '全部' });
assert.equal(flow.context.category, undefined);
console.log('PASS required inputs block execution before collection access, and defaults reach the native runner');
