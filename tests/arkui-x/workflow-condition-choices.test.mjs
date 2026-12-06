import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';

const source = readFileSync(new URL('../../entry/src/main/ets/utils/WorkflowConditionChoices.ets', import.meta.url), 'utf8')
  .replace(/^import .*;\r?\n/m, '')
  .replace(/^export /gm, '');
const choices = runInNewContext(stripTypeScriptTypes(source) + '\nworkflowConditionChoices');

const refs = (steps, path) => Array.from(choices(steps, path, (step, nodePath) => step.type + ' ' + nodePath),
  option => option.value);
const ref = (path) => '${steps.' + path + '}';

test('only earlier steps from the current branch and its containing scopes are offered', () => {
  const steps = [
    { id: 1, type: 'android_accessibility', action: 'collection_read_pages' },
    {
      id: 2, type: 'if',
      then_steps: [
        { id: 3, type: 'gui_task', action: 'gui_operation' },
        { id: 4, type: 'if' },
        { id: 5, type: 'gui_task' },
      ],
      else_steps: [{ id: 6, type: 'gui_task' }],
    },
    { id: 7, type: 'if' },
  ];
  const original = JSON.stringify(steps);
  assert.deepEqual(refs(steps, 'root:1/then:1'),
    ['3.status', '3.output.response', '1.status', '1.output.pages', '1.output.lines', '1.output.end'].map(ref));
  assert.deepEqual(refs(steps, 'root:2'),
    ['2.status', '2.output.matched', '1.status', '1.output.pages', '1.output.lines', '1.output.end'].map(ref));
  assert.deepEqual(refs(steps, 'root:1/steps:0'), []);
  assert.deepEqual(refs(steps, 'root:9'), []);
  assert.equal(JSON.stringify(steps), original);
});

test('a loop break can select current iteration outputs with nearest-ID precedence', () => {
  const steps = [
    { id: 1, type: 'android_accessibility', action: 'collection_read_pages' },
    { id: 2, type: 'gui_task', action: 'collection_open_app' },
    {
      id: 3, type: 'loop',
      steps: [
        { id: 1, type: 'tool', tool_name: 'vlm_qa', inputs: { mode: 'summary', json_schema: { valid: {}, 'bad.key': {} } } },
        { id: 'invalid.id', type: 'gui_task', action: 'gui_operation' },
        { id: 4, type: 'tool', tool_name: 'vlm_qa', inputs: { mode: 'summary' } },
      ],
    },
    { id: 5, type: 'if' },
  ];
  assert.deepEqual(refs(steps, 'root:2'),
    ['4.status', '1.status', '1.output.response', '1.output.structured_output.valid', '2.status'].map(ref));
  assert.deepEqual(refs(steps, 'root:3'),
    ['3.status', '3.output.times', '3.output.broke_early', '2.status', '1.status', '1.output.pages', '1.output.lines',
      '1.output.end'].map(ref));
  assert.deepEqual(refs(steps, 'root:0'), []);
});
