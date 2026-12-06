import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const root = new URL('../../entry/src/main/', import.meta.url);
const resources = new URL('resources/rawfile/workflows/configs/', root);
const readConfig = id => fs.readFileSync(new URL(id + '.json', resources), 'utf8');
const weibo = readConfig('default_weibo_hot_search');
const xhs = readConfig('default_xhs_public_notes');
const source = fs.readFileSync(new URL('ets/platform/CollectionWorkflowMigration.ets', root), 'utf8')
  .replace(/^import .*\n/m, '').replace(/^export /m, '');
const migrate = runInNewContext(stripTypeScriptTypes(source) + '\nmigrateCollectionWorkflow');

function audit(steps) {
  assert.equal(new Set(steps.map(step => String(step.id))).size, steps.length);
  for (let i = 0; i < steps.length; i++) {
    const step = steps[i];
    if (step.type === 'gui_task') {
      assert.ok(['collection_open_app', 'gui_operation'].includes(step.action));
    } else if (step.type === 'android_accessibility') {
      assert.ok(['collection_read_pages', 'collection_preview'].includes(step.action));
    } else if (step.type === 'gui_action' && step.action === 'screenshot') {
      const summary = steps[++i];
      assert.equal(summary?.tool_name, 'vlm_qa');
      assert.equal(summary.inputs.mode, 'summary');
      assert.equal(summary.inputs.image, '${steps.' + step.id + '.output.image_b64}');
    } else {
      assert.ok(['if', 'loop'].includes(step.type));
    }
    for (const branch of [step.steps, step.then_steps, step.else_steps]) {
      if (branch) audit(branch);
    }
  }
}

const files = fs.readdirSync(resources).filter(name => /^default_.*\.json$/.test(name));
assert.equal(files.length, 12);
for (const file of files) {
  const raw = fs.readFileSync(new URL(file, resources), 'utf8');
  audit(JSON.parse(raw).steps);
  assert.equal(migrate(raw, weibo, xhs), raw);
}

const [eleOpen, eleNavigate, elePages, eleSave] = JSON.parse(readConfig('default_ele_order')).steps;
assert.equal(eleOpen.task_description, undefined);
assert.equal(eleNavigate.action, 'gui_operation');
const [eleList, eleCards, eleAdvance] = elePages.steps;
assert.equal(eleList.result_mode, 'inspect');
assert.equal(eleCards.times, '${steps.' + eleList.id + '.output.lines}');
const [eleDetail, eleRead, eleReturn] = eleCards.steps;
assert.match(eleDetail.task_description, /\$\{steps\.2\.output\.items\}/);
assert.equal(eleRead.condition.left, '${steps.' + eleDetail.id + '.status}');
assert.equal(eleRead.then_steps[0].result_mode, 'append');
assert.equal(eleReturn.action, 'gui_operation');
assert.equal(eleAdvance.then_steps[0].operation_mode, 'swipe');
assert.equal(elePages.break_if.left, '${steps.' + eleList.id + '.output.end}');
assert.equal(eleSave.action, 'collection_preview');
assert.equal(eleSave.allow_empty, true);

const weiboStart = JSON.parse(weibo).steps.slice(0, 3);
assert.equal(weiboStart[0].ready_text, undefined);
assert.equal(weiboStart[1].ready_text, '微博实时热搜主榜');
const savedWeibo = structuredClone(weiboStart);
savedWeibo[0].ready_text = weiboStart[1].ready_text;
savedWeibo[0].name = '我的微博';
savedWeibo[2].item_limit = 4;
savedWeibo.splice(1, 0, { id: 18, type: 'gui_task', action: 'gui_operation', operation_mode: 'wait', seconds: 2 });
const savedGraph = { context: { user_parameter: '保留' }, steps: [{ id: 1, type: 'loop', times: 1, steps: savedWeibo }] };
const migratedWeibo = migrate(JSON.stringify(savedGraph), weibo, xhs);
delete savedWeibo[0].ready_text;
assert.deepEqual(JSON.parse(migratedWeibo), savedGraph);
assert.equal(migrate(migratedWeibo, weibo, xhs), migratedWeibo);
savedWeibo[0].ready_text = weiboStart[1].ready_text;
savedWeibo[0].task_description = '我的打开节点需要确认榜单';
const customizedWeibo = JSON.stringify(savedGraph);
const explicitlyNavigated = migrate(customizedWeibo, weibo, xhs);
const customizedSteps = JSON.parse(explicitlyNavigated).steps[0].steps;
assert.equal(customizedSteps[0].ready_text, undefined);
assert.equal(customizedSteps[0].task_description, undefined);
assert.equal(customizedSteps[1].action, 'gui_operation');
assert.equal(customizedSteps[1].task_description, '我的打开节点需要确认榜单');
assert.equal(customizedSteps[1].ready_text, '微博实时热搜主榜');
assert.deepEqual(customizedSteps.slice(2), savedWeibo.slice(1));
assert.equal(migrate(explicitlyNavigated, weibo, xhs), explicitlyNavigated);

const page = fs.readFileSync(new URL('ets/pages/task/TaskPage.ets', root), 'utf8');
const palette = page.match(/const NODE_TEMPLATES:[^\n]+\n([\s\S]*?)\n\];/)[1];
assert.deepEqual([...palette.matchAll(/key: '([^']+)'/g)].map(match => match[1]), [
  'open_app', 'gui_task', 'collection_read_pages', 'shot_summary', 'collection_preview', 'if', 'for_loop',
]);

const oldXhs = {
  metadata: { description: '原任务名' },
  context: { keyword: '自定义关键词', category: '指定分类', prompt: '只采集可见标题', private_option: '保留' },
  steps: [
    { type: 'gui_task', id: 11, task_description: '打开小红书', name: '已有打开节点' },
    { type: 'gui_task', id: 12, max_steps: 17, task_description: '搜索「${context.keyword}」的公开笔记，选择「${context.category}」分类。${context.prompt}' },
  ],
};
const convertedRaw = migrate(JSON.stringify(oldXhs), weibo, xhs);
const converted = JSON.parse(convertedRaw);
audit(converted.steps);
assert.equal(migrate(convertedRaw, weibo, xhs), convertedRaw);
assert.deepEqual(converted.metadata, oldXhs.metadata);
assert.deepEqual(converted.context, oldXhs.context);
const [open, reveal, search, read, save] = converted.steps;
assert.deepEqual([open.id, search.id], [11, 12]);
assert.equal(open.name, '已有打开节点');
assert.equal(reveal.allow_text_input, false);
assert.match(search.task_description, /自定义关键词.*指定分类/);
assert.match(search.ready_text, /自定义关键词.*公开笔记卡片/);
assert.equal(search.max_steps, 17);
assert.equal(read.task_description, '只采集可见标题');
assert.equal(read.page_limit, 2);
assert.equal(read.item_limit, 15);
assert.equal(save.action, 'collection_preview');

const nested = { steps: [{ id: 1, type: 'loop', times: 2, steps: [{ id: 1, type: 'if',
  then_steps: [{ id: 1, type: 'gui_action', action: 'swipe_with_coords', start_x: 10, start_y: 40, end_x: 10, end_y: 80, duration_ms: 700 }],
  else_steps: [{ id: 1, type: 'gui_action', action: 'sleep', seconds: 3 }],
}] }] };
const deep = JSON.parse(migrate(JSON.stringify(nested), weibo, xhs));
audit(deep.steps);
const condition = deep.steps[0].steps[0];
assert.equal(condition.then_steps[0].operation_mode, 'swipe');
assert.equal(condition.then_steps[0].duration_ms, 700);
assert.equal(condition.then_steps[0].start_y, 40);
assert.equal(condition.else_steps[0].operation_mode, 'wait');
assert.equal(condition.else_steps[0].seconds, 3);
console.log('12 templates use the seven library nodes, including migrated refactor search and nested operations.');
