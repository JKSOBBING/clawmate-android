import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';
import { androidPageTemplates } from './collection-workflow-source.mjs';

const generated = '.arkui-x-validation/application/project/entry/src/main/ets/';
function module(file, names, ports = {}) {
  const source = fs.readFileSync(file, 'utf8').replace(/^import\s+[^;]+;\s*/gm, '')
    .replace(/^export\s*\{[^}]+\}(?:\s*from[^;]+)?;\s*/gm, '');
  const android = file.endsWith('/AndroidWorkflow.ets') ?
    module('shared-frontend/adapters/platform/TaskServices.ets', 'isAndroidScreenStep') : {};
  return runInNewContext(stripTypeScriptTypes(source).replace(/^export /gm, '') + `\n({${names}});`,
    { setTimeout, clearTimeout, console, ensureCollectionAccess: async () => {}, ...android, ...ports });
}
let passed = 0;
async function check(name, task) { await task(); passed++; console.log('PASS ' + name); }
const { MemoryQuery } = module('shared-frontend/adapters/platform/MemoryQuery.ets', 'MemoryQuery');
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
const { SharedAgent } = module('shared-frontend/adapters/platform/SharedAgent.ets', 'SharedAgent', { MemoryQuery,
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
  const { CollectedMemory } = module('shared-frontend/adapters/platform/CollectedMemory.ets', 'CollectedMemory', {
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
const { ChatImages } = module('shared-frontend/adapters/platform/ChatImages.ets', 'ChatImages', {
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
  const { ChatImages: store } = module('shared-frontend/adapters/platform/ChatImages.ets', 'ChatImages', {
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

const { taskServiceLabel } = module('shared-frontend/adapters/platform/TaskServices.ets', 'taskServiceLabel');
await check('task service labels reflect local, visual and nested automatic GUI steps', () => {
  assert.equal(taskServiceLabel([{ type: 'gui_action', action: 'sleep' }, { type: 'tool', tool_name: 'summary' }]), '本机工作流');
  assert.equal(taskServiceLabel([{ type: 'tool', tool_name: 'vlm_qa' }]), '视觉问答 · 发送前确认');
  assert.equal(taskServiceLabel([{ type: 'gui_task' }, { type: 'loop', steps: [{ type: 'gui_action', action: 'screenshot' }, { type: 'gui_action', action: 'swipe', direction: 'down' }] }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'if', else_steps: [{ type: 'loop', steps: [{ type: 'gui_action', action: 'click' }] }] }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'tool', tool_name: 'python' }]), '含待适配步骤');
  assert.equal(taskServiceLabel([{ type: 'android_accessibility' }]), 'ADB 后台屏 · Decider');
  assert.equal(taskServiceLabel([{ type: 'gui_task', action: 'collection_open_app' },
    { type: 'gui_task', action: 'collection_model_read' }]), 'ADB 后台屏 · Decider');
});

await check('review includes every enabled task from the configuration list', () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const methods = ['tasksForScene', 'enabledTasks', 'enabledTaskCount'].map(name => {
    const match = page.match(new RegExp(`^  private (${name}\\([^\\n]*?\\{(?:[^\\n]+\\}|\\n[\\s\\S]*?^  \\}))`, 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const view = runInNewContext(stripTypeScriptTypes('({' + methods.join(',\n') + '})'), {
    workflowSceneConfigs: () => [{ sceneId: 5 }]
  });
  view.tasks = [
    { id: 'default_xiaohongshu_history', sceneId: 5, enabled: true },
    { id: 'default_xhs_public_notes', sceneId: 5, enabled: true },
    { id: 'custom', sceneId: 5, enabled: false }
  ];
  assert.deepEqual(Array.from(view.tasksForScene(5), task => task.id), ['default_xiaohongshu_history', 'default_xhs_public_notes', 'custom']);
  assert.deepEqual(Array.from(view.enabledTasks(), task => task.id), ['default_xiaohongshu_history', 'default_xhs_public_notes']);
  assert.equal(view.enabledTaskCount(), 2);
  assert.equal(view.tasks.length, 3);
  assert.match(page, /return this\.tasksForScene\(this\.taskScene\);/);
});

await check('gallery domain details appear before indexing and occur once after indexing', () => {
  const { addGalleryDomainRecords } = module('shared-frontend/adapters/platform/GalleryDomainRecords.ets', 'addGalleryDomainRecords', {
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
  const { HomePersonalSources } = module('shared-frontend/adapters/platform/HomePersonalSources.ets', 'HomePersonalSources', {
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

await check('contact drafts survive pauses and read back the last saved contact for each card', () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets','utf8');
  function method(name) {
    const expression = new RegExp('^  private (' + name + '\\([\\s\\S]*?^  \\})','m');
    return runInNewContext(stripTypeScriptTypes('({' + page.match(expression)[1] + '}).' + name), {
      setTimeout() { throw Error('editing must not replace an active input'); }
    });
  }
  const cards = ['default_weixin_today_chat','default_weixin_chat'].map(id => ({id, name:'初始'}));
  const saved = new Map(cards.map(card => [card.id,card]));
  const view = {cardContextDrafts:{}, findTask:id=>saved.get(id),taskContextMap:task=>({contact_name:task.name}),
    clearTaskContextSaveTimer(){},setTaskContextDraft(id,v){this.cardContextDrafts[id]=v;},
    removeTaskContextDraft(id){delete this.cardContextDrafts[id];},isTaskExecutionBusy:()=>false,
    persistTaskContextDraft(id,name){saved.set(id,{id,name});this.removeTaskContextDraft(id);} };
  for (const name of ['taskContactNameOriginalText','taskContactNameDraftForTask','syncTaskContextDraft','flushTaskContextDrafts']) {
    view[name]=method(name);
  }
  for (const card of cards) {
    view.editingContactId=card.id;
    for (const value of ['','阿','阿 '+card.id]) {
      view.syncTaskContextDraft(card,value);
      assert.equal(view.taskContactNameDraftForTask(card),value);
    }
  }
  assert.equal(view.flushTaskContextDrafts(),true);
  for (const card of cards) assert.equal(view.taskContactNameDraftForTask(card),'阿 '+card.id);
});

await check('all task cards use the same interactive workflow entry in phone mode', async () => {
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const entry = page.match(/^  private (async runTask\(task: WorkflowTask\): Promise<void> \{[\s\S]*?^  \})/m);
  assert.ok(entry);
  const calls = [];
  const runTask = runInNewContext(stripTypeScriptTypes('({' + entry[1] + '}).runTask'), {
    WorkflowCancellation: class {},
    WorkflowStorage: { updateTaskRun: () => calls.push('record'), loadTasks: () => [] },
    AppLogger: { info() {}, errorCause(_tag, _message, error) { throw error; } },
    setTimeout
  });
  let task = { id: 'default_alipay_bill', enabled: true };
  const view = {
    taskControlMode: 'phone', isTaskExecutionBusy: () => false, flushTaskContextDrafts: () => true,
    findTask: () => task, invalidateFileStats() {},
    runSelectedWorkflow: async (_task, _cancel, interactive) => {
      assert.equal(interactive, true); calls.push('workflow');
    }, onEnsureDesktopCompanion: async () => { calls.push('pc'); return false; }
  };
  await runTask.call(view, task);
  assert.deepEqual(calls.splice(0), ['record', 'workflow']);
  task = { id: 'new-custom-workflow', enabled: true, isUserModified: true };
  await runTask.call(view, task);
  assert.deepEqual(calls.splice(0), ['record', 'workflow']);
  view.taskControlMode = 'pc'; task = { ...task, isUserModified: false };
  await runTask.call(view, task);
  assert.deepEqual(calls, ['pc']);
});

await check('all twelve bundled workflows recursively use the seven node-library choices', async () => {
  const resources = generated.replace(/ets\/$/, 'resources/rawfile/workflows/configs/');
  const files = fs.readdirSync(resources).filter(name => /^default_.*\.json$/.test(name));
  assert.equal(files.length, 12);
  const audit = (steps, path) => {
    assert.equal(new Set(steps.map(step => String(step.id))).size, steps.length, `${path} sibling IDs`);
    for (let i = 0; i < steps.length; i++) {
      const step = steps[i];
      const where = `${path}.${step.id}`;
      if (step.type === 'gui_action' && step.action === 'screenshot') {
        const summary = steps[++i];
        assert.equal(summary?.type, 'tool', where);
        assert.equal(summary.tool_name, 'vlm_qa', where);
        assert.equal(summary.inputs.mode, 'summary', where);
        assert.equal(summary.inputs.image, '${steps.' + step.id + '.output.image_b64}', where);
      } else if (step.type === 'gui_task') {
        assert.ok(['collection_open_app', 'gui_operation'].includes(step.action), where);
        assert.ok([undefined, 'model', 'wait', 'swipe'].includes(step.operation_mode), where);
      } else if (step.type === 'android_accessibility') {
        assert.ok(['collection_read_pages', 'collection_preview'].includes(step.action), where);
      } else {
        assert.ok(['if', 'loop'].includes(step.type), `${where}: ${step.type}/${step.action}`);
      }
      for (const branch of ['steps', 'then_steps', 'else_steps']) {
        if (step[branch]) audit(step[branch], `${where}.${branch}`);
      }
    }
  };
  for (const file of files) {
    const { steps } = JSON.parse(fs.readFileSync(resources + file, 'utf8'));
    audit(steps, file);
    if (file.startsWith('default_weixin_')) {
      const prompts = module('.arkui-x-validation/reference/entry/src/main/ets/utils/WechatSummaryPrompt.ets',
        'WECHAT_SUMMARY_PROMPT,WECHAT_TODAY_SUMMARY_PROMPT');
      assert.equal(steps[1].steps[1].inputs.question, file.includes('today') ? prompts.WECHAT_TODAY_SUMMARY_PROMPT : prompts.WECHAT_SUMMARY_PROMPT);
      assert.equal(steps[0].action, 'collection_open_app');
      assert.equal(steps[1].type, 'loop');
      assert.equal(steps[1].max_times ?? steps[1].times, 5, file);
      const [firstPage, readPage, nextPage] = steps[1].steps;
      assert.equal(firstPage.action, 'screenshot');
      assert.equal(readPage.tool_name, 'vlm_qa');
      assert.equal(nextPage.type, 'if');
      const [swipe, wait] = nextPage.then_steps;
      assert.equal(swipe.action, 'gui_operation');
      assert.equal(swipe.operation_mode, 'swipe');
      assert.equal(swipe.direction, 'down', file + ' must drag downward to read older messages');
      assert.ok(['start_x','start_y','end_x','end_y'].every(key => !(key in swipe)), file);
      assert.deepEqual([wait?.action, wait?.operation_mode, wait?.seconds], ['gui_operation', 'wait', 1], file);
      continue;
    }
    if (file !== 'default_weibo_hot_search.json' && file !== 'default_xhs_public_notes.json') {
      assert.deepEqual(steps.map(step => step.action), ['collection_open_app', 'collection_read_pages', 'collection_preview'], file);
      assert.match(steps[0].package_name, /^[\w.]+$/);
      if (file === 'default_ele_order.json') assert.equal(steps[1].page_limit, 7);
      else assert.ok(steps[1].page_limit >= 1 && steps[1].page_limit <= 3);
    }
  }
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  const library = page.match(/const NODE_TEMPLATES:[^\n]+\n([\s\S]*?)\n\];/);
  assert.ok(library);
  assert.deepEqual([...library[1].matchAll(/key: '([^']+)', label: '([^']+)', group: '([^']+)'/g)].map(match => match.slice(1)), [
    ['open_app', '打开应用', '操作应用'], ['gui_task', '操作界面', '操作应用'],
    ['collection_read_pages', '读取页面文字', '采集与保存'], ['shot_summary', '截图并总结', '采集与保存'],
    ['collection_preview', '保存采集', '采集与保存'], ['if', '条件分支', '流程控制'], ['for_loop', '循环', '流程控制'],
  ]);
  const create = page.match(/^  private (createTemplateStep\([\s\S]*?^  \})/m);
  assert.ok(create);
  const createStep = runInNewContext(stripTypeScriptTypes('({' + create[1] + '}).createTemplateStep'));
  const collection = ['open_app', 'collection_read_pages', 'collection_preview'].map((key, index) => createStep(key, index + 1, ''));
  const bundledBili = JSON.parse(fs.readFileSync(resources + 'default_bilibili_history.json', 'utf8')).steps;
  assert.deepEqual(collection.map(step => step.action), bundledBili.map(step => step.action));
  assert.deepEqual(collection.map(step => step.type), ['gui_task', 'android_accessibility', 'android_accessibility']);
  assert.equal(collection[1].page_limit, bundledBili[1].page_limit);
  assert.equal(collection[1].direction, bundledBili[1].direction);
  assert.match(page, /min: 1, max: 10, step: 1, style: SliderStyle\.OutSet/);
  assert.ok(page.includes("this.TaskEditorCollectionText('打开后进入的页面'"));
  const taskCard = page.match(/^  @Builder TaskHomeCard\([\s\S]*?^  \}/m);
  assert.match(taskCard?.[0] || '', /this\.openTaskHomeInfo\(task(?:\.id)?\)/);
  assert.match(taskCard?.[0] || '', /this\.openTaskHomeEdit\(task\.id\)/);
  const actionBar = page.match(/^  @Builder private TaskEditorActionBar\([\s\S]*?^  \}/m);
  assert.match(actionBar?.[0] || '', /app\.media\.clawmate_secretary/);
  assert.ok(!actionBar[0].includes("'编辑任务'"));
  assert.match(actionBar[0], /Button\('保存'/);
  const operation = createStep('gui_task', 1, '');
  assert.equal(operation.action, 'gui_operation');
  assert.equal(operation.task_description, '');
  assert.ok(page.includes('采集要求'));
  assert.ok(page.includes("ForEach(['固定次数', '条件成立时停止']"));
  assert.equal(createStep('for_loop', 1, '').times, 3);
  const editor = page.match(/^  private (updateCollectionPages\(pages: number\): void \{[\s\S]*?^  \})/m);
  assert.ok(editor);
  const update = runInNewContext(stripTypeScriptTypes('({' + editor[1] + '}).updateCollectionPages'));
  const step = { id: 3, type: 'gui_task', action: 'collection_model_read', page_limit: 3, direction: 'up', task_description: '示例提示词' };
  let changed = false;
  update.call({ selectedStep: () => step, markWorkflowChanged: () => { changed = true; } }, 2);
  assert.equal(step.page_limit, 2);
  assert.equal(step.direction, 'up');
  assert.equal(step.task_description, '示例提示词');
  assert.equal(changed, true);
  const details = page.match(/^  private (taskEditorNodeDetails\([\s\S]*?^  \})/m);
  assert.ok(details);
  const describe = runInNewContext(stripTypeScriptTypes('({' + details[1] + '}).taskEditorNodeDetails'));
  const path = 'root:1';
  const savedRead = { ...collection[1], page_limit: 2, direction: 'up' };
  const summaryView = { selectedPath: '', stepByPath: () => savedRead };
  assert.equal(describe.call(summaryView, { path, step: collection[1] }), '向上翻页 · 最多 2 页');
  const savedOpen = { ...collection[0], package_name: 'tv.danmaku.bili' };
  assert.equal(describe.call({ ...summaryView, stepByPath: () => savedOpen,
    taskEditorAppLabel: () => '哔哩哔哩' }, { path, step: collection[0] }), '哔哩哔哩');
  const picker = page.match(/^  private (async chooseCollectionApp\(reportErrors: boolean = true\): Promise<void> \{[\s\S]*?^  \})/m);
  assert.ok(picker);
  const pick = runInNewContext(stripTypeScriptTypes('({' + picker[1] + '}).chooseCollectionApp'), {
    ArkJSON: JSON, Bridge: { createBridge: () => ({ async callMethod(name) {
      assert.equal(name, 'guiCollectionApps');
      return '[{"label":"示例应用","packageName":"com.example.fixture"}]';
    } }) }
  });
  const view = { editorOpen: true, taskEditorAppListRequest: 0, selectedStep: () => collection[0] };
  await pick.call(view);
  assert.equal(view.collectionApps[0].packageName, 'com.example.fixture');
});

const { WorkflowSwipeConfig } = module('shared-frontend/adapters/platform/WorkflowSwipeConfig.ets', 'WorkflowSwipeConfig');

await check('editing task information keeps task identity, steps, and previous run', () => {
  const storage = fs.readFileSync(generated + 'utils/WorkflowStorage.ets', 'utf8');
  const methods = ['renameTask', 'updateTaskInfo', 'workflowJsonWithDescription', 'replaceTaskInList'].map(name => {
    const match = storage.match(new RegExp('^  (?:private )?(static ' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const Storage = runInNewContext(stripTypeScriptTypes('class WorkflowStorage { ' + methods.join('\n') +
    ' }; WorkflowStorage'), { stringifyJsonCompat: JSON.stringify, workflowSceneConfigs: () => [{ sceneId: 2 }, { sceneId: 4 }] });
  const steps = [{ id: 7, type: 'gui_task', action: 'collection_model_read', page_limit: 2, direction: 'up' }];
  const previous = { id: 'task_fixture', sceneId: 2, title: '旧任务名', enabled: false, lastStatus: '已完成',
    configFileName: 'task_fixture.json', workflowJson: JSON.stringify({ metadata: { name: 'source', description: '旧任务名' }, steps }) };
  const other = { id: 'other' };
  let writtenTask;
  let writtenIndex;
  Object.assign(Storage, {
    loadTasks: () => [structuredClone(previous), other],
    readTaskWorkflowJson: (_dir, task) => task.workflowJson,
    validateWorkflowJson: JSON.parse,
    prepareTaskForUpsert: (_dir, task) => task,
    iconForScene: sceneId => 'icon-' + sceneId,
    colorForScene: sceneId => 'color-' + sceneId,
    writeConfig: (_dir, task) => { writtenTask = task; },
    writeTaskIndex: (_dir, tasks) => { writtenIndex = tasks; },
  });
  assert.throws(() => Storage.renameTask('/fixture', previous.id, '  '), /请输入任务名称/);
  assert.throws(() => Storage.renameTask('/fixture', 'missing', '新任务名'), /任务已不存在/);
  const next = Storage.renameTask('/fixture', previous.id, '  新任务名  ');
  const { title, workflowJson, ...unchanged } = writtenTask;
  const { title: _previousTitle, workflowJson: _previousJson, ...expected } = previous;
  assert.equal(title, '新任务名');
  assert.deepEqual(unchanged, expected);
  assert.deepEqual(JSON.parse(workflowJson), { metadata: { name: 'source', description: '新任务名' }, steps });
  assert.equal(next, writtenIndex);
  assert.equal(next[1], other);
  writtenTask = undefined;
  const moved = Storage.updateTaskInfo('/fixture', previous.id, previous.title, 4);
  assert.equal(moved, writtenIndex);
  assert.equal(moved[0].id, previous.id);
  assert.equal(moved[0].sceneId, 4);
  assert.equal(moved[0].workflowJson, previous.workflowJson);
  assert.equal(writtenTask, undefined);
  assert.throws(() => Storage.updateTaskInfo('/fixture', previous.id, previous.title, 100), /有效的任务分类/);
  const writes = [];
  Storage.writeConfig = (_dir, task) => { writes.push(task.workflowJson); };
  Storage.writeTaskIndex = () => { throw new Error('index write failed'); };
  assert.throws(() => Storage.updateTaskInfo('/fixture', previous.id, '新任务名', 4), /index write failed/);
  assert.equal(JSON.parse(writes[0]).metadata.description, '新任务名');
  assert.equal(writes[1], previous.workflowJson);
});

await check('upgrading a legacy WeChat task keeps its contact and rejects replacing edited steps', () => {
  const storage = fs.readFileSync(generated + 'utils/WorkflowStorage.ets', 'utf8');
  const methods = ['legacyChatSteps', 'previousChatPageLimitSteps', 'androidWorkflowFallback', 'migrateLegacyChatWorkflow',
    'normalizeCollectionGraph'].map(name => {
    const match = storage.match(new RegExp('^  private (static ' + name + '\\([^]*?^  \\})', 'm'));
    assert.ok(match, name);
    return match[1];
  });
  const Storage = runInNewContext(stripTypeScriptTypes('class WorkflowStorage { ' + methods.join('\n') +
    ' static validateWorkflowJson(raw: string) { return JSON.parse(raw); } }; WorkflowStorage'), {
    stringifyJsonCompat: JSON.stringify, WorkflowSwipeConfig,
    ...module('shared-frontend/adapters/platform/CollectionWorkflowMigration.ets', 'migrateCollectionWorkflow'),
    DataManagerStorage: class { sha256Text(value) { return createHash('sha256').update(value).digest('hex'); } }
  });
  const sourceRaw = id => fs.readFileSync('.arkui-x-validation/reference/entry/src/main/resources/rawfile/workflows/configs/' + id + '.json', 'utf8');
  const sourceConfig = id => JSON.parse(sourceRaw(id));
  const normalize = (id, workflow) => JSON.parse(Storage.normalizeCollectionGraph(id, JSON.stringify(workflow)));
  const withFixedSwipe = (workflow, id) => {
    const previous = structuredClone(workflow);
    previous.steps = JSON.parse(Storage.previousChatPageLimitSteps(id));
    previous.steps[1].steps[2].then_steps[0] = sourceConfig(id).steps[2].steps[2].then_steps[0];
    return previous;
  };
  const id = 'default_weixin_today_chat';
  const graph = sourceConfig(id);
  graph.steps = JSON.parse(Storage.legacyChatSteps(id));
  graph.context.contact_name = '已有联系人';
  const migrated = normalize(id, graph);
  assert.equal(migrated.context.contact_name, '已有联系人');
  const capture = migrated.steps[1];
  assert.equal(migrated.steps[0].package_name, 'com.tencent.mm');
  assert.equal(capture.break_if.right, false);
  assert.equal(capture.steps[1].inputs.time_context, 'capture_only');
  assert.match(capture.steps[1].inputs.question, /位置、发送人、聊天对象、时间原文、原文/);
  assert.equal(capture.max_times,5);
  assert.equal(capture.steps[2].condition.left,'${loop.last}:' + capture.break_if.left);
  assert.equal(capture.steps[2].condition.right,'false:true');
  assert.match(capture.break_if.left,/continue_history/);
  assert.equal(capture.steps[1].inputs.json_schema.continue_history, undefined);
  const priorAndroid = JSON.parse(Storage.androidWorkflowFallback(id));
  priorAndroid.steps = JSON.parse(Storage.previousChatPageLimitSteps(id));
  priorAndroid.steps[1].max_times = 5;
  const priorNext = priorAndroid.steps[1].steps[2];
  priorNext.condition = { left: '${loop.last}:' + priorNext.condition.left, operator: '==', right: 'false:true' };
  priorAndroid.context.contact_name = '从上一版升级';
  assert.notEqual(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(priorAndroid), false), '');
  const migratedAndroidToday = normalize(id, priorAndroid);
  assert.equal(migratedAndroidToday.context.contact_name, '从上一版升级');
  assert.deepEqual(migratedAndroidToday.steps, migrated.steps);
  const serialTrial = structuredClone(migrated);
  serialTrial.steps = androidPageTemplates(sourceRaw).find(template => template.id === id).prePaletteSteps;
  const serialCapture = serialTrial.steps[1];
  serialCapture.break_if.left = serialCapture.break_if.left.replace('continue_history', 'contains_today_chat');
  serialCapture.steps[2].condition.left = '${loop.last}:' + serialCapture.break_if.left;
  assert.notEqual(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(serialTrial), false), '');
  assert.deepEqual(normalize(id, serialTrial), migrated);
  const fixedToday = withFixedSwipe(migrated, id);
  assert.deepEqual(normalize(id, fixedToday), migrated);
  fixedToday.steps[1].steps[2].then_steps[0].end_y -= 40;
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(fixedToday)), '');
  const editedSwipe = normalize(id, fixedToday).steps[1].steps[2].then_steps[0];
  assert.equal(editedSwipe.operation_mode, 'swipe');
  assert.equal(editedSwipe.end_y, fixedToday.steps[1].steps[2].then_steps[0].end_y);
  const oldToday = withFixedSwipe(migrated, id);
  oldToday.steps[1].max_times=5;
  delete oldToday.steps[1].steps[1].inputs.json_schema.continue_history;
  for(const cond of [oldToday.steps[1].break_if,oldToday.steps[1].steps[2].condition]) cond.left=capture.break_if.left.replace('continue_history','contains_today_chat');
  const restored=normalize(id, oldToday);
  assert.equal(restored.context.contact_name,oldToday.context.contact_name);
  assert.equal(restored.steps[1].max_times,5);
  oldToday.steps[1].max_times=4;
  assert.equal(Storage.migrateLegacyChatWorkflow(id,JSON.stringify(oldToday)),'');
  const recentId = 'default_weixin_chat';
  const recent = withFixedSwipe(JSON.parse(Storage.androidWorkflowFallback(recentId)), recentId);
  recent.context.contact_name = '测试联系人';
  // These fields also appear when the device editor saves only a new contact name.
  recent.steps[0].name = '';
  recent.steps[0].on_error = 'stop';
  recent.steps[1].times = 5;
  delete recent.steps[1].steps[1].inputs.blocking;
  delete recent.steps[1].steps[1].inputs.json_schema;
  const upgraded = normalize(recentId, recent);
  assert.equal(upgraded.steps[1].times, 5);
  assert.match(upgraded.metadata.description, /近5页/);
  assert.equal(upgraded.context.contact_name, '测试联系人');
  assert.equal(upgraded.steps[1].steps[1].inputs.blocking, undefined);
  assert.equal(upgraded.steps[1].steps[1].inputs.json_schema, undefined);
  const previousAndroid = withFixedSwipe(upgraded, recentId);
  assert.deepEqual(normalize(recentId, previousAndroid), upgraded);
  previousAndroid.steps[1].steps[1].inputs.blocking = true;
  previousAndroid.steps[1].steps[1].inputs.json_schema = { summary: { type: 'string' } };
  const migratedAndroid = normalize(recentId, previousAndroid);
  assert.deepEqual(migratedAndroid, upgraded);
  for (const [taskId, key] of [[recentId, 'times'], [id, 'max_times']]) {
    const saved = JSON.parse(Storage.androidWorkflowFallback(taskId));
    saved.steps = JSON.parse(Storage.previousChatPageLimitSteps(taskId));
    saved.context.contact_name = '保留联系人';
    if (taskId === recentId) saved.metadata.description = '收集指定微信用户近3页的聊天记录';
    const values = { start_x: 540, start_y: 692, end_x: 540, end_y: 1680, duration_ms: 820,
      swipe_basis: 'v1:1080x2374@480:chat:down' };
    Object.assign(saved.steps[1].steps[2].then_steps[0], values);
    assert.notEqual(Storage.migrateLegacyChatWorkflow(taskId, JSON.stringify(saved), false), '');
    const updated = normalize(taskId, saved);
    assert.equal(updated.context.contact_name, '保留联系人');
    assert.equal(updated.steps[1][key], 5);
    const swipe = updated.steps[1].steps[2].then_steps[0];
    for (const field of Object.keys(values)) assert.equal(swipe[field], values[field]);
    if (taskId === recentId) assert.match(updated.metadata.description, /近5页/);
  }
  recent.steps[1].times = 4;
  assert.equal(Storage.migrateLegacyChatWorkflow(recentId, JSON.stringify(recent)), '');
  graph.steps[0].task_description = '用户修改了节点';
  assert.equal(Storage.migrateLegacyChatWorkflow(id, JSON.stringify(graph)), '');
});

await check('task creation and legacy loading persist device gestures for subsequent runs', () => {
  const display = (width, height, densityDpi) => {
    const viewport = { width, height, densityDpi };
    WorkflowSwipeConfig.initialize(JSON.stringify({ standard: viewport, detailed: viewport }));
  };
  display(1080, 2374, 480);
  const files = new Map();
  const newStorage = () => {
    const { WorkflowStorage } = module(generated + 'utils/WorkflowStorage.ets', 'WorkflowStorage', {
      WorkflowSwipeConfig, parseJsonCompat: JSON.parse, stringifyJsonCompat: (data, space) => JSON.stringify(data, null, space),
      ...module('shared-frontend/adapters/platform/CollectionWorkflowMigration.ets', 'migrateCollectionWorkflow'),
      fs: { accessSync: path => files.has(path) }
    });
    WorkflowStorage.ensureWorkspace = () => {};
    WorkflowStorage.recoverTasksFromConfigFiles = () => [];
    WorkflowStorage.readText = path => { if (!files.has(path)) throw new Error(path); return files.get(path); };
    WorkflowStorage.writeText = (path, raw) => files.set(path, raw);
    return WorkflowStorage;
  };
  const workDir = '/fixture';
  const storage = newStorage();
  const id = 'default_weixin_chat';
  const readTask = port => port.loadTasks(workDir).find(task => task.id === id);
  const swipe = raw => JSON.parse(raw).steps[1].steps[2].then_steps[0];
  const params = ({ start_x, start_y, end_x, end_y, duration_ms }) => [start_x, start_y, end_x, end_y, duration_ms];
  const original = readTask(storage);
  const path = storage.configPath(workDir, original.configFileName);
  assert.equal(files.get(path), original.workflowJson);
  assert.deepEqual(params(swipe(files.get(path))), [540, 692, 540, 1680, 784]);
  const legacy = JSON.parse(storage.defaultWeixinWorkflow());
  legacy.steps = JSON.parse(storage.previousChatPageLimitSteps(id));
  legacy.context.contact_name = '已有联系人';
  legacy.metadata.description = '收集指定微信用户近3页的聊天记录';
  legacy.steps[1].times = 3;
  const indexPath = storage.indexPath(workDir);
  const index = JSON.parse(files.get(indexPath));
  const entry = index.tasks.find(task => task.id === id);
  entry.workflowJson = JSON.stringify(legacy);
  entry.isUserModified = true;
  files.set(path, entry.workflowJson);
  files.set(indexPath, JSON.stringify(index));
  const migrated = readTask(storage);
  assert.equal(JSON.parse(migrated.workflowJson).context.contact_name, '已有联系人');
  assert.equal(JSON.parse(migrated.workflowJson).steps[1].times, 5);
  assert.match(migrated.title, /近5页/);
  assert.equal(files.get(path), migrated.workflowJson);
  const saved = JSON.parse(files.get(path));
  saved.steps[1].steps[2].then_steps[0].duration_ms = 820;
  files.set(path, JSON.stringify(saved));
  const reopened = newStorage();
  const current = readTask(reopened);
  assert.deepEqual(params(swipe(reopened.readTaskWorkflowJson(workDir, current))), [540, 692, 540, 1680, 820]);
  assert.equal(readTask(reopened).workflowJson, current.workflowJson);

  display(720, 1600, 320);
  const onOtherDevice = readTask(newStorage());
  assert.deepEqual(params(swipe(onOtherDevice.workflowJson)), [360, 466, 360, 1132, 793]);
  assert.equal(files.get(path), onOtherDevice.workflowJson);

  const custom = storage.createTaskFromJson(workDir, 5, JSON.stringify({ steps: [
    { id: 1, type: 'gui_action', action: 'swipe', direction: 'left' },
    { id: 2, type: 'gui_action', action: 'swipe_with_coords', start_x: 13, start_y: 23, end_x: 40, end_y: 20 },
    { id: 3, type: 'if', then_steps: [
      { id: 7, type: 'gui_action', action: 'swipe_with_coords', start_x: 40, start_y: 20, end_x: 120, end_y: 160,
        duration_ms: 900, swipe_basis: 'custom' }
    ] }
  ] }), 'custom-swipe');
  storage.upsertTask(workDir, custom);
  const customSaved = JSON.parse(files.get(storage.configPath(workDir, custom.configFileName))).steps;
  assert.deepEqual(params(customSaved[0]), [539, 800, 180, 800, 550]);
  assert.deepEqual(params(customSaved[1]), [13, 23, 40, 20, undefined]);
  assert.deepEqual(params(customSaved[2].then_steps[0]), [40, 20, 120, 160, 900]);
  const storedCustom = readTask(newStorage());
  assert.ok(storedCustom);
  const reloadedCustom = newStorage().loadTasks(workDir).find(task => task.id === custom.id);
  assert.deepEqual(params(JSON.parse(reloadedCustom.workflowJson).steps[2].then_steps[0]), [40, 20, 120, 160, 900]);
});

await check('Weibo and Xiaohongshu express their reading limits and output with library nodes', () => {
  const resources = generated.replace(/ets\/$/, 'resources/rawfile/workflows/configs/');
  const graph = JSON.parse(fs.readFileSync(resources + 'default_weibo_hot_search.json', 'utf8'));
  assert.deepEqual(graph.steps.map(step => step.action ?? step.type),
    ['collection_open_app', 'gui_operation', 'collection_read_pages', 'if', 'collection_preview']);
  const read = graph.steps[2];
  assert.equal(read.item_limit, 0);
  assert.deepEqual(read.collection_fields, { rank: { type: 'integer' }, title: { type: 'string' }, heat: { type: 'string' } });
  assert.equal(graph.steps[3].condition.left, '${steps.' + read.id + '.output.first_ranked_title}');
  const xhs = JSON.parse(fs.readFileSync(resources + 'default_xhs_public_notes.json', 'utf8')).steps;
  assert.deepEqual(xhs.map(step => step.action),
    ['collection_open_app', 'gui_operation', 'gui_operation', 'collection_read_pages', 'collection_preview']);
  assert.equal(xhs[1].name, '打开搜索栏');
  assert.equal(xhs[1].allow_text_input, false);
  assert.match(xhs[1].task_description, /点击顶部可见的搜索框或放大镜/);
  assert.match(xhs[1].ready_text, /可编辑的搜索输入框/);
  assert.equal(xhs[2].name, '输入关键词并搜索');
  assert.match(xhs[2].task_description, /click_input.*上海城市漫步.*搜索按钮提交/);
  assert.match(xhs[2].ready_text, /上海城市漫步.*公开笔记搜索结果/);
  assert.match(xhs[2].ready_text, /结果分类和公开笔记卡片.*推荐词和搜索历史均不算到达/);
  assert.deepEqual([xhs[3].page_limit, xhs[3].item_limit], [2, 15]);
  const page = fs.readFileSync(generated + 'pages/task/TaskPage.ets', 'utf8');
  for (const label of ['采集要求', '条数上限', '结构化字段']) assert.ok(page.includes(label), label);
});

await check('nested GUI task uses the ADB collection entry and preserves its failure', async () => {
  const raw = JSON.stringify({ steps: [{ type: 'if', then_steps: [{ type: 'gui_task', task_description: '从屏幕读取文字' }] }] });
  const calls = [];
  const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
    AppStorage: { get() { return ''; } },
    DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic() {} }; ensureReady() {} },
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
        status: 'blocked', message: '虚拟屏助手未连接', resultSummary: '', steps: [{ id: '2', type: 'gui_task', status: 'blocked' }]
      }) });
    } }) }
  });
  await assert.rejects(AndroidWorkflow.run('/fixture', { id: 'ordinary' },
    { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} }, async () => { calls.push('authorize'); }, true), /虚拟屏助手未连接/);
  assert.deepEqual(calls, ['workflowStartCollection', 'workflowPoll']);
});

await check('typed screen steps use ADB across nested branches and local steps skip wireless setup', async () => {
  let raw = '';
  const calls = [];
  let record;
  const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    ensureCollectionAccess: async () => { calls.push('wireless'); },
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
    DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic(path, value) { record = value; } }; ensureReady() {} },
    Bridge: { createBridge: () => ({ async callMethod(name) {
      calls.push(name);
      if (name === 'workflowStartCollection' || name === 'workflowStart') return 'local-run';
      assert.equal(name, 'workflowPoll');
      return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({
        status: 'success', message: 'done', steps: [], resultSummary: '', collectionModelRequests: 2
      }) });
    } }) }
  });
  const cancellation = { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} };
  for (const step of [
    { type: 'gui_task', action: 'collection_open_app' },
    { type: 'gui_task', action: 'gui_operation', operation_mode: 'swipe', direction: 'down' },
    ...['collection_read_pages', 'screenshot', 'swipe', 'swipe_with_coords', 'click', 'click_input', 'input', 'press_back', 'keyevent']
      .map(action => ({ type: 'gui_action', action }))
  ]) {
    raw = JSON.stringify({ steps: [{ type: 'if', else_steps: [{ type: 'loop', steps: [step] }] }] });
    calls.length = 0;
    await AndroidWorkflow.run('/fixture', { id: 'virtual' }, cancellation);
    assert.deepEqual(calls, ['wireless', 'workflowStartCollection', 'workflowPoll'], step.action);
    assert.equal(record.collection_model_requests, 2);
    assert.equal(record.source_kind, 'android_workflow_model');
  }
  raw = JSON.stringify({
    context: { type: 'android_accessibility', action: 'collection_read_pages' },
    steps: [{ type: 'gui_task', action: 'gui_operation', operation_mode: 'wait', seconds: 1 }, { type: 'tool', tool_name: 'echo' }]
  });
  calls.length = 0;
  await AndroidWorkflow.run('/fixture', { id: 'local' }, cancellation);
  assert.deepEqual(calls, ['workflowStart', 'workflowPoll']);
});

await check('stock recent and today WeChat tasks save directly while customized workflows retain their own result handling', async () => {
  for (const id of ['default_weixin_chat', 'default_weixin_today_chat']) {
    const stock = JSON.parse(fs.readFileSync('.arkui-x-validation/application/project/entry/src/main/resources/rawfile/workflows/configs/' + id + '.json','utf8'));
    for (const [manual, edited, contact, expected] of [[true,false,'联系人甲',true],[true,true,'联系人甲',false],[false,false,'联系人甲',true],[true,false,'',false]]) {
      const raw = structuredClone(stock);
      raw.context.contact_name = contact;
      assert.equal(WorkflowSwipeConfig.prepare(raw), true);
      if (edited) raw.steps[0].route = ['自定义入口'];
      let direct;
      const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets','AndroidWorkflow',{
        WorkflowSwipeConfig,
        WorkflowStorage:{updateTaskRun(){}, readTaskWorkflowJson:()=>JSON.stringify(raw), defaultWeixinTodayWorkflow:()=>JSON.stringify(stock), defaultWeixinWorkflow:()=>JSON.stringify(stock), runsDir:()=>'/fixture'},
        DataManagerFacade:class {storage={ensureDir(){},writeJsonAtomic(){}}; ensureReady(){}},
        Bridge:{createBridge:()=>({async callMethod(method,...args){
          if(method==='workflowStartCollection'){direct=args[4]; return 'run';}
          return JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'',steps:[],resultSummary:''})});
        }})}
      });
      await AndroidWorkflow.run('/fixture',{id},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}},undefined,manual,!manual);
      assert.equal(direct,expected);
    }
  }
});
await check('all installed collection templates use the same phone entry and daily-review save mode', async () => {
  const configs = '.arkui-x-validation/application/project/entry/src/main/resources/rawfile/workflows/configs/';
  const templates = fs.readdirSync(configs).filter(name => name.endsWith('.json'));
  assert.ok(templates.length >= 12);
  for (const name of templates) {
    const raw = fs.readFileSync(configs + name, 'utf8');
    for (const autoSave of [true, false]) {
      const calls = [];
      const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
        WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture' },
        DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic() {} }; ensureReady() {} },
        Bridge: { createBridge: () => ({ async callMethod(method, ...args) {
          calls.push(method);
          if (method === 'workflowStartCollection') {
            assert.equal(args[0], raw);
            assert.equal(args[2], autoSave);
            return 'run';
          }
          return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({ status: 'success', steps: [], resultSummary: '', message: '' }) });
        } }) }
      });
      await AndroidWorkflow.run('/fixture', { id: name }, { throwIfCancelled() {}, setHandler() {} }, undefined, !autoSave, autoSave);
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
  const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    ...module(generated + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId,dailyLogEntryBlocks'),
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => '{"steps":[{"type":"android_accessibility","action":"collection_read_pages"}]}', runsDir: () => '/runs' },
    CollectionReminderService: { async recordSuccessfulCollection() { marks++; } },
    DataManagerFacade: class { paths = { dailyLogRoot: '/days' }; storage = { ensureDir() {}, exists: p => files.has(p),
      readText: p => files.get(p), writeJsonAtomic() {}, writeTextAtomic: (p,s) => files.set(p,s) }; ensureReady() {} },
    Bridge: { createBridge: () => ({ async callMethod(method, ...args) {
      if (method === 'workflowStartCollection') { assert.ok(args[1].startsWith('android-' + batch + '-')); return 'run'; }
      return JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'ok',steps:[],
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
  const { AndroidWorkflow } = module('shared-frontend/adapters/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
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
await check('collection pairs or reconnects the wireless helper without accessibility and rechecks when setup returns', async () => {
  async function run({ helperAvailable = false, wirelessPaired = false, choices = [1], supported = true,
    setupResult = 'ready' } = {}) {
    const dialogs = [], calls = [];
    let resultPolls = 0;
    const cancel = { stopped: false, cancel() { this.stopped = true; }, throwIfCancelled() { if (this.stopped) throw Error('cancelled'); } };
    const { ensureCollectionAccess } = module('shared-frontend/adapters/platform/CollectionAccess.ets', 'ensureCollectionAccess', {
      $r: value => value, setTimeout: callback => callback(),
      promptAction: { async showDialog(options) { dialogs.push(Array.from(options.buttons, b => b.text)); return {index: choices.shift()}; } },
      Bridge: {createBridge: () => ({async callMethod(method, ticket) {
        calls.push(method);
        switch (method) {
          case 'guiControlStatus': return JSON.stringify({connected: false, helperAvailable, supported, wirelessPaired});
          case 'guiWirelessTaskSetup': return 'ticket';
          case 'guiWirelessSetupResult':
            assert.equal(ticket, 'ticket');
            if (resultPolls++ === 0) { return 'waiting'; }
            helperAvailable = setupResult === 'ready';
            return setupResult;
          default: throw Error(method);
        }
      }})}
    });
    await ensureCollectionAccess(cancel);
    return {dialogs, calls};
  }
  assert.deepEqual(await run({helperAvailable: true}), {dialogs: [], calls: ['guiControlStatus']});
  const expected = ['guiControlStatus', 'guiWirelessTaskSetup', 'guiWirelessSetupResult',
    'guiWirelessSetupResult', 'guiControlStatus'];
  assert.deepEqual(await run(), {dialogs: [['取消任务', '手动配对']], calls: expected});
  assert.deepEqual(await run({wirelessPaired: true}), {dialogs: [['取消任务', '连接无线助手']], calls: expected});
  await assert.rejects(run({choices: [0]}), /cancelled/);
  await assert.rejects(run({setupResult: 'disconnected'}), /cancelled/);
  await assert.rejects(run({supported: false}), /Android 14/);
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
