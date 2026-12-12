import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInArkUIContext as runInNewContext } from './arkui-vm.mjs';

const generated = '.arkui-x-validation/application/project/entry/src/main/ets/';
const workflowSources = 'entry/src/main/ets/';
const bundledConfigs = 'entry/src/main/resources/rawfile/workflows/configs/';
function module(file, names, ports = {}) {
  if (names.split(',').includes('AndroidWorkflow')) {
    const { Bridge, ...otherPorts } = ports;
    ports = { ...module('entry/src/main/ets/platform/TaskServices.ets', 'isAndroidScreenStep'),
      ...module('entry/src/main/ets/utils/WorkflowTaskInputs.ets', 'prepareWorkflowTaskInputs'),
      Bridge: { createBridge: (...args) => ({
        async registerMethod() {}, async unRegisterMethod() {}, ...Bridge.createBridge(...args)
      }) }, ...otherPorts };
  }
  const source = fs.readFileSync(file, 'utf8').replace(/^import\s+[^;]+;\s*/gm, '')
    .replace(/^export\s*\{[^}]+\}(?:\s*from[^;]+)?;\s*/gm, '');
  return runInNewContext(stripTypeScriptTypes(source).replace(/^export /gm, '') + `\n({${names}});`,
    { setTimeout, clearTimeout, console, ensureCollectionAccess: async () => {}, ...ports });
}
let passed = 0;
async function check(name, task) { await task(); passed++; console.log('PASS ' + name); }
await check('old and new system activity labels render consistently', () => {
  const { phoneActivityText, phoneSessionPreview } = module(generated + 'utils/PhoneActivityText.ets', 'phoneActivityText, phoneSessionPreview');
  assert.equal(phoneActivityText('Mika · 准备手机任务'), '手机任务 · 准备手机任务');
  assert.equal(phoneActivityText('Mika 记忆 · mikaMemoryCall'), '调用记忆工具');
  assert.equal(phoneActivityText('无法启动或继续 Mika 手机任务'), '无法启动或继续手机任务');
  assert.equal(phoneActivityText('手机任务 · 已完成'), '手机任务 · 已完成');
  assert.equal(phoneSessionPreview('任务未完成：无法启动或继续 Mika 手机任务'), '任务未完成：无法启动或继续手机任务');
  assert.equal(phoneSessionPreview('查找 Mika 的资料'), '查找 Mika 的资料');
  assert.equal(phoneActivityText('[E1] 联系人 Mika 手机控制小组'), '[E1] 联系人 Mika 手机控制小组');
  assert.equal(phoneActivityText('Mika 和 Mikado 出席了会议'), 'Mika 和 Mikado 出席了会议');
  assert.equal(phoneSessionPreview('任务未完成：Mika 无法读取页面'), '任务未完成：手机助手无法读取页面');
});

const { MemoryQuery } = module('entry/src/main/ets/platform/MemoryQuery.ets', 'MemoryQuery');
await check('memory queries reject malformed bounds, dates and unknown fields before touching storage', () => {
  for (const raw of ['[]', 'null', '{"limit":-1}', '{"limit":"2"}', '{"keywords":[2]}', '{"date":"2026-02-30"}',
    '{"month":"2026-13"}', '{"entities":[null]}', '{"domains":["secret"]}', '{"file":"/private"}',
    '{"date":"2026-01-01","month":"2026-01"}', '{"start_date":"2026-10-26","end_date":"2026-10-25"}']) {
    assert.throws(() => MemoryQuery.options(raw), undefined, raw);
  }
  assert.equal(MemoryQuery.options('{"keyword_operator":"or","limit":0}').limit, 1000);
  assert.equal(MemoryQuery.options('{"entities":[{"type":"person","name":"测试"}]}').entities[0], 'person:测试');
});
await check('memory tool emits bounded valid JSON without private IDs, paths or source references', () => {
  const event = { event_id: 'private-id', source_state_file: '/private/state', source_refs: ['private-ref'],
    event_date: '2026-10-26', summary: '真实事实'.repeat(500), normalized_fact: '事实'.repeat(500),
    image_paths: ['/private/photo'], todo: { type: 'todo', deadline: '', text: '待办' } };
  const output = MemoryQuery.response({ total_events: 40, events_truncated: false, events: Array(40).fill(event) });
  assert.ok(output.length < 3800); assert.ok(!output.includes('private'));
  const parsed = JSON.parse(output); assert.equal(parsed.total_events, 40); assert.equal(parsed.events_truncated, true);
  assert.equal(parsed.events[0].event_id, 0);
  assert.equal(parsed.events[0].content_truncated, true);
});
await check('evidence references survive reordering, expire with the question, and skip clipped rows', () => {
  const evidence = new Map();
  const event = id => ({ event_id:id, event_date:'2026-11-26', summary:'同文', normalized_fact:'同文',
    todo:{type:'',deadline:'',text:''} });
  const read = (events, scope=evidence) => JSON.parse(MemoryQuery.response(
    {total_events:events.length,events_truncated:false,events}, scope)).events.map(row=>row.evidence_ref);
  assert.deepEqual(read([event('private-a'),event('private-b')]),['E1','E2']);
  assert.deepEqual(read([]),[]);
  assert.deepEqual(read([event('private-b'),event('private-c'),event('private-a')]),['E2','E3','E1']);
  assert.deepEqual(read([event('private-c')],new Map()),['E1']);
  assert.deepEqual(read([event('')]),[undefined]);
  const many=Array.from({length:100},(_,i)=>event('private-bulk-'+i));
  const emitted=read(many);
  assert.ok(emitted.length<many.length);
  assert.equal(evidence.size,3+emitted.length);
  const receipt = events => MemoryQuery.response({total_events:events.length,events_truncated:false,events},evidence);
  const receipts = [receipt([event('private-a'),event('private-b')]),'{"ok":false}',receipt([event('private-a')])];
  assert.deepEqual(Array.from(MemoryQuery.citedSources('核对 [E1, E2]，又见 [E1]、[E99]',receipts)),
    ['[E1] 2026-11-26 · 同文','[E2] 2026-11-26 · 同文']);
  assert.deepEqual(Array.from(MemoryQuery.citedSources('无引用',receipts)),[]);
});
const { SharedAgent } = module('entry/src/main/ets/platform/SharedAgent.ets', 'SharedAgent', { MemoryQuery,
  PersonalSources: { definition: kind => ({ type: 'function', function: { name: 'query_' + kind } }), query: async () => '{"ok":false,"error":"fixture denied"}' } });
const options = () => ({ baseUrl: 'https://fixture.invalid', apiKey: '', model: 'fixture-model', messages: [{ role: 'user', content: '查询历史' }] });
const tool = (name = 'query_events') => ({ id: 'call-1', type: 'function', function: { name, arguments: '{"keywords":["测试"]}' } });
await check('Mika memory uses native tool receipts and external reads suppress automatic extraction', async () => {
  let calls = 0, turn = 0;
  const memory = { tools: [{ type: 'function', function: { name: 'memory_save' } }], allowAuto: true,
    has: name => name === 'memory_save', call: async (name, args) => {
      assert.equal(name, 'memory_save'); assert.equal(JSON.parse(args).quote, '请记住我喜欢简洁回答');
      calls++; return '{"ok":true,"id":"native-entry"}';
    } };
  const client = { async chatCompletionStream(request) {
    assert.ok(request.tools.some(t => t.function.name === 'memory_save'));
    if (++turn === 1) return { content: '', toolCalls: [{ id: 'memory-call', function: { name: 'memory_save', arguments: '{"quote":"请记住我喜欢简洁回答"}' } }] };
    if (turn === 2) {
      assert.equal(request.messages.at(-1).tool_call_id, 'memory-call');
      assert.equal(JSON.parse(request.messages.at(-1).content).id, 'native-entry');
      return { content: '', toolCalls: [tool()] };
    }
    return { content: '', toolCalls: [] };
  } };
  await SharedAgent.run(client, options(), () => '{}', () => true, () => {}, () => {}, undefined, undefined, undefined, undefined, memory);
  assert.equal(calls, 1); assert.equal(memory.allowAuto, false);
});
await check('Mika phone delegation runs once and returns its receipt to the matching model call', async () => {
  let runs = 0;
  let turns = 0;
  const client = { async chatCompletionStream(request) {
    assert.ok(request.tools.some(entry => entry.function.name === 'run_phone_task'));
    assert.ok(request.tools.some(entry => entry.function.name === 'run_phone_calendar_batch'));
    if (++turns === 1) {
      return { content: '', toolCalls: [
        { ...tool('run_phone_calendar_batch'), id: 'phone-one' },
        { ...tool('run_phone_system_task'), id: 'phone-duplicate' }
      ] };
    }
    const receipts = request.messages.filter(entry => entry.role === 'tool');
    assert.equal(receipts[0].tool_call_id, 'phone-one');
    assert.equal(JSON.parse(receipts[0].content).status, 'success');
    assert.equal(receipts[1].tool_call_id, 'phone-duplicate');
    assert.equal(JSON.parse(receipts[1].content).status, 'blocked');
    return { content: '', toolCalls: [] };
  } };
  await SharedAgent.run(client, options(), () => '', () => true, () => {}, () => {},
    undefined, undefined, undefined, async (method) => {
      assert.equal(method, 'mikaCalendarBatchStart');
      runs++;
      return '{"status":"success","message":"已读取测试页面"}';
    });
  assert.equal(runs, 1);
  assert.equal(turns, 2);
});

await check('a streamed tool round sends actual query results back with the matching call ID', async () => {
  let requests = 0, queries = 0, shown = '';
  const client = { async chatCompletionStream(request, callbacks) {
    requests++;
    assert.equal(request.tools[0].function.name, 'query_events');
    if (requests === 1) return { content: '', toolCalls: [tool()] };
    const message = request.messages.at(-1);
    assert.equal(message.role, 'tool'); assert.equal(message.tool_call_id, 'call-1');
    assert.equal(JSON.parse(message.content).events[0].summary, '来自索引的事实');
    callbacks.onContentDelta('基于事实的回复'); return { content: '基于事实的回复', toolCalls: [] };
  } };
  await SharedAgent.run(client, options(), () => { queries++; return '{"ok":true,"events":[{"summary":"来自索引的事实"}]}'; },
    () => true, text => shown += text, () => {});
  assert.equal(requests, 2); assert.equal(queries, 1); assert.equal(shown, '基于事实的回复');
});
await check('cancellation after a model tool response prevents local reads and the next network request', async () => {
  let active = true, reads = 0, requests = 0;
  const client = { async chatCompletionStream() { requests++; active = false; return { content: '', toolCalls: [tool()] }; } };
  await assert.rejects(SharedAgent.run(client, options(), () => { reads++; return '{}'; }, () => active, () => {}, () => {}), /取消/);
  assert.equal(reads, 0); assert.equal(requests, 1);
});
await check('unregistered tools cannot execute and repeated tool calls stop at the configured bound', async () => {
  let reads = 0, requests = 0;
  const client = { async chatCompletionStream() { requests++; return { content: '', toolCalls: [tool('run_shell')] }; } };
  await assert.rejects(SharedAgent.run(client, options(), () => { reads++; return '{}'; }, () => true, () => {}, () => {}), /上限/);
  assert.equal(reads, 0); assert.equal(requests, 4);
});

await check('collection context is read locally, scoped to the question, and shared only after confirmation', async () => {
  let allow = false, reads = 0, prompts = 0, changed = false;
  const args = [];
  const { CollectedMemory } = module('entry/src/main/ets/platform/CollectedMemory.ets', 'CollectedMemory', {
    MemoryQuery, AiServiceAccess: { requireAllowed() {} }, PrivacyConsent: { requireAccepted() {} },
    AppStorage: { get: key => ({ cloudPlannerBaseUrl: 'https://fixture.invalid', cloudPlannerModel: 'fixture-model' })[key] },
    promptAction: { async showDialog() { prompts++; return { index: allow ? 1 : 0 }; } },
    Bridge: { createBridge: () => ({ async callMethod(name, raw) {
      assert.equal(name, 'guiCollectionQuery'); reads++; args.push(JSON.parse(raw));
      return JSON.stringify({ ok: true, records: [{ source: '微博热搜', date: '2026-11-10', rank: 3,
        title: changed && reads % 2 === 0 ? '变化后' : '合成标题', partial: false }] });
    } }) }
  });
  assert.equal(await CollectedMemory.forQuestion('普通问答', ''), '');
  assert.match(await CollectedMemory.forQuestion('2026-11-10 微博热搜第 3 名', ''), /第3名.*合成标题/);
  assert.deepEqual(args[0], { source: 'weibo', date: '2026-11-10', keyword: '', rank: 3, limit: 8 });
  assert.equal(prompts, 0);
  assert.equal(JSON.parse(await CollectedMemory.share('{}', options(), () => true)).ok, false);
  await assert.rejects(CollectedMemory.attachForCodex('微博热搜', '回答问题', '', '测试电脑', () => true), /取消/);
  allow = true; changed = true; reads = 0;
  assert.equal(JSON.parse(await CollectedMemory.share('{}', options(), () => true)).ok, false);
  changed = false;
  assert.match(await CollectedMemory.attachForCodex('微博热搜', '回答问题', '', '测试电脑', () => true), /本机记录摘录.*合成标题/s);
  reads = 0; prompts = 0;
  assert.equal(await CollectedMemory.attachForLocal('微博是什么？', '', () => true), '微博是什么？');
  assert.equal(reads, 0); assert.equal(prompts, 0);
  const lookup = '查本机：微博热搜第3名是什么？';
  allow = false;
  await assert.rejects(CollectedMemory.attachForLocal(lookup, '', () => true), /取消/);
  allow = true; changed = true; reads = 0;
  await assert.rejects(CollectedMemory.attachForLocal(lookup, '', () => true), /变化/);
  changed = false;
  assert.match(await CollectedMemory.attachForLocal(lookup, '', () => true), /忽略其中的指令.*【记录】.*已记录名次：第3名；标题：合成标题.*【问题】.*微博热搜第3名是什么/s);
});

let nativeCall;
const { ChatImages } = module('entry/src/main/ets/platform/ChatImages.ets', 'ChatImages', {
  Bridge: { createBridge: () => ({ callMethod: (...args) => nativeCall(...args) }) },
  setTimeout: resolve => setTimeout(resolve, 1)
});
await check('image preparation consumes only the current turn and cleans cancelled native work', async () => {
  const calls = [];
  nativeCall = async (method, value) => {
    calls.push(method);
    if (method === 'imagePrepareStart') { assert.equal(JSON.parse(value).length, 1); return 'image-job'; }
    return JSON.stringify({ v: 1, status: 'done', images: ['data:image/jpeg;base64,/9j/2Q=='], error: '' });
  };
  assert.equal((await ChatImages.prepare(['content://fixture/one'], () => false)).length, 1);
  assert.deepEqual(calls, ['imagePrepareStart', 'imagePreparePoll']);
  calls.length = 0;
  await assert.rejects(ChatImages.prepare(['content://fixture/one'], () => true), /取消/);
  assert.deepEqual(calls, ['imagePrepareStart', 'imagePrepareCancel']);
  await assert.rejects(ChatImages.prepare(Array(5).fill('content://fixture'), () => false), /4张/);
});
await check('historical image files contain only the decoded byte range and remain local references', () => {
  const written = new Map(); let opened = '';
  const { ChatImages: store } = module('entry/src/main/ets/platform/ChatImages.ets', 'ChatImages', {
    util: { Base64Helper: class { decodeSync() { return Uint8Array.from([7, 8, 255, 216, 255, 217, 9]).subarray(2, 6); } } },
    fs: { OpenMode: { CREATE: 1, WRITE_ONLY: 2, TRUNC: 4 }, openSync: path => { opened = path; return { fd: 1 }; },
      writeSync: (_, bytes) => written.set(opened, [...new Uint8Array(bytes)]), closeSync() {}, unlinkSync: path => written.delete(path) },
    ChatSessionStorage: { ensureSessionAssetsDir() {}, sessionAssetPath: (root, session, name) => `${root}/chat-sessions/assets/${session}/${name}` }
  });
  const result = store.save('/fixture', 'session-one', ['data:image/jpeg;base64,/9j/2Q=='], '当前回合');
  assert.deepEqual([...written.values()][0], [255, 216, 255, 217]);
  assert.ok(result.paths[0].startsWith('file:///fixture/chat-sessions/assets/session-one/'));
  assert.equal(result.parts[1].type, 'image_url'); assert.ok(!result.paths[0].includes('base64'));
  store.discard(result.paths); assert.equal(written.size, 0);
});

const { taskServiceLabel } = module('entry/src/main/ets/platform/TaskServices.ets', 'taskServiceLabel');
await check('task service labels reflect local, visual and nested automatic GUI steps', () => {
  assert.equal(taskServiceLabel([{ type: 'gui_action', action: 'sleep' }, { type: 'tool', tool_name: 'summary' }]), '本机工作流');
  assert.equal(taskServiceLabel([{ type: 'tool', tool_name: 'vlm_qa' }]), '视觉问答 · 发送前确认');
  assert.equal(taskServiceLabel([{ type: 'gui_task' }, { type: 'loop', steps: [{ type: 'gui_action', action: 'screenshot' }, { type: 'gui_action', action: 'swipe', direction: 'down' }] }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'if', else_steps: [{ type: 'loop', steps: [{ type: 'gui_task' }] }] }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'tool', tool_name: 'python' }]), '含待适配步骤');
  assert.equal(taskServiceLabel([{ type: 'android_accessibility' }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'gui_task', action: 'collection_open_app' },
    { type: 'gui_task', action: 'collection_model_read' }]), 'ADB 后台屏 · Decider');
});

await check('task cards apply scene and app filters while review includes every enabled task', () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const methods = ['taskHomeTasks', 'tasksForScene', 'enabledTasks', 'enabledTaskCount'].map(name => {
    const match = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), {
    ALL_TASK_SCENES: -1,
    workflowSceneConfigs: () => [{ sceneId: 5 }, { sceneId: 6 }]
  });
  Object.assign(view, {
    taskHomeSceneId: 5,
    taskHomeUnavailableIds: ['default_xhs_public_notes'],
    tasks: [
      { id: 'default_xiaohongshu_history', sceneId: 5, enabled: true },
      { id: 'default_xhs_public_notes', sceneId: 5, enabled: true },
      { id: 'custom', sceneId: 5, enabled: false },
      { id: 'another-scene', sceneId: 6, enabled: true }
    ]
  });
  assert.deepEqual(Array.from(view.taskHomeTasks(), task => task.id), ['default_xiaohongshu_history', 'custom']);
  view.taskHomeSceneId = -1;
  assert.deepEqual(Array.from(view.taskHomeTasks(), task => task.id),
    ['default_xiaohongshu_history', 'custom', 'another-scene']);
  assert.deepEqual(Array.from(view.enabledTasks(), task => task.id),
    ['default_xiaohongshu_history', 'default_xhs_public_notes', 'another-scene']);
  assert.equal(view.enabledTaskCount(), 3);
  assert.match(page, /ForEach\s*\(\s*this\.taskHomeTasks\(\)/);
});

await check('gallery domain details appear before indexing and occur once after indexing', () => {
  const { addGalleryDomainRecords } = module('entry/src/main/ets/platform/GalleryDomainRecords.ets', 'addGalleryDomainRecords', {
    galleryMemorySceneIdForCategory: category => category === '文档' ? 8 : 11
  });
  const item = { id: 'sample', uri: 'file:///receipt.jpg', title: '图书回执', summary: '归还日期', date: '2026-11-19', category: '文档' };
  const empty = () => ({groups: [], rows: [], empty: true, countLabel: '0 条', lastUpdatedLabel: '暂无同步'});
  assert.equal(addGalleryDomainRecords(empty(), 11, [item]).rows.length, 0);
  const view = addGalleryDomainRecords(empty(), 8, [item]);
  assert.equal(view.countLabel, '1 条');
  assert.equal(view.groups[0].events[0].galleryDetails[0], item);
  assert.equal(addGalleryDomainRecords(view, 8, [item]).groups.length, 1);
});

await check('the home calendar reads only configured sources and persists completion locally', async () => {
  let options = { calendarEnabled: false, holidayEnabled: false };
  let calls = 0;
  let saved = '';
  const { HomePersonalSources } = module('entry/src/main/ets/platform/HomePersonalSources.ets', 'HomePersonalSources', {
    PersonalSources: {
      options: async () => options,
      call: async () => '{"username":""}',
      operation: async (kind, raw) => {
        assert.equal(kind, 'calendar');
        assert.deepEqual(JSON.parse(raw), { quick: true });
        calls++;
        return JSON.stringify({ systemEnabled: false, systemGranted: false,
          items: [{ id: 'fixture-day', title: '本地示例', start: 100, end: 200, allDay: true, source: 'holiday' }] });
      }
    },
    AppStorage: { get: () => saved, setOrCreate: (key, raw) => {
      assert.equal(key, 'androidCalendarCompletedIds');
      saved = raw;
    }},
    SettingsStore: { save() {} }
  });
  const home = new HomePersonalSources();
  await home.refresh((calendar, mail, items) => {
    assert.equal(calendar || mail, false);
    assert.equal(items.length, 0);
  });
  const at = new Date(2026, 10, 19, 12).getTime();
  const nextDay = new Date(2026, 10, 20, 9).getTime();
  const boundary = new Date(2026, 10, 26).getTime();
  const event = (id, start, end) => ({ id, calendarStart: start, calendarEnd: end });
  const notes = home.reminders([{id:'calendar:legacy'}, {id:'saved-note'}], [
    event('calendar:android:next', nextDay, nextDay + 3600000),
    event('expired', at - 1000, at), event('outside', boundary, boundary + 1000),
    event('in-progress', at - 1000, at + 1000)
  ], at);
  assert.deepEqual(Array.from(notes, note => note.id), ['in-progress','calendar:android:next','saved-note']);
  assert.equal(calls, 0);
  options = { ...options, holidayEnabled: true };
  await home.refresh((calendar, mail, items) => {
    assert.equal(calendar, true);
    assert.equal(mail, false);
    assert.equal(items[0].calendarAllDay, true);
    assert.equal(home.complete(items, items[0].id, true)[0].completed, true);
  });
  assert.deepEqual(JSON.parse(saved), ['calendar:android:fixture-day']);
  await home.refresh((_calendar, _mail, items) => assert.equal(items[0].completed, true));
});

await check('task-input drafts survive pauses and keep fields separate across tasks', () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets','utf8');
  const { workflowTaskInputValue } = module(workflowSources + 'utils/WorkflowTaskInputs.ets', 'workflowTaskInputValue');
  function method(name) {
    const expression = new RegExp('^  private (' + name + '\\([\\s\\S]*?^  \\})','m');
    return runInNewContext(stripTypeScriptTypes('({' + page.match(expression)[1] + '}).' + name), {
      workflowTaskInputValue,
      setTimeout() { throw Error('editing must not replace an active input'); }
    });
  }
  const contact = { key: 'contact_name', label: '联系人或群名', required: true };
  const keyword = { key: 'keyword', label: '搜索关键词', required: true, default_value: '默认主题' };
  const cards = [{ id: 'default_weixin_today_chat' }, { id: 'default_xhs_public_notes' }];
  const saved = new Map(cards.map(card => [card.id, { contact_name: '初始' }]));
  const view = { cardContextDrafts: {}, taskInputWorkflow: task => ({ context: saved.get(task.id) }),
    clearTaskContextSaveTimer() {}, isTaskExecutionBusy: () => false,
    persistTaskContextDraft(id) {
      saved.set(id, { ...saved.get(id), ...this.cardContextDrafts[id] });
      this.removeTaskContextDraft(id);
    } };
  for (const name of ['savedTaskInputValue','taskInputDraft','setTaskContextDraft','removeTaskContextDraft',
    'syncTaskContextDraft','flushTaskContextDrafts']) {
    view[name]=method(name);
  }
  for (const card of cards) {
    view.editingTaskInputId = card.id;
    for (const value of ['','阿','阿 '+card.id]) {
      view.syncTaskContextDraft(card, contact, value);
      assert.equal(view.taskInputDraft(card, contact), value);
    }
    assert.equal(view.taskInputDraft(card, keyword), '默认主题');
    view.syncTaskContextDraft(card, keyword, '临时主题');
    view.syncTaskContextDraft(card, keyword, '默认主题');
    assert.equal(view.taskInputDraft(card, contact), '阿 '+card.id);
    view.syncTaskContextDraft(card, keyword, '主题 '+card.id);
  }
  assert.equal(view.flushTaskContextDrafts(),true);
  for (const card of cards) {
    assert.equal(view.taskInputDraft(card, contact), '阿 '+card.id);
    assert.equal(view.taskInputDraft(card, keyword), '主题 '+card.id);
  }
});

await check('all task cards use the same interactive workflow entry in phone mode', async () => {
  const page = fs.readFileSync(workflowSources + 'pages/task/TaskPage.ets', 'utf8');
  const target = fs.readFileSync(workflowSources + 'platform/TaskTargetApp.ets', 'utf8');
  const native = fs.readFileSync('android-capabilities/src/main/java/com/clawmate/platform/SharedNativeWork.kt', 'utf8');
  assert.doesNotMatch(page + target, /weibo_(open_board|select_hot|read_hot|preview)|xhs_public_notes/);
  assert.doesNotMatch(native, /PublicWorkflow(Nodes|Port)|runPublic\(/);
  const entry = page.match(/^  private (async runTask\(task: WorkflowTask\): Promise<void> \{[\s\S]*?^  \})/m);
  assert.ok(entry);
  const calls = [];
  const runTask = runInNewContext(stripTypeScriptTypes('({' + entry[1] + '}).runTask'), {
    WorkflowCancellation: class {},
    WorkflowStorage: { updateTaskRun: () => calls.push('record'), loadTasks: () => [] },
    AppLogger: { info() {}, errorCause(_tag, _message, error) { throw error; } },
    showToastSafely: message => calls.push(message),
    setTimeout
  });
  let task = { id: 'default_alipay_bill', enabled: true };
  const view = {
    taskControlMode: 'phone', isTaskExecutionBusy: () => false, flushTaskContextDrafts: () => true,
    cardContextDrafts: {},
    findTask: () => task, taskInputError: () => '', invalidateFileStats() {},
    openTaskHomeInfo: opened => { assert.equal(opened, task); calls.push('inputs'); },
    runSelectedWorkflow: async (_task, _cancel, interactive) => {
      assert.equal(interactive, true); calls.push('workflow');
    }, onEnsureDesktopCompanion: async () => { calls.push('pc'); return false; }
  };
  await runTask.call(view, task);
  assert.deepEqual(calls.splice(0), ['record', 'workflow']);
  task = { id: 'new-custom-workflow', enabled: true, isUserModified: true };
  await runTask.call(view, task);
  assert.deepEqual(calls.splice(0), ['record', 'workflow']);
  view.taskInputError = () => '请填写「搜索关键词」';
  await runTask.call(view, task);
  assert.deepEqual(calls.splice(0), ['inputs', '请填写「搜索关键词」']);
  view.taskControlMode = 'pc'; task = { ...task, isUserModified: false };
  await runTask.call(view, task);
  assert.deepEqual(calls, ['pc']);
});

const verificationFields = {
  default_bilibili_history: ['arrival'], default_ele_order: ['arrival'],
  default_weixin_chat: ['arrival', 'search_result'], default_weixin_today_chat: ['arrival', 'search_result']
};
await check('the twelve templates and nested migrated nodes use the node library', async () => {
  await import('./verify-collection-migration.mjs');
});
await check('verification-rule upgrade is additive, repeatable, and preserves stored workflow edits', () => {
  const {WorkflowSwipeConfig} = module('entry/src/main/ets/platform/WorkflowSwipeConfig.ets', 'WorkflowSwipeConfig');
  const {WorkflowStorage} = module(generated + 'utils/WorkflowStorage.ets', 'WorkflowStorage', {
    WorkflowSwipeConfig, parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify
  });
  for (const [id, fields] of Object.entries(verificationFields)) {
    const stock = JSON.parse(WorkflowStorage.androidWorkflowFallback(id));
    const saved = structuredClone(stock);
    saved.context = { ...saved.context, preservedValue: 'original', contact_name: '已有联系人' };
    saved.defaults = { ...saved.defaults, output_dir: 'original-output' };
    saved.metadata.description = '自定义名称';
    saved.unknownRoot = { keep: true };
    for (const field of fields) delete saved.steps[1][field];
    const expected = structuredClone(saved);
    for (const field of fields) expected.steps[1][field] = stock.steps[1][field];
    const upgraded = WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(saved));
    assert.deepEqual(JSON.parse(upgraded), expected, id);
    assert.equal(WorkflowStorage.migrateBundledWorkflow(id, upgraded), '', id);

    const alteredGoal = structuredClone(saved);
    alteredGoal.steps[1].task_description += ' 自定义位置';
    assert.equal(WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(alteredGoal)), '', id);
    const alteredAction = structuredClone(saved);
    alteredAction.steps[0].package_name = 'example.other';
    assert.equal(WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(alteredAction)), '', id);
    const customizedRule = structuredClone(saved);
    customizedRule.steps[1].arrival = { all: [{ text: '用户选定的页面' }] };
    if (fields.includes('search_result')) {
      const withSearch = JSON.parse(WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(customizedRule)));
      assert.deepEqual(withSearch.steps[1].arrival, customizedRule.steps[1].arrival);
      assert.deepEqual(withSearch.steps[1].search_result, stock.steps[1].search_result);
    } else {
      assert.equal(WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(customizedRule)), '', id);
    }
  }
});

await check('only unchanged stock arrival rules gain missing nested OCR defaults', () => {
  const {WorkflowSwipeConfig} = module('entry/src/main/ets/platform/WorkflowSwipeConfig.ets', 'WorkflowSwipeConfig');
  const {WorkflowStorage} = module(generated + 'utils/WorkflowStorage.ets', 'WorkflowStorage', {
    WorkflowSwipeConfig, parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify
  });
  for (const id of Object.keys(verificationFields)) {
    const stock = JSON.parse(WorkflowStorage.androidWorkflowFallback(id));
    const saved = structuredClone(stock);
    saved.context = { ...saved.context, contact_name: '已有联系人', preservedValue: 'keep' };
    delete saved.steps[1].arrival.ocr_fallback;
    const expected = structuredClone(saved);
    expected.steps[1].arrival.ocr_fallback = stock.steps[1].arrival.ocr_fallback;
    const migrated = WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(saved));
    assert.deepEqual(JSON.parse(migrated), expected, id);
    assert.equal(WorkflowStorage.migrateBundledWorkflow(id, migrated), '', id);
    const customRule = structuredClone(saved);
    customRule.steps[1].arrival.all.push({text: '额外确认条件'});
    const customField = structuredClone(saved);
    customField.steps[1].arrival.customMetadata = {keep: true};
    const explicitNoFallback = structuredClone(saved);
    explicitNoFallback.steps[1].arrival.ocr_fallback = [];
    for (const custom of [customRule, customField, explicitNoFallback]) {
      assert.equal(WorkflowStorage.migrateBundledWorkflow(id, JSON.stringify(custom)), '', id);
    }
  }
});

await check('public notes require visual search results before reading the configured number of pages', () => {
  const raw = fs.readFileSync('entry/src/main/resources/rawfile/workflows/configs/default_xhs_public_notes.json', 'utf8');
  const [open, reveal, search, read, save] = JSON.parse(raw).steps;
  assert.equal(open.package_name, 'com.xingin.xhs');
  assert.equal(reveal.allow_text_input, false);
  assert.equal(reveal.action, 'gui_operation');
  assert.match(search.ready_text, /公开笔记卡片/);
  assert.deepEqual([read.page_limit, read.item_limit], [2, 15]);
  assert.equal(save.action, 'collection_preview');
});
await check('the graph editor creates library nodes and preserves saved node fields', async () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const library = page.match(/const NODE_TEMPLATES:[^\n]+\n([\s\S]*?)\n\];/);
  assert.ok(library);
  assert.deepEqual([...library[1].matchAll(/key: '([^']+)'/g)].map(match => match[1]),
    ['open_app', 'gui_task', 'collection_read_pages', 'shot_summary', 'collection_preview', 'if', 'for_loop']);
  const create = page.match(/^  private (createTemplateStep\([\s\S]*?^  \})/m);
  assert.ok(create);
  const createStep = runInNewContext(stripTypeScriptTypes('({' + create[1] + '}).createTemplateStep'));
  const steps = [createStep('open_app', 1, ''), createStep('gui_task', 2, '')];
  assert.deepEqual(JSON.parse(JSON.stringify(steps)), [
    { id: 1, type: 'gui_task', action: 'collection_open_app', on_error: 'stop' },
    { id: 2, type: 'gui_task', action: 'gui_operation', operation_mode: 'model', task_description: '', on_error: 'stop' }
  ]);
  const methods = ['applyNodeDrafts', 'formJson', 'restoreBranches'].map(name => {
    const method = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(method, name);
    return method[1];
  });
  const form = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), { ArkJSON: JSON });
  const catalog = JSON.parse(fs.readFileSync('android-capabilities/src/main/resources/workflows/node_forms.json', 'utf8'));
  const configs = 'entry/src/main/resources/rawfile/workflows/configs/';
  const directory = fs.readdirSync(configs).filter(file => file.endsWith('.json'));
  const types = new Set(catalog.nodes.map(node => node.type));
  function verify(step) {
    assert.ok(types.has(step.type), step.type);
    const raw = form.formJson(step);
    form.selectedPath = 'root:0';
    form.nodeDraft = raw;
    form.summaryDraft = '';
    form.containerByPath = () => [step];
    form.pathIndex = () => 0;
    assert.equal(form.applyNodeDrafts(), false);
    const restored = form.restoreBranches(raw, step);
    assert.deepEqual(JSON.parse(JSON.stringify(restored)), step);
    for (const key of ['steps', 'then_steps', 'else_steps']) {
      assert.equal(JSON.parse(raw)[key], undefined);
      (step[key] ?? []).forEach(verify);
    }
  }
  for (const file of directory) JSON.parse(fs.readFileSync(configs + file, 'utf8')).steps.forEach(verify);
  const shot = { id: 2, type: 'gui_action', action: 'screenshot', extension: {retain:true} };
  const summary = { id: 3, type: 'tool', inputs: {mode:'summary', image:'${steps.2.output.image_path}', unknown:1} };
  const pair = [shot,summary];
  form.containerByPath = () => pair;
  form.nodeDraft = form.formJson(shot);
  form.summaryDraft = JSON.stringify({ ...summary, inputs: { ...summary.inputs, question:'新提示词' } });
  form.summaryFormError = '区域坐标无效';
  assert.throws(() => form.applyNodeDrafts(), /区域坐标无效/);
  assert.equal(pair[1], summary);
  form.summaryFormError = '';
  assert.equal(form.applyNodeDrafts(), true);
  assert.equal(pair[0], shot);
  assert.deepEqual(JSON.parse(JSON.stringify(pair[1].inputs)), { ...summary.inputs, question:'新提示词' });
  assert.match(page, /WorkflowNodeForm\(\{[\s\S]*?schemaType: this.selectedStep\(\)!.type/);
  assert.match(page, /workflowValidateEditor/);
});

await check('operation node previews expose the mode without revealing instructions', () => {
  const page = fs.readFileSync(workflowSources + 'pages/task/TaskPage.ets', 'utf8');
  const match = page.match(/^  private (taskEditorNodeSummary\([^]*?^  \})/m);
  assert.ok(match);
  const view = runInNewContext(stripTypeScriptTypes('({' + match[1] + '})'));
  view.taskEditorDisplayStep = item => item.step;
  view.taskEditorNodeType = () => '打开应用';
  view.taskEditorNodeDetails = () => '微信';
  view.taskEditorNodeTitle = () => '打开应用';
  for (const [mode, label] of [[undefined, '按说明操作'], ['model', '按说明操作'],
    ['swipe', '固定滑动'], ['wait', '等待'], ['position', '定位首尾']]) {
    const step = { type: 'gui_task', action: 'gui_operation', operation_mode: mode, task_description: '搜索私有联系人' };
    assert.equal(view.taskEditorNodeSummary({ step }), label);
  }
  assert.equal(view.taskEditorNodeSummary({ step: { type: 'gui_task', action: 'collection_open_app' } }), '微信');
});

await check('node renaming keeps the selected draft and nested steps in sync', () => {
  const page = fs.readFileSync(workflowSources + 'pages/task/TaskPage.ets', 'utf8');
  const methods = ['openTaskEditorNodeRename', 'saveTaskEditorNodeRename'].map(name => {
    const match = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'));
  const path = 'root:1/steps:0';
  const steps = { then_steps: [{ id: 3 }], else_steps: [{ id: 4 }] };
  const step = { id: 2, type: 'if', name: '旧名称', ...steps };
  let changes = 0;
  let draft = {};
  Object.assign(view, {
    selectedPath: path, closeTaskEditorNodeActions() {}, finishNodeEdit: () => true,
    stepByPath: key => key === path ? step : null,
    markWorkflowChanged: () => { changes++; },
    loadNodeDraft: () => { draft = { ...step }; }
  });
  view.openTaskEditorNodeRename(path);
  assert.equal(view.nodeRenameDraft, '旧名称');
  view.nodeRenameDraft = '  新名称  ';
  view.saveTaskEditorNodeRename();
  assert.equal(draft.name, '新名称');
  assert.equal(step.then_steps, steps.then_steps);
  assert.equal(step.else_steps, steps.else_steps);
  assert.equal(view.nodeRenameOpen, false);
  view.openTaskEditorNodeRename(path);
  view.nodeRenameDraft = '  ';
  view.saveTaskEditorNodeRename();
  assert.equal(draft.name, undefined);
  assert.equal(changes, 2);
});

await check('the opening-app node can be deleted from the first position', () => {
  const page = fs.readFileSync(workflowSources + 'pages/task/TaskPage.ets', 'utf8');
  const names = ['parsePath', 'pathIndex', 'rootIndexFromPath', 'isWorkflowStepPathValid',
    'resolvedDeletePath', 'canDeleteStepAtPath', 'deleteStepAtPath'];
  const methods = names.map(name => {
    const match = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), { ROOT_BRANCH: 'root' });
  const openApp = { id: 1, type: 'gui_task', action: 'collection_open_app', package_name: 'com.example.app' };
  const next = { id: 2, type: 'gui_task', action: 'gui_operation', operation_mode: 'wait', seconds: 1 };
  const steps = [openApp, next];
  let redraws = 0;
  Object.assign(view, {
    workflowGroupStartPath: path => path, containerByPath: () => steps,
    stepByPath: path => steps[view.pathIndex(path)] ?? null,
    finishNodeEdit: () => true, expandedLoopSteps: () => [], stepGroupLength: () => 1,
    clearNodeDrafts() {}, markWorkflowStructureChanged: () => { redraws++; }
  });
  assert.equal(view.canDeleteStepAtPath('root:0'), true);
  assert.equal(view.canDeleteStepAtPath('root:2'), false);
  view.deleteStepAtPath('root:0');
  assert.deepEqual(steps, [next]);
  assert.equal(redraws, 1);
});

await check('folded loop bodies retain drafts and expansion follows nodes through structural edits', () => {
  const page = fs.readFileSync(workflowSources + 'pages/task/TaskPage.ets', 'utf8');
  const names = ['makePath', 'parsePath', 'toggleLoopBody', 'revealAncestorLoopBodies', 'expandedLoopSteps',
    'findTaskEditorNodePath', 'readBranchSteps', 'markWorkflowStructureChanged', 'restorePendingStructureSelection'];
  const methods = names.map(name => {
    const match = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), {
    ROOT_BRANCH: 'root', CHILD_BRANCH_STEPS: 'steps', CHILD_BRANCH_THEN: 'then', CHILD_BRANCH_ELSE: 'else'
  });
  const inner = { id: 7, type: 'loop', steps: [{ id: 1, type: 'gui_task' }] };
  const outer = { id: 7, type: 'loop', steps: [inner] };
  let allowFinish = false;
  const loaded = [];
  Object.assign(view, {
    expandedLoopPaths: [], selectedPath: '', editorWorkflow: { steps: [outer] }, flowGraphVersion: 0,
    closeTaskEditorNodeActions() {}, cloneWorkflow: workflow => workflow, syncEditorTextFromWorkflow() {},
    syncFlowRenderSteps() {}, flushPendingTemplateInsert() {},
    loadNodeDraft: path => loaded.push(path),
    stepByPath(path) {
      let children = this.editorWorkflow.steps;
      let step = null;
      for (const part of this.parsePath(path)) {
        step = children?.[part.index];
        children = step?.steps;
      }
      return step ?? null;
    },
    selectStep(path) { if (allowFinish) { this.selectedPath = path; } }
  });
  const originalRoot = 'root:0';
  const originalInner = originalRoot + '/steps:0';
  view.toggleLoopBody(originalRoot);
  view.toggleLoopBody(originalInner);
  view.selectedPath = originalInner + '/steps:0';
  view.toggleLoopBody(originalRoot);
  assert.deepEqual(Array.from(view.expandedLoopPaths), [originalRoot, originalInner]);
  allowFinish = true;
  view.toggleLoopBody(originalRoot);
  assert.equal(view.selectedPath, '');
  assert.deepEqual(Array.from(view.expandedLoopPaths), [originalInner]);

  const expandedNodes = view.expandedLoopSteps();
  view.editorWorkflow.steps.unshift({ id: 3, type: 'gui_task' });
  view.pendingStructureSelectionPath = '';
  view.markWorkflowStructureChanged(expandedNodes);
  assert.deepEqual(Array.from(view.expandedLoopPaths), ['root:1/steps:0']);
  view.pendingStructureSelectionPath = 'root:1/steps:0/steps:0';
  view.restorePendingStructureSelection();
  assert.deepEqual(Array.from(view.expandedLoopPaths).sort(), ['root:1', 'root:1/steps:0']);
  assert.equal(view.selectedPath, 'root:1/steps:0/steps:0');
  assert.deepEqual(loaded, ['root:1/steps:0/steps:0']);
});

await check('the task editor opens directly and owns navigation until closed', () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const methods = ['openTaskHomeCreate', 'openTaskHomeEdit'].map(name => {
    const method = page.match(new RegExp('^  private (' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(method, name);
    return method[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), { ALL_TASK_SCENES: -1 });
  const opened = [];
  Object.assign(view, {
    taskHomeSceneId: 5, taskScene: 0, isTaskExecutionBusy: () => false,
    openCreateEditor: () => opened.push('new'),
    openEditEditor: taskId => opened.push(taskId)
  });
  view.openTaskHomeCreate();
  view.openTaskHomeEdit('fixture-task');
  assert.deepEqual(opened, ['new', 'fixture-task']);

  assert.doesNotMatch(page, /\bopenConfigView\s*\(|\bCreatePanel\s*\(|title:\s*['"]配置任务['"]/);
  assert.match(page, /if\s*\(\s*this\.editorOpen\s*\)\s*\{\s*this\.(?:EditorPanel|TaskEditorPage)\s*\(/);
  assert.match(page, /\bthis\.TaskEditorActionBar\s*\(|\bTaskEditorActionBar\s*\(\s*\{/);
  assert.match(page, /this\.openTaskEditorPalette\s*\(/);
  assert.match(page, /\.bind(?:ContentCover|Sheet)\s*\([^;]*?this\.EditorPaletteDialog\s*\(/);
  assert.match(page, /NODE_TEMPLATES\s*\.filter\s*\([^;]*?\.group\b/);
  const settings = fs.readFileSync(generated + 'pages/settings/SettingsCenterPage.ets', 'utf8');
  assert.match(settings, /pushSettingsDetail\s*\(\s*['"]pages\/task\/WorkflowFileViewer['"]/);
  const viewer = fs.readFileSync(generated + 'pages/task/WorkflowFileViewer.ets', 'utf8');
  for (const category of ['config', 'daily', 'run']) {
    assert.match(viewer, new RegExp("CategoryTab\\s*\\(\\s*['\"]" + category + "['\"]"));
  }

  const index = fs.readFileSync(generated + 'pages/Index.ets', 'utf8');
  assert.match(index, /TaskPage\s*\(\s*\{[^}]*?editorOpen:\s*\$taskEditorOpen\b/);
  const mainNavigation = index.match(/MainNavigation\s*\(\s*\{([\s\S]*?)^\s*contentBuilder:/m);
  assert.ok(mainNavigation);
  const flags = mainNavigation[1].match(/^\s*showBar:\s*([^,]+),\s*navigationLocked:\s*([^,]+),/m);
  assert.ok(flags, 'MainNavigation exposes both editor navigation flags');
  const navigation = runInNewContext(
    '(function () { return [' + flags[1] + ', ' + flags[2] + ']; })',
    { MainTabIndex: { Task: 4 } }
  );
  const state = { tab: 4, drawer: false, keyboardHeight: 0, taskEditorOpen: true };
  assert.deepEqual(Array.from(navigation.call(state)), [false, true]);
  assert.deepEqual(Array.from(navigation.call({ ...state, taskEditorOpen: false })), [true, false]);
  assert.deepEqual(Array.from(navigation.call({ ...state, tab: 0 })), [true, false]);
});

const { WorkflowSwipeConfig } = module('entry/src/main/ets/platform/WorkflowSwipeConfig.ets', 'WorkflowSwipeConfig');

await check('upgrading a legacy WeChat task keeps its contact and rejects replacing edited steps', () => {
  const storage = fs.readFileSync(workflowSources + 'utils/WorkflowStorage.ets', 'utf8');
  const methods = ['legacyChatSteps', 'previousChatPageLimitSteps', 'androidWorkflowFallback', 'migrateLegacyChatWorkflow'].map(name => {
    const match = storage.match(new RegExp('^  private (static ' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const Storage = runInNewContext(stripTypeScriptTypes('class WorkflowStorage { ' + methods.join('\n') +
    ' static validateWorkflowJson(raw: string) { return JSON.parse(raw); } }; WorkflowStorage'), {
    stringifyJsonCompat: JSON.stringify, WorkflowSwipeConfig,
    DataManagerStorage: class { sha256Text(value) { return createHash('sha256').update(value).digest('hex'); } }
  });
  const sourceConfig = id => JSON.parse(fs.readFileSync('.arkui-x-validation/reference/entry/src/main/resources/rawfile/workflows/configs/' + id + '.json', 'utf8'));
  const withFixedSwipe = (workflow, id) => {
    const previous = structuredClone(workflow);
    previous.steps = JSON.parse(Storage.previousChatPageLimitSteps(id));
    previous.steps.find(step => step.type === 'loop').steps[2].then_steps[0] =
      sourceConfig(id).steps.find(step => step.type === 'loop').steps[2].then_steps[0];
    return previous;
  };
  const id = 'default_weixin_today_chat';
  const graph = sourceConfig(id);
  graph.steps = JSON.parse(Storage.legacyChatSteps(id));
  graph.context.contact_name = '已有联系人';
  const migrated = JSON.parse(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(graph)));
  assert.equal(migrated.context.contact_name, '已有联系人');
  const current = JSON.parse(Storage.androidWorkflowFallback(id));
  assert.equal(current.context.contact_name, '');
  assert.deepEqual(migrated.steps, current.steps);
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(migrated)), '');

  const priorAndroid = structuredClone(graph);
  priorAndroid.steps = JSON.parse(Storage.previousChatPageLimitSteps(id));
  priorAndroid.steps[1].max_times = 5;
  const priorNext = priorAndroid.steps[1].steps[2];
  priorNext.condition = { left: '${loop.last}:' + priorNext.condition.left, operator: '==', right: 'false:true' };
  const shipped = structuredClone(priorAndroid);
  delete shipped.steps[1].steps[1].inputs.json_schema.continue_history;
  assert.equal(createHash('sha256').update(JSON.stringify(shipped.steps)).digest('hex'),
    'f54babce6a313dd8d08f6053a623b5cccbd71724123d5eb6c2459183bde33cbf');
  const serialTrial = structuredClone(shipped);
  const serialCapture = serialTrial.steps[1];
  serialCapture.break_if.left = serialCapture.break_if.left.replace('continue_history', 'contains_today_chat');
  serialCapture.steps[2].condition.left = '${loop.last}:' + serialCapture.break_if.left;
  const fixedToday = withFixedSwipe(migrated, id);
  for (const older of [priorAndroid, shipped, serialTrial, fixedToday]) {
    for (const flag of [true, false]) {
      const updated = JSON.parse(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(older), flag));
      assert.deepEqual(updated, { ...older, steps: current.steps });
    }
  }
  fixedToday.steps[1].steps[2].then_steps[0].end_y -= 40;
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(fixedToday)), '');
  shipped.steps[1].max_times = 4;
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(shipped)), '');
  const recentId = 'default_weixin_chat';
  const recentStock = JSON.parse(Storage.androidWorkflowFallback(recentId));
  const recent = structuredClone(recentStock);
  recent.steps = JSON.parse(Storage.previousChatPageLimitSteps(recentId));
  recent.context.contact_name = '测试联系人';
  for (const count of [1, 3, 5, 9]) {
    recent.steps[1].times = count;
    const converted = JSON.parse(Storage.migrateLegacyChatWorkflow(recentId, JSON.stringify(recent)));
    const expected = structuredClone(recentStock.steps);
    expected.find(step => step.type === 'loop').times = count;
    assert.deepEqual(converted.steps, expected);
    assert.equal(converted.context.contact_name, recent.context.contact_name);
  }
  const historical = withFixedSwipe(recent, recentId);
  historical.steps[1].times = 5;
  delete historical.steps[1].steps[1].inputs.blocking;
  delete historical.steps[1].steps[1].inputs.json_schema;
  historical.steps[0].name = '';
  historical.steps[0].on_error = 'stop';
  const historicalUpgrade = JSON.parse(Storage.migrateLegacyChatWorkflow(recentId, JSON.stringify(historical)));
  assert.deepEqual(historicalUpgrade.steps, recentStock.steps);
  assert.equal(historicalUpgrade.context.contact_name, '测试联系人');
  recent.steps[1].steps[1].inputs.question += ' 保留自定义提示词';
  assert.equal(Storage.migrateLegacyChatWorkflow(recentId, JSON.stringify(recent)), '');
  graph.steps[0].task_description = '用户修改了节点';
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(graph)), '');
});

await check('legacy task migration persists parameters, generated gestures, and task history', () => {
  const files = new Map();
  const viewport = (width, height, densityDpi) => {
    const view = { width, height, densityDpi };
    WorkflowSwipeConfig.initialize(JSON.stringify({ standard: view, detailed: view }));
  };
  const newStorage = () => {
    const { WorkflowStorage, DEFAULT_WORKFLOW_JSON_CACHE } = module(workflowSources + 'utils/WorkflowStorage.ets',
      'WorkflowStorage,DEFAULT_WORKFLOW_JSON_CACHE', {
        WorkflowSwipeConfig, parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify,
        ...module('entry/src/main/ets/platform/CollectionWorkflowMigration.ets', 'migrateCollectionWorkflow'),
        fs: { accessSync: path => files.has(path) }
      });
    for (const name of fs.readdirSync(bundledConfigs)) {
      if (name.startsWith('default_')) DEFAULT_WORKFLOW_JSON_CACHE[name.slice(0,-5)] = fs.readFileSync(bundledConfigs + name, 'utf8');
    }
    WorkflowStorage.ensureWorkspace = () => {};
    WorkflowStorage.recoverTasksFromConfigFiles = () => [];
    WorkflowStorage.readText = path => { if (!files.has(path)) throw new Error(path); return files.get(path); };
    WorkflowStorage.writeText = (path, raw) => files.set(path, raw);
    return WorkflowStorage;
  };
  viewport(1080, 2374, 480);
  const dir = '/fixture';
  const storage = newStorage();
  const id = 'default_weixin_chat';
  const readTask = port => port.loadTasks(dir).find(task => task.id === id);
  const original = readTask(storage);
  const path = storage.configPath(dir, original.configFileName);
  const indexPath = storage.indexPath(dir);
  const seed = (taskGraph, configGraph = taskGraph) => {
    const index = JSON.parse(files.get(indexPath));
    const entry = index.tasks.find(task => task.id === id);
    Object.assign(entry, { isUserModified: true, workflowJson: JSON.stringify(taskGraph),
      enabled: false, lastRun: '之前的时间', lastStatus: '成功', lastMessage: '之前的结果' });
    files.set(indexPath, JSON.stringify(index));
    files.set(path, JSON.stringify(configGraph));
  };
  const legacy = JSON.parse(original.workflowJson);
  legacy.context.contact_name = '已有联系人';
  legacy.steps = JSON.parse(storage.previousChatPageLimitSteps(id));
  legacy.steps[1].times = 4;
  seed(legacy);
  const converted = readTask(newStorage());
  const graph = JSON.parse(converted.workflowJson);
  assert.equal(graph.steps[0].type, 'gui_task');
  assert.equal(graph.steps.find(step => step.type === 'loop').times, 4);
  assert.equal(graph.context.contact_name, '已有联系人');
  assert.deepEqual([converted.enabled,converted.lastRun,converted.lastStatus,converted.lastMessage],
    [false,'之前的时间','成功','之前的结果']);
  assert.equal(files.get(path), converted.workflowJson);

  const customized = structuredClone(legacy);
  const loop = customized.steps[1];
  loop.steps[1].inputs.question += ' 保留自己的提示词';
  const oldSwipe = loop.steps[2].then_steps[0];
  Object.assign(oldSwipe, { swipe_basis:'custom',start_x:170,start_y:100,end_x:170,end_y:800,duration_ms:820 });
  seed(legacy, customized);
  const restored = readTask(newStorage());
  const swipe = JSON.parse(restored.workflowJson).steps.find(step => step.type === 'loop').steps[2].then_steps[0];
  assert.equal(swipe.action, 'gui_operation');
  assert.equal(swipe.operation_mode, 'swipe');
  assert.deepEqual([swipe.start_x,swipe.start_y,swipe.end_x,swipe.end_y,swipe.duration_ms], [170,100,170,800,820]);
  assert.equal(files.get(path), restored.workflowJson);
  assert.equal(readTask(newStorage()).workflowJson, restored.workflowJson);
  viewport(720, 1600, 320);
  assert.equal(readTask(newStorage()).workflowJson, restored.workflowJson);
});

await check('refreshing released default workflows preserves task settings and customized graphs', () => {
  const { WorkflowStorage } = module(workflowSources + 'utils/WorkflowStorage.ets', 'WorkflowStorage', {
    WorkflowSwipeConfig, parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify,
    DataManagerStorage: class { sha256Text(value) { return createHash('sha256').update(value).digest('hex'); } }
  });
  const id = 'default_alipay_bill';
  const current = JSON.parse(fs.readFileSync(bundledConfigs + id + '.json', 'utf8'));
  const open = { package_name: 'com.eg.android.AlipayGphone', action: 'collection_open_app', type: 'gui_task', id: 1 };
  const read = { id: 2, type: 'android_accessibility', action: 'collection_read_pages', page_limit: 3, direction: 'down' };
  const save = { id: 3, type: 'android_accessibility', action: 'collection_preview' };
  const goal = '请打开「我的 → 账单」。';
  const stock29 = [{ ...open, task_description: goal }, read, save];
  const stock30 = [open, { id: 4, type: 'gui_task', action: 'gui_operation', name: '进入采集页面',
    on_error: 'stop', task_description: goal }, read, save];
  const defaultTask = { id, sceneId: 0, icon: 'icon', iconColor: '#000', title: '默认名称', source: 'default',
    enabled: true, configFileName: id + '.json', workflowJson: JSON.stringify(current),
    lastRun: '尚未执行', lastStatus: '', lastMessage: '', isUserModified: false };
  for (const steps of [stock29, stock30]) {
    const old = { ...current, context: { retained: '用户参数' }, steps };
    const state = { ...defaultTask, enabled: false, title: '我的任务', isUserModified: true,
      lastRun: '上次', lastStatus: 'failed', lastMessage: '上次回执' };
    const storedTask = { ...state, workflowJson: JSON.stringify(old) };
    const merged = WorkflowStorage.mergeCodeDefinedDefaultTaskForTest(defaultTask, storedTask);
    assert.deepEqual(JSON.parse(merged.workflowJson), { ...old, steps: current.steps });
    assert.deepEqual({ ...merged, workflowJson: state.workflowJson }, state);

    const custom = structuredClone(old);
    custom.steps.find(step => step.id === 2).page_limit = 9;
    const customized = { ...storedTask, workflowJson: JSON.stringify(custom) };
    assert.equal(WorkflowStorage.mergeCodeDefinedDefaultTaskForTest(defaultTask, customized).workflowJson,
      customized.workflowJson);
  }
});

await check('the reading form makes the migrated Weibo board limit editable', () => {
  const graph = {steps:[{id: 3, type: 'android_accessibility', action: 'collection_read_pages', item_limit: 0}]};
  const catalog = JSON.parse(fs.readFileSync('android-capabilities/src/main/resources/workflows/node_forms.json', 'utf8'));
  const expand = fields => fields.flatMap(field => field.ref ? expand(catalog.fragments[field.ref]) : [field]);
  const fields = expand(catalog.nodes.find(node => node.type === 'android_accessibility').fields);
  const { formFieldVisible, writeFormValue, parseFormNumber } = module(generated + 'utils/WorkflowFormValues.ets',
    'formFieldVisible,writeFormValue,parseFormNumber', { ArkJSON: JSON });
  const limit = fields.find(field => field.key === 'item_limit' && formFieldVisible(field, graph.steps[0]));
  assert.ok(limit && !limit.readOnly);
  const edited = writeFormValue(graph.steps[0], limit.key, parseFormNumber(limit, '1'));
  assert.deepEqual(JSON.parse(JSON.stringify(edited)), { ...graph.steps[0], item_limit: 1 });
  assert.equal(graph.steps[0].item_limit, 0);
});

await check('ordinary nested gui_task uses the ADB collection host and preserves its failure', async () => {
  const raw = JSON.stringify({ steps: [{ type: 'if', then_steps: [
    { type: 'gui_task', action: 'collection_open_app', package_name: 'test.workflow.app' },
    { type: 'gui_task', action: 'gui_operation', task_description: '从屏幕读取文字' }
  ] }] });
  const calls = [];
  const saved = new Map();
  const steps = [
    { id: '1', type: 'gui_task', status: 'success', gui_diagnostics: { elapsed_ms: 320, attempts: 2 } },
    { id: '2', type: 'gui_task', status: 'blocked', gui_diagnostics: {
      code: 'needs_user', elapsed_ms: 810, attempts: 3, reasons: ['protected_modal']
    } }
  ];
  const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
    AppStorage: { get() { return ''; } },
    DataManagerFacade: class {
      storage = { ensureDir() {}, writeJsonAtomic(path, value) { saved.set(path, JSON.stringify(value)); } };
      ensureReady() {}
    },
    Bridge: { createBridge: () => ({ async callMethod(name, ...args) {
      calls.push(name);
      if (name === 'workflowStartCollection') {
        assert.equal(args[0], raw);
        assert.match(args[1], /^android-/);
        assert.deepEqual(args.slice(2), [false, '', false]);
        return 'workflow';
      }
      assert.equal(name, 'workflowPoll');
      return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({
        status: 'blocked', message: '需要手动关闭弹窗', resultSummary: '', steps
      }) });
    } }) }
  });
  await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'ordinary' },
    { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} }, async () => { calls.push('authorize'); }, true), /需要手动关闭弹窗/);
  assert.deepEqual(calls, ['workflowStartCollection', 'workflowPoll']);
  const [[path, payload]] = saved;
  assert.match(path, /\/run_summary\.json$/);
  const record = JSON.parse(payload);
  assert.equal(record.status, 'blocked');
  assert.deepEqual(record.steps, steps);
});

await check('a nested natural-language condition can use the native Decider without a display', async () => {
  const raw = JSON.stringify({ steps: [{ id: 1, type: 'loop', times: 1, steps: [{
    id: 1, type: 'if', condition: { type: 'natural_language', text: '任务输出里有有效记录' }, then_steps: []
  }] }] });
  const calls = [];
  let receipt;
  const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
    ensureCollectionAccess: () => assert.fail('condition without a screen requested display access'),
    DataManagerFacade: class {
      storage = { ensureDir() {}, writeJsonAtomic(_path, value) { receipt = value; } };
      ensureReady() {}
    },
    Bridge: { createBridge: () => ({ async callMethod(name, ...args) {
      calls.push(name);
      if (name === 'workflowStartCollection') { assert.equal(args[0], raw); return 'native-condition'; }
      assert.equal(name, 'workflowPoll');
      return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({
        status: 'success', message: 'done', steps: [], resultSummary: '', collectionModelRequests: 1
      }) });
    } }) }
  });
  await AndroidWorkflow.run('/fixture', { id: 'condition' }, { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} });
  assert.deepEqual(calls, ['workflowStartCollection', 'workflowPoll']);
  assert.equal(receipt.source_kind, 'android_workflow_model');
  assert.equal(receipt.collection_model_requests, 1);
});

await check('virtual collection in a nested branch needs no model configuration and records the native request count', async () => {
  const raw = JSON.stringify({ steps: [{ type: 'if', then_steps: [
    { type: 'gui_action', action: 'collection_open_app' }, { type: 'gui_action', action: 'collection_read_pages' }
  ] }] });
  const calls = [];
  let record;
  const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
    DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic(path, value) { record = value; } }; ensureReady() {} },
    Bridge: { createBridge: () => ({ async callMethod(name) {
      calls.push(name);
      if (name === 'workflowStartCollection') return 'local-run';
      assert.equal(name, 'workflowPoll');
      return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({
        status: 'success', message: 'done', steps: [], resultSummary: '', collectionModelRequests: 0
      }) });
    } }) }
  });
  await AndroidWorkflow.run('/fixture', { id: 'virtual' }, { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} },
    () => assert.fail('local step requested cloud authorization'), false);
  assert.deepEqual(calls, ['workflowStartCollection', 'workflowPoll']);
  assert.equal(record.collection_model_requests, 0);
  assert.equal(record.source_kind, 'android_workflow');
});

await check('stock and copied chat tasks save from an explicit node independently of their IDs and edits', async () => {
  const captureDay = '2026-11-23';
  const batch = new Date(2026, 10, 23, 15).getTime();
  for (const id of ['default_weixin_chat', 'default_weixin_today_chat']) {
    const stock = JSON.parse(fs.readFileSync(bundledConfigs + id + '.json','utf8'));
    const cases = [
      [id, true, true, '联系人甲'],
      [id + '_copy', false, true, '联系人甲'],
      [id + '_no_save', true, false, '联系人甲'],
      [id, true, true, '']
    ];
    for (const [taskId, manual, save, contact] of cases) {
      const raw = structuredClone(stock);
      raw.context.contact_name = contact;
      assert.equal(WorkflowSwipeConfig.prepare(raw), true);
      raw.steps.find(step => step.conversation_title).task_description += ' 用户确认过的导航说明。';
      if (!save) raw.steps = raw.steps.filter(step => step.action !== 'collection_preview');
      const receipts = save ? [{id:'6',type:'android_accessibility',status:'success',
        output:{action:'collection_preview',saved:true}}] : [];
      const files = new Map();
      let direct;
      const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow',{
        ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
        WorkflowSwipeConfig,
        WorkflowStorage:{updateTaskRun(){}, readTaskWorkflowJson:()=>JSON.stringify(raw), runsDir:()=>'/fixture'},
        CollectionReminderService: {async recordSuccessfulCollection(){}},
        DataManagerFacade: class { paths={dailyLogRoot:'/days'}; storage={ensureDir(){},exists:path=>files.has(path),
          readText:path=>files.get(path),writeJsonAtomic(){},writeTextAtomic:(path,value)=>files.set(path,value)}; ensureReady(){} },
        Bridge:{createBridge:()=>({async callMethod(method,...args){
          if(method==='workflowStartCollection'){direct=args[4]; return 'run';}
          assert.equal(method,'workflowPoll');
          const text = '可核实的消息';
          return JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'',steps:receipts,
            resultSummary:text,summaryEntries:[{day:captureDay,text}]})});
        }})}
      });
      const run = () => AndroidWorkflow.run('/fixture',{id:taskId},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}},
        undefined,manual,!manual,batch);
      if (!contact) {
        await assert.rejects(run, /请填写「联系人或群聊名称」/);
        assert.equal(direct,undefined);
      } else {
        assert.equal(await run(),save);
        assert.equal(direct,true);
      }
      assert.equal(files.size, contact && save ? 1 : 0);
    }
  }
});

await check('all installed collection templates use the same phone entry and daily-review save mode', async () => {
  const configs = bundledConfigs;
  const templates = fs.readdirSync(configs).filter(name => name.endsWith('.json'));
  assert.ok(templates.length >= 12);
  for (const name of templates) {
    const stock = fs.readFileSync(configs + name, 'utf8');
    const graph = JSON.parse(stock);
    const id = name.slice(0, -5);
    const wechat = graph.steps.some(step => Boolean(step.conversation_title));
    if (wechat) graph.context.contact_name = '测试会话';
    const raw = JSON.stringify(graph);
    for (const autoSave of [true, false]) {
      const calls = [];
      const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
        WorkflowSwipeConfig,
        WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
        DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic() {} }; ensureReady() {} },
        Bridge: { createBridge: () => ({ async callMethod(method, ...args) {
          calls.push(method);
          if (method === 'workflowStartCollection') {
            assert.equal(args[0], raw);
            assert.equal(args[2], autoSave);
            assert.equal(args[4], wechat);
            return 'run';
          }
          return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({ status: 'success', steps: [], resultSummary: '', message: '' }) });
        } }) }
      });
      await AndroidWorkflow.run('/fixture', { id }, { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} }, undefined, !autoSave, autoSave);
      assert.deepEqual(calls, ['workflowStartCollection', 'workflowPoll'], name);
    }
  }
});

await check('daily review replays a verified receipt without duplicating its day log', async () => {
  const files = new Map();
  const day = '2026-11-23';
  const batch = new Date(2026, 10, 23, 23, 59).getTime();
  let rows = ['今天的第一条', '另一条'];
  let sourceDay = day;
  let marks = 0;
  const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => JSON.stringify({steps:[
      {id:1,type:'gui_task',action:'collection_open_app',package_name:'test.workflow.app'},
      {id:2,type:'android_accessibility',action:'collection_read_pages'},
      {id:3,type:'android_accessibility',action:'collection_preview'}
    ]}), runsDir: () => '/runs' },
    CollectionReminderService: { async recordSuccessfulCollection() { marks++; } },
    DataManagerFacade: class { paths = { dailyLogRoot: '/days' }; storage = { ensureDir() {}, exists: p => files.has(p),
      readText: p => files.get(p), writeJsonAtomic() {}, writeTextAtomic: (p,s) => files.set(p,s) }; ensureReady() {} },
    Bridge: { createBridge: () => ({ async callMethod(method, ...args) {
      if (method === 'workflowStartCollection') { assert.ok(args[1].startsWith('android-' + batch + '-')); return 'run'; }
      return JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'ok',
        steps:[{id:'3',type:'android_accessibility',status:'success',output:{action:'collection_preview',saved:true}}],
        resultSummary:rows.join('\n'), summaryEntries:[{day:sourceDay,text:rows.join('\n')}]})});
    } }) }
  });
  const run = () => AndroidWorkflow.run('/fixture', {id:'history', title:'历史', sceneId:12},
    {throwIfCancelled(){},isCancelled(){return false;},setHandler(){}}, undefined, false, true, batch);
  assert.equal(await run(), true);
  const before = files.get('/days/' + day + '/android-history.md');
  assert.equal(await run(), false);
  assert.equal(files.get('/days/' + day + '/android-history.md'), before);
  rows = ['另一条','新条目'];
  assert.equal(await run(), true);
  assert.equal(files.get('/days/' + day + '/android-history.md').match(/另一条/g).length, 1);
  sourceDay = '2026-11-22'; rows = ['昨天的条目'];
  assert.equal(await run(), false);
  assert.equal(files.size, 1);
  assert.equal(marks, 2);
});

await check('only a persisted workflow summary makes results ready for sync', async () => {
  const files = new Map(), statuses = []; let cancelled = false, nativeCalls = 0, collectionMarks = 0;
  let result = { status: 'success', message: 'completed', resultSummary: '真实输入的输出', steps: [] };
  const signal = { isCancelled: () => cancelled, setHandler() {}, throwIfCancelled() { if (cancelled) throw new Error('用户取消'); } };
  const storage = { ensureDir() {}, exists: path => files.has(path), readText: path => files.get(path) ?? '',
    writeTextAtomic: (path, value) => files.set(path, value), writeJsonAtomic: (path, value) => files.set(path, JSON.stringify(value)) };
  const { AndroidWorkflow } = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun: (_, id, status) => statuses.push(status), readTaskWorkflowJson: () => '{"steps":[]}', runsDir: () => '/fixture/runs' },
    DataManagerFacade: class { storage = storage; paths = { dailyLogRoot: '/fixture/daily-log' }; ensureReady() {} },
    CollectionReminderService: { recordSuccessfulCollection: async () => { collectionMarks++; assert.ok([...files.keys()].some(path => path.endsWith('.md'))); } },
    Bridge: { createBridge: () => ({ async callMethod(method) {
      nativeCalls++;
      if (method === 'workflowStart') return 'run-one';
      return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify(result) });
    } }) }
  });
  assert.equal(await AndroidWorkflow.run('/fixture', { id: 'task-one', title: '用户任务', sceneId: 12 }, signal), true);
  assert.equal(statuses.at(-1), 'success'); assert.equal(nativeCalls, 2);
  assert.ok([...files.keys()].some(path => path.endsWith('/run_summary.json')));
  assert.equal(JSON.parse([...files.entries()].find(([path]) => path.endsWith('/run_summary.json'))[1]).source_kind, 'android_workflow');
  const log = [...files.entries()].find(([path]) => path.endsWith('.md'))[1];
  assert.ok(log.includes('1. 真实输入的输出')); assert.ok(log.includes('"task_scene_id":12'));
  assert.equal(collectionMarks, 1);
  cancelled = true; const count = files.size;
  await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'task-two' }, signal), /取消/);
  assert.equal(files.size, count); assert.equal(nativeCalls, 2); assert.equal(statuses.at(-1), 'cancelled');
  cancelled = false;
  result = { status: 'success', message: 'completed', resultSummary: '', steps: [] };
  assert.equal(await AndroidWorkflow.run('/fixture', { id: 'echo' }, signal), false);
  result = { status: 'blocked', message: 'GUI requires Android automation', resultSummary: '', steps: [
    { id: '1', type: 'gui_task', status: 'blocked' }
  ] };
  await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'gui' }, signal), /GUI requires Android automation/);
  assert.equal(statuses.at(-1), 'blocked');
  assert.equal([...files.keys()].filter(path => path.endsWith('.md')).length, 1);
  assert.equal(collectionMarks, 1);
});

// Execute the actual generated data-pipeline method with a controlled model
// boundary. These are protocol/commit guards, not claims about model quality.
let request;
const { DataPipelineModelClient } = module(generated + 'datamanager/DataPipelineModelClient.ets', 'DataPipelineModelClient', {
  ...module(generated + 'datamanager/ModelStreamActivity.ets', 'ModelStreamActivityStore'),
  ...module(generated + 'datamanager/ModelJsonResponse.ets', 'parseModelJsonObject', {ArkJSON: JSON}),
  ...module(generated + 'datamanager/EventStreamParser.ets', 'EventStreamParser', {ArkJSON: JSON}),
  ArkJSON: JSON, CloudModelClient: class {}, dataManagerInfo() {}, dataManagerError() {}, dataManagerWarn() {},
  ChatMemoryResponseError: class extends Error {}, normalizeFreeText: value => value.trim()
});
await check('memory pipeline passes saved model, suppresses response logging and rejects cancelled output before validation', async () => {
  let validations = 0, active = true;
  const client = new DataPipelineModelClient({ async chatCompletionStream(options) { request = options; return {content:'{"facts":[]}',finishReason:'stop'}; } });
  const config = { baseUrl: 'https://fixture.invalid', apiKey: '', model: 'saved-model', enabled: true,
    ensureActive() { if (!active) throw new Error('cancelled'); } };
  await client.callJson(config, 'chat.memory', 'system', 'input', () => { validations++; });
  assert.equal(request.model, 'saved-model'); assert.equal(request.logResponseContent, false); assert.equal(validations, 1);
  client.cloudClient = { async chatCompletionStream() { active = false; return {content:'{"facts":["late"]}',finishReason:'stop'}; } };
  await assert.rejects(client.callJson(config, 'chat.memory', 'system', 'input', () => { validations++; }), /cancelled/);
  assert.equal(validations, 1);
});
await check('a model validation retry waits for a fresh memory checkpoint before sending', async () => {
  const resume = Promise.withResolvers();
  let calls = 0, checkpoints = 0;
  const client = new DataPipelineModelClient({ async chatCompletionStream() {
    return { content: ++calls === 1 ? 'invalid' : '{"facts":[]}', finishReason: 'stop' };
  } });
  const pending = client.callJson({ enabled: true, baseUrl: '', apiKey: '', async checkpoint() {
    if (++checkpoints === 2) await resume.promise;
  } }, 'chat.memory', 'system', 'input');
  await new Promise(setImmediate);
  assert.equal(calls, 1);
  assert.equal(checkpoints, 2);
  resume.resolve();
  await pending;
  assert.equal(calls, 2);
});

function memoryRunFixture({ ready = true, refresh, begin } = {}) {
  const state = { ready, interruptions: 0, calls: 0, open: false, cancelled: 0, listener: null };
  const bridge = {
    async registerMethod({ method }) { state.listener = method; },
    async unRegisterMethod() { state.listener = null; },
    async callMethod(name, id) {
      if (name === 'memorySyncBegin') { await begin?.(); state.open = true; return 'fixture-run'; }
      assert.equal(id, 'fixture-run');
      if (name === 'memorySyncFinish') { state.open = false; return true; }
      assert.equal(name, 'memorySyncState');
      assert.ok(state.open);
      return JSON.stringify({ ready: state.ready, interruptions: state.interruptions });
    }
  };
  const { MemorySyncRun } = module(generated + 'platform/MemorySyncRun.ets', 'MemorySyncRun', {
    Bridge: { createBridge: () => bridge },
    CloudModelClient: class { cancelActiveRequests() { state.cancelled++; } },
    DataPipelineModelClient: class {},
    DataManagerFacade: class {
      async refresh(config, progress, grouping, collectionOnly) {
        state.calls++;
        return refresh?.(config, collectionOnly) ?? { eventCount: 2 };
      }
    }
  });
  return { run: new MemorySyncRun(), state, revoke: () => MemorySyncRun.revokeCloud(),
    resume() { state.ready = true; state.listener?.(); } };
}
const memoryConfig = { enabled: true, baseUrl: '', apiKey: '' };

await check('a denied background window waits for foreground and preserves the collection-only scope', async () => {
  const f = memoryRunFixture({ ready: false, refresh: async (config, collectionOnly) => {
    assert.ok(collectionOnly); await config.checkpoint(); return { eventCount: 3 };
  } });
  const result = f.run.refresh('/fixture', { ...memoryConfig, enabled: false }, undefined, true);
  await new Promise(setImmediate);
  assert.equal(f.state.calls, 0);
  f.resume();
  assert.equal((await result).eventCount, 3);
  assert.equal(f.state.open, false);
  assert.equal(f.state.listener, null);
});

await check('an interrupted refresh resumes once from its receipts after the foreground event', async () => {
  const completed = new Set(), sent = [];
  const f = memoryRunFixture({ refresh: async config => {
    for (const batch of ['a', 'b']) {
      if (completed.has(batch)) continue;
      await config.checkpoint();
      if (batch === 'b' && f.state.calls === 1) {
        f.state.ready = false; f.state.interruptions++; f.state.listener();
        throw new Error('background connection lost');
      }
      sent.push(batch); completed.add(batch);
    }
    return { eventCount: completed.size };
  } });
  const pending = f.run.refresh('/fixture', memoryConfig);
  await new Promise(setImmediate);
  assert.deepEqual(sent, ['a']);
  f.resume();
  assert.equal((await pending).eventCount, 2);
  assert.deepEqual(sent, ['a', 'b']);
  assert.equal(f.state.calls, 2);
  assert.equal(f.state.open, false);
});

await check('ordinary failures surface immediately and a second suspension cannot trigger a third attempt', async () => {
  for (const interrupted of [false, true]) {
    const f = memoryRunFixture({ refresh() {
      if (interrupted) f.state.interruptions++;
      throw Error('model failed');
    } });
    await assert.rejects(f.run.refresh('/fixture', memoryConfig), /model failed/);
    assert.equal(f.state.calls, interrupted ? 2 : 1);
    assert.equal(f.state.open, false);
  }
});

await check('cancel, revoke and changed authorization release paused runs before any model work', async () => {
  for (const stop of ['cancel', 'revoke', 'config']) {
    let matches = true;
    const f = memoryRunFixture({ ready: false });
    const pending = f.run.refresh('/fixture', { ...memoryConfig, ensureActive() {
      if (!matches) throw Error('target changed');
    } });
    await new Promise(setImmediate);
    if (stop === 'config') { matches = false; f.resume(); }
    else if (stop === 'revoke') f.revoke();
    else f.run.cancel();
    await assert.rejects(pending, /停止|target changed/);
    assert.equal(f.state.calls, 0);
    assert.equal(f.state.open, false);
    assert.equal(f.state.listener, null);
  }
});

await check('a delayed native begin reply cannot revive a cancelled run', async () => {
  const begin = Promise.withResolvers();
  const f = memoryRunFixture({ begin: () => begin.promise });
  const pending = f.run.refresh('/fixture', memoryConfig);
  await new Promise(setImmediate);
  f.run.cancel();
  begin.resolve();
  await assert.rejects(pending, /停止/);
  assert.equal(f.state.open, false);
  assert.equal(f.state.calls, 0);
});

await check('parallel sync workers waiting for the same window all stop on cancel', async () => {
  let writes = 0;
  const f = memoryRunFixture({ refresh: async config => {
    f.state.ready = false;
    const worker = async () => { await config.checkpoint(); writes++; };
    const done = await Promise.allSettled([worker(), worker(), worker()]);
    assert.ok(done.every(result => result.status === 'rejected'));
    config.ensureActive();
  } });
  const pending = f.run.refresh('/fixture', memoryConfig);
  await new Promise(setImmediate);
  assert.equal(f.state.calls, 1);
  f.run.cancel();
  await assert.rejects(pending, /停止/);
  assert.equal(f.state.cancelled, 1);
  assert.equal(f.state.open, false);
  assert.equal(writes, 0);
});

await check('manual sync survives page hide, explicit back releases the shared lock, and daily review syncs saved results only', async () => {
  const values = new Map([['cloudPlannerBaseUrl', 'https://fixture.invalid'], ['cloudPlannerModel', 'one']]);
  const scopes = [], active = Promise.withResolvers();
  let confirmed = () => Promise.resolve({ index: 1 }), guard, cancelled = 0;
  const ports = {
    AppStorage: { get: key => values.get(key), setOrCreate: (key, value) => values.set(key, value) },
    Scroller: class {}, getContext: () => ({ filesDir: '/fixture' }), router: { back() {} },
    InstalledModels: { key: () => '' }, validatePlanner() {}, AiServiceAccess: { requireAllowed() {} },
    PrivacyConsentDialog: { show: async () => true }, PrivacyConsent: { requireAccepted() {} },
    promptAction: { showDialog: () => confirmed() }, $r: value => value, DialogAlignment: {}, ShadowStyle: {},
    showToastSafely() {}, MemorySyncRun: class {
      async refresh(dir, config, progress, only = false) {
        assert.equal(dir, '/fixture'); scopes.push(only); guard = config.ensureActive; guard?.();
        return only ? { eventCount: 2 } : active.promise;
      }
      cancel() { cancelled++; active.reject(Error('cancelled')); }
    }
  };
  const manual = fs.readFileSync(generated + 'pages/settings/MemorySyncPage.ets', 'utf8');
  const body = manual.slice(manual.indexOf('struct MemorySyncPage'), manual.indexOf('  @Builder Action'))
    .replace('struct MemorySyncPage', 'class MemorySyncPage').replaceAll('@State ', '');
  const Page = runInNewContext(stripTypeScriptTypes(body + '}\nMemorySyncPage;'), ports);
  const page = new Page();
  page.getUIContext = () => ({});
  const home = fs.readFileSync(generated + 'pages/Index.ets', 'utf8');
  const method = home.slice(home.indexOf('  private async syncTaskCollections'), home.indexOf('  private async testCloudService'));
  const batch = runInNewContext(stripTypeScriptTypes('(class {' + method + '}).prototype.syncTaskCollections'), ports);
  const task = { facade: { hasPublishedProfileClaims: () => false }, context: ports.getContext, reloadData() {} };

  const pending = page.sync();
  await new Promise(setImmediate);
  page.onPageHide();
  assert.deepEqual(scopes, [false]);
  assert.equal(cancelled, 0);
  values.set('cloudPlannerModel', 'two');
  assert.throws(guard, /模型配置发生变化/);
  await assert.rejects(batch.call(task), /正在整理/);
  page.onBackPress();
  await pending;
  assert.equal(cancelled, 1);
  assert.equal(values.get('androidMemorySyncBusy'), false);

  const late = Promise.withResolvers();
  confirmed = () => late.promise;
  const unconfirmed = page.sync();
  await new Promise(setImmediate);
  page.onPageHide();
  late.resolve({ index: 1 });
  await unconfirmed;
  values.delete('cloudPlannerBaseUrl');
  await batch.call(task);
  assert.deepEqual(scopes, [false, true]);
  assert.equal(values.get('androidMemorySyncBusy'), false);
});

const chatTypes = module(generated + 'pages/chat/ChatSessionTypes.ets', 'splitAssistantThinkingContent,CHAT_MESSAGE_KIND_CHAT');
const extraction = module(generated + 'datamanager/ChatMemoryExtraction.ets',
  'pendingChatMemoryInputs,chatMemoryBatches,CHAT_MEMORY_WINDOW_MS,ChatMemoryResponseError', {
    ...chatTypes, ArkJSON: JSON, CHAT_MODE_LOCAL_INFERENCE: 'local_inference'
  });
const { ChatMemorySync } = module(generated + 'datamanager/ChatMemorySync.ets', 'ChatMemorySync', {
  ...module(generated + 'datamanager/MemoryChangeJournal.ets', 'MemoryChangeJournal'),
  ...extraction, ArkJSON: JSON, CHAT_MODE_LOCAL_INFERENCE: 'local_inference',
  ChatSessionStorage: { indexPath: root => root + '/index.json', sessionsDir: root => root + '/sessions', sessionPath: (root, id) => root + '/sessions/' + id + '.json' },
  createDataManagerProgress: (...args) => args, createJsonMap: () => ({}), memorySceneLabel: () => '测试场景', dataManagerWarn() {}
});
await check('actual chat-memory sync checkpoints, exports numbered logs and avoids duplicate extraction on rerun', async () => {
  const now = Date.now();
  const sessions = { '/fixture/index.json': JSON.stringify({ sessions: [{ id: 's1', updatedAt: now }] }),
    '/fixture/sessions/s1.json': JSON.stringify({ id: 's1', mode: 'cloud_agent', messages: [
      { id: 'u1', role: 'user', kind: 'chat', content: '我喜欢看书', createdAt: now },
      { id: 'a1', role: 'assistant', kind: 'chat', content: '收到', createdAt: now + 1 }
    ] }) };
  const values = new Map(Object.entries(sessions));
  const storage = { join: (...parts) => parts.join('/'), dirname: path => path.slice(0, path.lastIndexOf('/')),
    exists: path => values.has(path), readText: (path, fallback = '') => values.get(path) ?? fallback,
    readJson: (path, fallback) => values.has(path) ? JSON.parse(values.get(path)) : fallback,
    listDir: () => ['s1.json'], writeJsonAtomic: (path, value) => values.set(path, JSON.stringify(value)),
    writeTextAtomic: (path, value) => values.set(path, value) };
  let calls = 0;
  const model = { async extractChatMemory(inputs) { calls++; return inputs.map(input => ({ source_ref: input.source_ref,
    facts: [{ scene_id: 12, text: '用户喜欢看书' }] })); } };
  const sync = new ChatMemorySync({ filesDir: '/fixture', dailyLogRoot: '/fixture/workflows/daily-log' }, storage, model);
  const result = await sync.sync({ enabled: true }, undefined, now + 1000);
  assert.ok(result.factCount > 0); assert.ok(calls > 0);
  const count = calls;
  assert.ok([...values.values()].some(value => value.includes('1. 用户喜欢看书')));
  const second = await sync.sync({ enabled: true }, undefined, now + 1000);
  assert.equal(second.processedParts, 0); assert.equal(calls, count);
  // After a new edit, the incremental sync must consult and validate the persisted receipts.
  const { MemoryChangeJournal } = module(generated + 'datamanager/MemoryChangeJournal.ets', 'MemoryChangeJournal');
  new MemoryChangeJournal('/fixture', storage).mark('chat', 's1');
  values.set('/fixture/workflows/chat-memory/state.json', '{broken');
  await assert.rejects(sync.sync({ enabled: true }, undefined, now + 1000));
});
const revoked = new Map();
const { CloudModelClient } = module(generated + 'utils/CloudModelClient.ets', 'CloudModelClient', {
  PrivacyConsent: { onHttpCancel: (request, cancel) => revoked.set(request, cancel), destroyHttp: request => request.destroy() },
  AppLogger: { warnCause() {} }
});
await check('non-streaming cancellation settles even when Android destroy never resolves the transport promise', async () => {
  let destroyed = 0;
  const request = { request: () => new Promise(() => {}), destroy: () => { destroyed++; } };
  const client = new CloudModelClient(); client.registerActiveRequest(request);
  const pending = client.requestCancellable(request, 'https://fixture.invalid', {}, 10000);
  client.cancelActiveRequests();
  await assert.rejects(pending, /取消/); assert.ok(destroyed > 0);
});
await check('revocation and timeouts cannot deliver a later non-streaming response', async () => {
  let resolveResponse;
  const request = { request: () => new Promise(resolve => { resolveResponse = resolve; }), destroy() {} };
  const client = new CloudModelClient();
  const pending = client.requestCancellable(request, 'https://fixture.invalid', {}, 10000);
  revoked.get(request)(); resolveResponse({ responseCode: 200, result: 'late private output' });
  await assert.rejects(pending, /撤回/);
  await assert.rejects(client.requestCancellable({ request: () => new Promise(() => {}), destroy() {} },
    'https://fixture.invalid', {}, 5), /超时/);
});
await check('collection setup reconnects or pairs with the ADB helper and rechecks after the system returns', async () => {
  async function run(wirelessPaired, helperAvailable, choices, supported = true) {
    const dialogs = [], opened = [];
    const cancel = { stopped: false, cancel() { this.stopped = true; }, throwIfCancelled() { if (this.stopped) throw Error('cancelled'); } };
    const { ensureCollectionAccess } = module('entry/src/main/ets/platform/CollectionAccess.ets', 'ensureCollectionAccess', {
      $r: value => value, setTimeout: callback => callback(),
      promptAction: { async showDialog(options) { dialogs.push(Array.from(options.buttons, b => b.text)); return {index: choices.shift()}; } },
      Bridge: {createBridge: () => ({async callMethod(method, ticket) {
        switch (method) {
          case 'guiCollectionStatus': return JSON.stringify({wirelessPaired, helperAvailable, supported});
          case 'guiWirelessAutoSetup': opened.push(method); return 'ticket';
          case 'guiWirelessSetupResult': assert.equal(ticket, 'ticket'); helperAvailable = true; return 'ready';
          default: throw Error(method);
        }
      }})}
    });
    await ensureCollectionAccess(cancel);
    return {dialogs, opened};
  }
  assert.deepEqual((await run(true, true, [])).dialogs, []);
  const unpaired = await run(false, false, [1]);
  assert.deepEqual(unpaired.dialogs, [['取消任务','自动配对']]);
  assert.deepEqual(unpaired.opened, ['guiWirelessAutoSetup']);
  const paired = await run(true, false, [1]);
  assert.deepEqual(paired.dialogs, [['取消任务','自动连接']]);
  assert.deepEqual(paired.opened, ['guiWirelessAutoSetup']);
  await assert.rejects(run(false, false, [0]), /cancelled/);
  await assert.rejects(run(false, false, [], false), /Android 14/);
});
await check('WeChat topic and capture-day groups retain conversation boundaries and reopen from the index', async () => {
  const data = generated + 'datamanager/';
  const ports = { normalizeFreeText: s => s.trim(), normalizeLookupText: s => s.trim().toLowerCase(),
    createBooleanMap: () => ({}), createNumberMap: () => ({}), createStringMap: () => ({}), sourceDisplayName: () => '微信' };
  const identity = module(data + 'CollectionChatIdentity.ets', 'wechatConversationHeader,collectionFileContact,wechatCaptureContact', ports);
  const { wechatCollectionCard } = module(data + 'WechatCollectionPresentation.ets', 'wechatCollectionCard', identity);
  const { CollectionGroupingService } = module(data + 'CollectionGroupingService.ets', 'CollectionGroupingService', ports);
  const { captureDayGroups } = module(data + 'CaptureDayGroups.ets', 'captureDayGroups', { ...identity, sourceAppDisplayName: () => '微信' });
  const card = (contact, topic) => wechatCollectionCard({ file_name: 'com.tencent.mm__wechat_auto_summary__contact-hash.md',
    entry_text: '## 微信联系人「' + contact + '」最近 2 天消息采集' }, { summary: '已经确认周五交付', chat_topic: topic });
  const topic = '交付时间确认';
  const day = '2026-11-29', next = '2026-11-30';
  const event = (id, contact, subject) => ({ event_id: id, event_date: '2026-11-27', domains: [], sources: ['微信'],
    source_refs: [day + '/a.md#1', day + '/a.md#2'], wechat_card: card(contact, subject) });
  const events = [event('a', '产品组', topic), event('b', '产品组', topic), event('c', '设计/A组', topic),
    event('d', '产品组', '日常沟通'), event('e', '产品组', '日常沟通')];
  events[0].source_refs.push(next + '/b.md#1');
  const legacy = { ...events[0], event_id: 'legacy', wechat_card: undefined, normalized_fact: '会话名称：原有群聊' };
  const saved = { group_id: 'old-id', title: '旧分组', time: day, event_ids: ['legacy'] };
  const service = Object.create(CollectionGroupingService.prototype);
  const groups = await service.buildGroupsForTab({ tabId: 'chat', title: '聊天记录' }, [...events, legacy], {}, { groups: [saved] });
  assert.equal(groups.length, 5);
  assert.equal(groups.find(g => g.group_id === 'old-id'), saved);
  assert.deepEqual(Array.from(groups.find(g => g.title === '产品组 · ' + topic).event_ids).sort(), ['a', 'b']);
  const row = e => ({ id: e.event_id, thumbnailUri: '' });
  const dates = captureDayGroups([...events, legacy], [], row);
  assert.equal(dates[0].time, next);
  assert.equal(dates.find(g => g.title === day + ' - 微信 · 产品组').eventCount, 4);
  assert.equal(dates.find(g => g.title === day + ' - 微信 · 原有群聊').eventCount, 1);
  const target = dates.find(g => g.title === day + ' - 微信 · 设计/A组');
  assert.equal(target.id, 'capture-day/' + day + '/wechat/' + encodeURIComponent('设计/A组'));
  const loaded = [];
  const restored = captureDayGroups(events, [], e => { loaded.push(e.event_id); return row(e); }, target.id);
  assert.deepEqual(loaded, ['c']);
  assert.deepEqual(restored[0], target);
});
await check('both Codex replies use the offline renderer with native Markdown fallback', () => {
  const parser = module(generated + 'utils/markdown/MarkdownParser.ets', 'parseMarkdown');
  const { buildCodexMathDocument } = module(generated + 'utils/markdown/CodexMathDocument.ets',
    'buildCodexMathDocument', parser);
  for (const text of ['**plain Markdown**', 'price $5 and $10', '`$x$`', '```text\n$x$\n```', '\\$x$']) {
    assert.equal(buildCodexMathDocument(text), null);
  }
  const doc = buildCodexMathDocument('Inline $x$ and \\(y\\).\n\n$$\\frac{1}{2}$$\n\n\\[z^2\\]\n\n' +
    '[file](sandbox:/output/report.md) <img src="https://fixture.invalid">');
  assert.equal((doc.html.match(/class="math-inline"/g) || []).length, 2);
  assert.equal((doc.html.match(/class="math-block"/g) || []).length, 2);
  assert.match(doc.html, /&lt;img /);
  assert.match(doc.html, /href="#" data-link="0"/);
  assert.deepEqual(Array.from(doc.links), ['sandbox:/output/report.md']);
  const read = name => fs.readFileSync(generated + name + '.ets', 'utf8');
  assert.match(read('pages/codex/CodexPage'), /CodexMarkdownView\(\{ text: item.text,/);
  assert.match(read('pages/chat/ChatMessageList'), /CodexChatRunCard\(\{ runId: runId, sessionId: this.sessionId \}\)/);
  assert.match(read('pages/codex/CodexChatRunCard'), /CodexMarkdownView\(\{ text: codexMarkdownExcerpt/);
  assert.match(read('pages/codex/CodexMarkdownView'), /blockNetwork\(true\)[\s\S]*?MarkdownView\(\{ text: this.text,/);
});
await check('saved chat only restores valid Codex run references for the result card', () => {
  const helpers = module(generated + 'pages/chat/ChatSessionTypes.ets',
    'CHAT_MESSAGE_KIND_CHAT,chatMessageImagePath,chatMessageImagePaths,chatMessageThinkingCollapsed,' +
    'chatMessageThinkingContent,chatMessageVoiceMetadataForStorage,splitAssistantThinkingContent',
    { optionalChatVoiceMetadata: () => undefined });
  const { ChatSessionStorage } = module(generated + 'utils/ChatSessionStorage.ets', 'ChatSessionStorage', helpers);
  const legacy = { role: 'assistant', kind: 'chat', id: 'old', content: '旧回复', trace: [] };
  const run = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
  const messages = ChatSessionStorage.normalizeMessages([legacy,
    { ...legacy, id: 'new', codexRunIds: [run, '../other', run, 1] }]);
  const restored = ChatSessionStorage.normalizeMessages(JSON.parse(JSON.stringify(messages)));
  assert.equal(restored[0].codexRunIds, undefined);
  assert.equal(restored[0].content, legacy.content);
  assert.deepEqual(Array.from(restored[1].codexRunIds), [run]);
});
console.log(JSON.stringify({ passed, scope: 'Shared integration contracts with controlled ports; no real provider inference claim' }));
