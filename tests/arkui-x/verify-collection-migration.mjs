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

const [eleOpen, eleNavigate, eleList, eleSave] = JSON.parse(readConfig('default_ele_order')).steps;
assert.equal(eleOpen.task_description, undefined);
assert.equal(eleNavigate.action, 'gui_operation');
assert.ok(eleNavigate.arrival.all.length > 0);
assert.equal(eleList.action, 'collection_read_pages');
assert.equal(eleList.page_limit, 5);
assert.equal(eleList.direction, 'down');
assert.match(eleList.task_description, /门店.*(?:套餐|商品).*价格/s);
assert.equal(eleSave.action, 'collection_preview');
assert.equal(eleSave.allow_empty, true);

const [, nearOpenChat, nearFirstShot, nearFirstRead, nearPages] = JSON.parse(readConfig('default_weixin_chat')).steps;
assert.equal(nearOpenChat.conversation_title, '${context.contact_name}');
assert.deepEqual(nearOpenChat.task_inputs, [{ key: 'contact_name', label: '联系人或群聊名称', required: true }]);
assert.equal(nearFirstShot.action, 'screenshot');
assert.equal(nearFirstRead.inputs.time_context, 'capture_only');
assert.equal(nearPages.times, 4);
assert.equal(nearPages.steps[1].condition.left, nearPages.break_if.left);
for (const id of ['default_weixin_chat', 'default_weixin_today_chat']) {
  const saved = JSON.parse(readConfig(id));
  const conversation = saved.steps.find(step => step.conversation_title === '${context.contact_name}');
  delete conversation.task_inputs;
  saved.context.contact_name = '已保存群名';
  const migrated = migrate(JSON.stringify(saved), weibo, xhs);
  conversation.task_inputs = nearOpenChat.task_inputs;
  assert.deepEqual(JSON.parse(migrated), saved);
  assert.equal(migrate(migrated, weibo, xhs), migrated);
}

const [weiboOpen, weiboNavigate, weiboLoop, weiboSave] = JSON.parse(weibo).steps;
const weiboStart = [weiboOpen, weiboNavigate, weiboLoop.steps[0]];
assert.equal(weiboLoop.break_if.type, 'natural_language');
assert.match(weiboLoop.break_if.text, /第 50 名/);
assert.equal(weiboLoop.steps[0].rank_max, 50);
assert.equal(weiboSave.action, 'collection_preview');
assert.ok(!weibo.includes('weibo_rank1'));
assert.equal(weiboStart[0].ready_text, undefined);
assert.equal(weiboStart[1].ready_text, '微博实时热搜主榜');
assert.equal(weiboStart[1].check_arrival_before_action, false);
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

const priorWeibo = structuredClone(weiboStart);
priorWeibo[1].task_description = '如果已看到微博实时热搜主榜的数字名次和标题，直接结束。否则点击底部「发现」，打开「更多热搜」，进入「热搜」标签，核实显示带数字名次和标题的主榜。';
delete priorWeibo[1].allow_text_input;
delete priorWeibo[1].check_arrival_before_action;
priorWeibo[1].max_steps = 12;
const upgradedEntry = JSON.parse(migrate(JSON.stringify({ steps: priorWeibo }), weibo, xhs)).steps[1];
assert.deepEqual(upgradedEntry, { ...weiboStart[1], max_steps: 12 });
priorWeibo[1].task_description = '我自己设置的微博导航';
const manualEntry = JSON.stringify({ steps: priorWeibo });
assert.equal(migrate(manualEntry, weibo, xhs), manualEntry);

const leadReference = '${steps.3.output.first_ranked_title}';
const oldLead = { id: 5, type: 'if', condition: { left: leadReference, operator: '!=', right: '' },
  then_steps: [
    { id: 1, type: 'gui_task', action: 'gui_operation',
      task_description: `在微博实时热搜主榜上找数字名次为 1、标题完全为「${leadReference}」的条目。需要时先返回榜首。只打开这个条目，核实标题和公开正文已经可见。` },
    { id: 2, type: 'gui_action', action: 'screenshot', file_name: 'weibo_rank1.jpg' },
    { id: 6, type: 'tool', tool_name: 'vlm_qa', inputs: { blocking: true,
      question: `仅从当前截图核对新闻主题，逐字填写可见主题标题和公开正文。只在页面可以确认属于本次微博热搜榜第 1 名「${leadReference}」时填写 topic_title 和 summary，无法核实时两个字段留空。不要补写截图中看不到的内容。` } },
  ], else_steps: [], on_error: 'continue' };
const previousStock = { context: { note: '保留我的配置' },
  steps: [weiboOpen, weiboNavigate, { ...weiboStart[2], page_limit: 6 }, oldLead, weiboSave] };
const updatedStockRaw = migrate(JSON.stringify(previousStock), weibo, xhs);
const updatedStock = JSON.parse(updatedStockRaw);
assert.deepEqual(updatedStock.context, previousStock.context);
assert.deepEqual(updatedStock.steps, [weiboOpen, weiboNavigate, { ...weiboLoop, steps: [previousStock.steps[2]] }, weiboSave]);
assert.equal(migrate(updatedStockRaw, weibo, xhs), updatedStockRaw);

const customWeibo = structuredClone(previousStock);
customWeibo.steps.push({ id: 7, type: 'if', condition: { left: '${steps.3.output.lines}', operator: '>', right: 20 } });
assert.deepEqual(JSON.parse(migrate(JSON.stringify(customWeibo), weibo, xhs)).steps,
  customWeibo.steps.filter(step => step.id !== 5));
const customLead = structuredClone(previousStock);
customLead.steps[3].then_steps[0].task_description = '用户自定义榜首处理';
assert.equal(migrate(JSON.stringify(customLead), weibo, xhs), JSON.stringify(customLead));

const legacyWeibo = { steps: [
  { id: 1, type: 'android_accessibility', action: 'weibo_open_board' },
  { id: 2, type: 'android_accessibility', action: 'weibo_select_hot' },
  { id: 3, type: 'android_accessibility', action: 'weibo_read_hot', page_limit: 7 },
  { id: 4, type: 'android_accessibility', action: 'weibo_preview' },
] };
const migratedLegacyWeibo = JSON.parse(migrate(JSON.stringify(legacyWeibo), weibo, xhs));
assert.equal(migratedLegacyWeibo.steps[2].break_if.type, 'natural_language');
assert.equal(migratedLegacyWeibo.steps[2].steps[0].page_limit, 7);
assert.equal(migratedLegacyWeibo.steps[3].action, 'collection_preview');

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
assert.match(search.task_description, /\$\{context\.keyword\}.*指定分类/);
assert.match(search.ready_text, /\$\{context\.keyword\}.*公开笔记卡片/);
assert.deepEqual(search.task_inputs, [{ key: 'keyword', label: '搜索关键词', required: true, default_value: '自定义关键词' }]);
assert.equal(search.max_steps, 17);
assert.equal(read.task_description, '只采集可见标题');
assert.equal(read.page_limit, 2);
assert.equal(read.item_limit, 15);
assert.equal(save.action, 'collection_preview');

const savedNotes = JSON.parse(xhs);
const savedSearch = savedNotes.steps.find(step => step.name === '输入关键词并搜索');
delete savedSearch.task_inputs;
savedSearch.task_description = savedSearch.task_description.replace('${context.keyword}', '苏州园林');
savedSearch.ready_text = savedSearch.ready_text.replace('${context.keyword}', '苏州园林');
savedSearch.max_steps = 15;
savedNotes.context = { user_option: '继续保留' };
const upgradedNotes = migrate(JSON.stringify(savedNotes), weibo, xhs);
const expectedNotes = structuredClone(savedNotes);
expectedNotes.context.keyword = '苏州园林';
Object.assign(expectedNotes.steps[2], {
  task_description: savedSearch.task_description.replace('苏州园林', '${context.keyword}'),
  ready_text: savedSearch.ready_text.replace('苏州园林', '${context.keyword}'),
  task_inputs: [{ key: 'keyword', label: '搜索关键词', required: true, default_value: '苏州园林' }],
});
assert.deepEqual(JSON.parse(upgradedNotes), expectedNotes);
assert.equal(migrate(upgradedNotes, weibo, xhs), upgradedNotes);
savedNotes.context.keyword = '另一个搜索的值';
const collision = JSON.parse(migrate(JSON.stringify(savedNotes), weibo, xhs));
assert.deepEqual(collision.context, { ...savedNotes.context, keyword_2: '苏州园林' });
assert.match(collision.steps[2].ready_text, /\$\{context\.keyword_2\}/);
savedSearch.task_inputs = [];
const disabledNotes = JSON.stringify(savedNotes);
assert.equal(migrate(disabledNotes, weibo, xhs), disabledNotes);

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
