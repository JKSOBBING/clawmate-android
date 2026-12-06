import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';
import { androidPageTemplates } from './collection-workflow-source.mjs';

const resources = new URL('./template/entry/src/main/resources/rawfile/workflows/configs/', import.meta.url);
const weibo = fs.readFileSync(new URL('default_weibo_hot_search.json', resources), 'utf8');
const xhs = fs.readFileSync(new URL('default_xhs_public_notes.json', resources), 'utf8');
const source = fs.readFileSync(new URL('./adapters/platform/CollectionWorkflowMigration.ets', import.meta.url), 'utf8')
  .replace(/^import .*\n/m, '').replace(/^export /m, '');
const migrate = runInNewContext(stripTypeScriptTypes(source) + '\nmigrateCollectionWorkflow');

function upgraded(workflow) {
  const output = migrate(JSON.stringify(workflow), weibo, xhs);
  assert.equal(migrate(output, weibo, xhs), output, 'collection migration is idempotent');
  return JSON.parse(output);
}

function previousXhsSteps(keyword, category) {
  const [open, , search, read, save] = JSON.parse(xhs).steps;
  delete search.name;
  search.task_description = `在小红书搜索「${keyword}」的公开笔记，选择「${category}」分类。核对搜索词、分类和可见的公开笔记搜索结果。`;
  search.ready_text = `关键词「${keyword}」的小红书公开笔记搜索结果`;
  return [open, search, read, save];
}

{
  const customized = {
    metadata: { name: 'copy', description: '我的微信任务', extra: '保留此字段' },
    context: { contact_name: '已有联系人', saved: [1, 'two'] },
    extra_root: ['retain'],
    steps: [
      { id: 'open', type: 'android_accessibility', action: 'collection_open_app', package_name: 'com.tencent.mm', custom: 7 },
      { id: 7, type: 'loop', times: 4, steps: [
        { id: 1, type: 'gui_action', action: 'screenshot', file_name: 'chat_${loop.index}.jpg' },
        { id: 2, type: 'tool', tool_name: 'vlm_qa', inputs: {
          mode: 'summary', image: '${steps.1.output.image_b64}', time_context: 'capture_only', question: '保留原提示词',
          json_schema: { summary: { type: 'string' }, continue_history: { type: 'boolean' } }
        } },
        { id: 3, type: 'if', condition: { left: '${steps.2.output.structured_output.continue_history}', operator: '==', right: true },
          then_steps: [
            { id: 1, type: 'gui_action', action: 'swipe_with_coords', name: '保留旧坐标', start_x: 540, start_y: 800, end_x: 540,
              end_y: 2100, duration_ms: 800, swipe_basis: 'custom', on_error: 'continue' },
            { id: 'settle', type: 'gui_action', action: 'sleep', seconds: 2 }
          ],
          else_steps: [{ id: 8, type: 'gui_action', action: 'swipe', direction: 'up', extra: true }]
        }
      ] }
    ]
  };
  const result = upgraded(customized);
  assert.deepEqual(result.metadata, customized.metadata);
  assert.deepEqual(result.context, customized.context);
  assert.deepEqual(result.extra_root, customized.extra_root);
  assert.deepEqual(result.steps[0], { ...customized.steps[0], type: 'gui_task' });
  const subgraph = result.steps[1].steps;
  assert.deepEqual(subgraph.slice(0, 2), customized.steps[1].steps.slice(0, 2));
  const condition = subgraph[2];
  assert.deepEqual(condition.condition, customized.steps[1].steps[2].condition);
  const [swipe, wait] = condition.then_steps;
  assert.deepEqual(swipe, {
    ...customized.steps[1].steps[2].then_steps[0], type: 'gui_task', action: 'gui_operation',
    operation_mode: 'swipe', task_description: '按已配置的方向和坐标滑动。'
  });
  assert.equal(wait.id, 'settle');
  assert.equal(wait.operation_mode, 'wait');
  assert.equal(wait.seconds, 2);
  assert.equal(condition.else_steps[0].operation_mode, 'swipe');
  assert.equal(condition.else_steps[0].extra, true);
}

{
  const legacy = { steps: [
    { id: 6, type: 'android_accessibility', action: 'weibo_open_board' },
    { id: 'tab', type: 'android_accessibility', action: 'weibo_select_hot', target_text: '自选榜单入口' },
    { id: 2, type: 'android_accessibility', action: 'weibo_read_hot', item_limit: 4, private_option: 42 },
    { id: 4, type: 'android_accessibility', action: 'weibo_preview', name: '保存自己的热搜记录' }
  ] };
  const limited = upgraded(legacy);
  assert.deepEqual(limited.steps.map(step => step.id), [6, 'tab', 2, 4]);
  assert.equal(limited.steps[1].action, 'gui_operation');
  assert.match(limited.steps[1].task_description, /自选榜单入口/);
  assert.equal(limited.steps[2].item_limit, 4);
  assert.equal(limited.steps[2].private_option, 42);
  assert.deepEqual(limited.steps[2].collection_fields, JSON.parse(weibo).steps[2].collection_fields);
  assert.equal(limited.steps[3].name, legacy.steps[3].name);

  legacy.steps[2].item_limit = 0;
  const whole = upgraded(legacy);
  const lead = whole.steps[3];
  assert.equal(lead.type, 'if');
  assert.equal(lead.on_error, 'continue');
  assert.equal(lead.condition.left, '${steps.2.output.first_ranked_title}');
  const [operation, screenshot, summary] = lead.then_steps;
  assert.equal(operation.action, 'gui_operation');
  assert.notEqual(screenshot.id, 2, 'child step must not shadow the parent read output');
  assert.equal(new Set(lead.then_steps.map(step => step.id)).size, lead.then_steps.length, 'no duplicate child IDs');
  assert.equal(summary.inputs.image, '${steps.' + screenshot.id + '.output.image_b64}');
  assert.ok(summary.inputs.question.includes('${steps.2.output.first_ranked_title}'));
  assert.equal(whole.steps[4].id, 4);
}

{
  const legacy = { context: { name: '保留上下文' }, steps: [{ id: 1, type: 'if', then_steps: [
    { id: 5, type: 'android_accessibility', action: 'xhs_public_notes', text: '自定义关键词', target_text: '指定分类',
      task_description: '只抄录正文和地点', on_error: 'continue', unknown: { preserved: true } },
    { id: 6, type: 'tool', tool_name: 'custom', inputs: { value: '${steps.5.output.saved_summary}' } }
  ] }] };
  const branch = upgraded(legacy).steps[0].then_steps;
  const [open, reveal, search, read, save, consumer] = branch;
  assert.equal(new Set(branch.map(step => step.id)).size, branch.length);
  assert.deepEqual([open.action, reveal.action, search.action, read.action, save.action],
    ['collection_open_app', 'gui_operation', 'gui_operation', 'collection_read_pages', 'collection_preview']);
  assert.equal(open.type, 'gui_task');
  assert.equal(reveal.name, '打开搜索栏');
  assert.equal(reveal.on_error, 'continue');
  assert.equal(reveal.allow_text_input, false);
  assert.match(search.task_description, /自定义关键词.*指定分类/);
  assert.equal(read.task_description, '只抄录正文和地点');
  assert.equal(read.page_limit, 3);
  assert.equal(read.item_limit, 15);
  assert.equal(save.id, 5);
  assert.equal(save.on_error, 'continue');
  assert.deepEqual(save.unknown, { preserved: true });
  assert.deepEqual(consumer, legacy.steps[0].then_steps[1]);
  const unchanged = upgraded({ steps: [{ id: 1, type: 'android_accessibility', action: 'xhs_public_notes' }] });
  assert.equal(unchanged.steps[3].page_limit, 2);
}

{
  const previous = previousXhsSteps('全部', '视频');
  previous[1].id = 'search';
  previous[1].name = '保留自定义节点名';
  previous[1].on_error = 'continue';
  previous[1].extra = { preserved: true };
  previous[2].page_limit = 4;
  previous[2].direction = 'up';
  previous[2].task_description = '保留已编辑的采集要求';
  const laterStep = { id: 5, type: 'tool', tool_name: 'custom', inputs: { value: '${steps.search.output.response}' } };
  const saved = { metadata: { name: 'saved-copy' }, steps: [ ...previous, laterStep ] };
  const [open, reveal, search, read, save, consumer] = upgraded(saved).steps;
  assert.deepEqual(open, previous[0]);
  assert.equal(reveal.id, 3);
  assert.equal(reveal.on_error, 'continue');
  assert.equal(reveal.allow_text_input, false);
  assert.equal(search.id, previous[1].id);
  assert.equal(search.name, previous[1].name);
  assert.equal(search.on_error, previous[1].on_error);
  assert.deepEqual(search.extra, previous[1].extra);
  assert.match(search.task_description, /完整关键词「全部」.*选择「视频」分类/);
  assert.equal(search.ready_text, JSON.parse(xhs).steps[2].ready_text.replace('「上海城市漫步」', '「全部」'));
  assert.deepEqual(read, previous[2]);
  assert.deepEqual(save, previous[3]);
  assert.deepEqual(consumer, laterStep);

  const authored = structuredClone(saved);
  authored.steps[1].task_description += '只看我指定的手工筛选条件。';
  assert.deepEqual(upgraded(authored), authored);
  const unrelated = structuredClone(saved);
  unrelated.steps[0].package_name = 'com.example.other';
  assert.deepEqual(upgraded(unrelated), unrelated);
}

{
  const previous = JSON.parse(xhs);
  const opener = previous.steps[1];
  delete opener.allow_text_input;
  previous.steps[2].ready_text = previousXhsSteps('上海城市漫步', '全部')[1].ready_text;
  opener.name = '保留原节点名称';
  opener.extra = { preserved: true };
  const migrated = upgraded(previous);
  assert.deepEqual(migrated.steps[1], { ...opener, allow_text_input: false });
  assert.deepEqual(migrated.steps.slice(2), previous.steps.slice(2));

  const edited = structuredClone(previous);
  edited.steps[1].ready_text += '，并且保持筛选面板打开';
  assert.deepEqual(upgraded(edited), edited);
  const explicit = structuredClone(previous);
  explicit.steps[1].allow_text_input = true;
  assert.deepEqual(upgraded(explicit), explicit);
}

for (const canonical of [weibo, xhs]) {
  assert.equal(migrate(canonical, weibo, xhs), canonical, 'canonical stock is unchanged');
}
{
  const legacy = { steps: [{ id: 1, type: 'gui_task', action: 'collection_navigate', target_id: 'old_resource' }] };
  const operation = upgraded(legacy).steps[0];
  assert.equal(operation.action, 'gui_operation');
  assert.equal(operation.target_id, 'old_resource');
  assert.equal(operation.task_description, '');
}

const reference = new URL('../.arkui-x-validation/reference/entry/src/main/resources/rawfile/workflows/configs/', import.meta.url);
const templates = androidPageTemplates(id => fs.readFileSync(new URL(id + '.json', reference), 'utf8'));
for (const template of templates.filter(entry => entry.prePaletteSteps !== undefined)) {
  const current = JSON.parse(template.raw);
  const before = { ...current, steps: template.prePaletteSteps };
  assert.deepEqual(upgraded(before), current, template.id + ' retains exact stock WeChat recognition');
}

{
  const storageUrl = new URL('../.arkui-x-validation/application/project/entry/src/main/ets/utils/WorkflowStorage.ets', import.meta.url);
  const storageSource = fs.readFileSync(storageUrl, 'utf8');
  const methodNames = ['readTaskWorkflowJson', 'readStoredTaskWorkflowJson', 'normalizeCollectionGraph',
    'taskWithLatestValidConfig', 'saveTasks', 'writeConfig', 'writeTaskIndex'];
  const methods = methodNames.map(name => {
    const match = storageSource.match(new RegExp('^  (?:private )?(static ' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const files = new Map();
  const Storage = runInNewContext(stripTypeScriptTypes(`
    class WorkflowStorage {
      ${methods.join('\n')}
      static validateWorkflowJson(raw: string) { return JSON.parse(raw); }
      static prepareSwipeJson(raw: string) { return raw; }
      static migrateLegacyChatWorkflow() { return ''; }
      static androidWorkflowFallback(id: string) { return id === 'default_weibo_hot_search' ? weibo : xhs; }
      static isCodeDefinedDefaultTaskId(id: string) { return id.startsWith('default_'); }
      static configPath(_root: string, name: string) { return name; }
      static indexPath() { return 'task-index.json'; }
      static ensureWorkspace() {}
      static readText(path: string) { return files.get(path); }
      static writeText(path: string, value: string) { files.set(path, value); }
      static titleForWorkflow(workflow: WorkflowDefinition) { return workflow.metadata.description; }
      static sourceForWorkflow(workflow: WorkflowDefinition) { return workflow.metadata.name; }
    }
    WorkflowStorage;
  `), { files, weibo, xhs, migrateCollectionWorkflow: migrate, stringifyJsonCompat: JSON.stringify });
  const before = {
    id: 'default_xhs_public_notes', sceneId: 5, enabled: false, configFileName: 'stored.json', isUserModified: true,
    title: '已编辑标题', source: 'user-workflow', icon: 'Social', iconColor: 'blue',
    lastStatus: '原运行状态', lastRun: '原运行时刻', lastMessage: '原运行信息',
    workflowJson: JSON.stringify({ steps: [{ id: 1, type: 'android_accessibility', action: 'xhs_public_notes', text: '旧索引关键词' }] })
  };
  files.set(before.configFileName, JSON.stringify({
    metadata: { name: before.source, description: before.title },
    context: { memo: '保留上下文' },
    steps: previousXhsSteps('最近保存的关键词', '图文')
  }));
  const migrated = Storage.taskWithLatestValidConfig('/fixture', before);
  assert.equal(migrated.id, before.id);
  assert.equal(migrated.title, before.title);
  assert.equal(migrated.lastRun, before.lastRun);
  assert.equal(migrated.lastStatus, before.lastStatus);
  assert.equal(migrated.lastMessage, before.lastMessage);
  assert.equal(migrated.enabled, false);
  assert.equal(migrated.isUserModified, true);
  assert.match(migrated.workflowJson, /保留上下文/);
  assert.match(migrated.workflowJson, /最近保存的关键词/);
  assert.match(migrated.workflowJson, /打开搜索栏/);
  assert.match(migrated.workflowJson, /选择「图文」分类/);
  assert.doesNotMatch(migrated.workflowJson, /旧索引关键词/);
  Storage.saveTasks('/fixture', [migrated]);
  assert.equal(files.get(before.configFileName), migrated.workflowJson);
  assert.equal(JSON.parse(files.get('task-index.json')).tasks[0].workflowJson, migrated.workflowJson);
  assert.equal(Storage.taskWithLatestValidConfig('/fixture', migrated), migrated);
}
console.log('Collection migrations preserve nested logic, editable settings, step IDs and references.');
