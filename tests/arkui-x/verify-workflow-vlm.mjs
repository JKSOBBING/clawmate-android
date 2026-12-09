import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInArkUIContext as runInNewContext } from './arkui-vm.mjs';
function module(file, name, ports = {}) {
  if (name === 'AndroidWorkflow') {
    const { Bridge, ...otherPorts } = ports;
    ports = { isAndroidScreenStep: module('entry/src/main/ets/platform/TaskServices.ets', 'isAndroidScreenStep'),
      prepareWorkflowTaskInputs: module('entry/src/main/ets/utils/WorkflowTaskInputs.ets', 'prepareWorkflowTaskInputs'),
      Bridge: { createBridge: (...args) => ({
        async registerMethod() {}, async unRegisterMethod() {}, ...Bridge.createBridge(...args)
      }) }, ...otherPorts };
  }
  const source = fs.readFileSync(file, 'utf8').replace(/^import\s+[^;]+;\s*/gm, '');
  return runInNewContext(stripTypeScriptTypes(source).replace(/^export /gm, '') + `\n${name};`, { setTimeout, clearTimeout, setInterval, clearInterval, ensureCollectionAccess: async () => {}, ...ports });
}
const sourceRoot = '.arkui-x-validation/application/project/entry/src/main/ets/';
const dailyLogMaxEntryId = module(sourceRoot + 'utils/DailyLogEntryIdentity.ets', 'dailyLogMaxEntryId', {});
const nonTodayWechatTimeLabel = module(sourceRoot + 'utils/WechatSummaryConsistency.ets', 'nonTodayWechatTimeLabel', {});
const WorkflowJsonRepair = module(sourceRoot + 'utils/WorkflowJsonRepair.ets', 'WorkflowJsonRepair', {});
const recoverWorkflowStructuredFields = module(sourceRoot + 'utils/WorkflowStructuredRecovery.ets', 'recoverWorkflowStructuredFields', {});
let passed = 0;
async function check(name, test) { await test(); console.log('PASS '+name); passed++; }
function harness(directChatCapture = false, automaticFrames = false) {
  const settings = new Map([['cloudDeciderBaseUrl','https://vision.invalid'],['cloudDeciderModel','saved-vision'],['cloudDeciderApiKey','synthetic-key']]);
  const state = { pending: true, accepted: true, choice: 1, images: 0, requests: [], cancelled: false,
    dialog: async () => ({index: state.choice}), prepare: async () => ['data:image/jpeg;base64,/9j/2Q=='], response: async () => 'actual model output',
    validate: () => '' };
  let reject;
  const Vlm = module('entry/src/main/ets/platform/WorkflowVlm.ets', 'WorkflowVlm', { nonTodayWechatTimeLabel, WorkflowJsonRepair, recoverWorkflowStructuredFields, InstalledModels: { key: (_role, _url, value) => value },
    AppStorage: { get: key => settings.get(key) },
    promptAction: { showDialog: (...args) => state.dialog(...args) },
    Bridge: { createBridge: () => ({ async callMethod(method, run, id, response) {
      if (method === 'workflowDeciderHttpAllowed') return !!state.allowedHttp && run === state.allowedHttp;
      if (method === 'workflowValidateSummary') return state.validate(response);
      assert.equal(method, 'workflowToolPending'); return state.pending;
    } }) },
    PrivacyConsent: { requireAccepted: () => { if (!state.accepted) throw Error('revoked'); } },
    AiServiceAccess: { requireAllowed: () => { if (!state.accepted) throw Error('revoked'); } },
    ChatImages: { prepare: async (...args) => { state.images++; return state.prepare(...args); } },
    CloudModelClient: class {
      async chatCompletionText(options) { state.requests.push(structuredClone(options)); return new Promise((resolve, fail) => { reject=fail; Promise.resolve().then(() => state.response()).then(resolve,fail); }); }
      cancelActiveRequests() { state.cancelled=true; reject?.(Error('cancelled')); }
    },
    setInterval: callback => setInterval(callback, 3)
  });
  return {state, settings, model: new Vlm(directChatCapture, automaticFrames), request: {id:'request',mode:'answer',question:'fixture question',image:'file:///fixture.jpg'}, authorize: async () => {} };
}
await check('confirmed image uses saved Decider model and actual prepared JPEG with response logging disabled', async () => {
  const h=harness(); let dialog;
  h.state.dialog=async options => { dialog=options; return {index:1}; };
  assert.equal(await h.model.execute('run',h.request,()=>false,h.authorize),'actual model output');
  const sent=h.state.requests[0]; assert.equal(sent.model,'saved-vision'); assert.equal(sent.apiKey,'synthetic-key');
  assert.equal(sent.logResponseContent,false); assert.equal(sent.messages[0].content[0].image_url.url,'data:image/jpeg;base64,/9j/2Q==');
  assert.ok(dialog.message.includes('fixture question')); assert.ok(dialog.message.includes('https://vision.invalid'));
  assert.ok(!dialog.message.includes('synthetic-key'));
});
await check('the generated transport accepts only the installed role-specific HTTP origin', async () => {
  const Models = module('entry/src/main/ets/platform/InstalledModels.ets','InstalledModels',{});
  Models.configure({cloudPlannerBaseUrl:'http://planner.invalid',cloudDeciderBaseUrl:'http://visual.invalid'});
  const Client = module(sourceRoot+'utils/CloudModelClient.ets','CloudModelClient',{InstalledModels:Models,normalizeCloudChatUrl:url=>url});
  const client = new Client();
  assert.equal(client.normalizeChatUrl('http://visual.invalid/v1',true),'http://visual.invalid/v1');
  assert.throws(()=>client.normalizeChatUrl('http://visual.invalid/v1'),/Planner/);
  assert.throws(()=>client.normalizeChatUrl('http://unrelated.invalid',true),/Decider/);
  assert.equal(client.normalizeChatUrl('http://planner.invalid'),'http://planner.invalid');
});
await check('manually started chat capture reads only its own workflow screenshot without another prompt', async () => {
  const h = harness(true);
  const run = 'android-1780000000000-5';
  const req = {...h.request, mode:'summary', captureOnly:true, captureDay:'2026-11-30',
    schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}},
    image:'workflows/runs/' + run + '/shot-1/page.jpg'};
  h.state.dialog = async () => { throw Error('unexpected image confirmation'); };
  h.state.response = async () => '位置：右侧｜发送人：我｜聊天对象：测试联系人｜时间原文：下午 3:05｜原文：测试';
  const result = JSON.parse(await h.model.execute('job',req,()=>false,h.authorize,'/private',run));
  assert.equal(result.contains_today_chat,true);
  assert.equal(h.state.requests.length,1);
  assert.equal(h.state.requests[0].workflowDecider,true);
  assert.equal(h.model.captureRequests,1);
  const repeated = JSON.parse(await h.model.execute('job',req,()=>false,h.authorize,'/private',run));
  assert.equal(repeated.unchanged_page,true);
  assert.equal(repeated.contains_today_chat,true);
  assert.equal(h.model.captureRequests,1);
  await assert.rejects(h.model.execute('job',{...req,image:'file:///private/other.jpg'},()=>false,h.authorize,'/private',run),/unexpected image confirmation/);
  assert.equal(h.state.requests.length,1);
});
await check('three recent chat pages retain messages from earlier dates and never prompt between frames', async () => {
  const h = harness(true);
  const run = 'android-42-3';
  h.state.dialog = async () => assert.fail('unexpected frame confirmation');
  for (let n = 1; n <= 3; n++) {
    h.state.response = async () => '位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：昨天｜原文：page ' + n;
    h.state.prepare = async () => ['data:image/jpeg;base64,' + n];
    const req = {...h.request, mode:'summary', captureOnly:true, captureDay:'2026-11-30',
      image:'workflows/runs/' + run + '/shot-' + n + '/page.jpg'};
    const result = await h.model.execute('job',req,()=>false,h.authorize,'/private',run);
    assert.ok(result.includes('昨天') && result.endsWith('page '+n));
  }
  assert.equal(h.model.captureRequests,3);
  h.settings.set('cloudDeciderBaseUrl','https://changed.invalid');
  await assert.rejects(h.model.authorizeCollection(h.request,h.authorize,()=>false),/配置已变化/);
});
await check('recent pages read the Decider transcript when a bubble is absent from the local OCR candidates', async () => {
  const h = harness(true);
  const run = 'android-73-2';
  h.state.dialog = async () => assert.fail('unexpected prompt');
  h.state.response = async () => '会话类型：私聊\n位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：昨天｜原文：重复\n位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：昨天｜原文：重复';
  const result = await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,
    image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run);
  assert.equal(result.split('\n').filter(line => line.endsWith('昨天｜原文：重复')).length, 2);
  assert.equal(h.state.requests.length,1);
});
await check('recent pages preserve a Harmony-style transcript in the original model layout', async () => {
  const h = harness(true);
  const run = 'android-73-3';
  const transcript = '会话名称：测试\n左侧消息：今天的车次是 G35';
  h.state.response = async () => transcript;
  const result = JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,
    chatPage:{contact:'测试',rows:[{id:'M1',bubble:true,text:'候选',side:'左侧',time:'未显示'}]},
    schema:{summary:{type:'string'}},image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.deepEqual(result,{summary:transcript});
  assert.equal(h.state.requests.length,1);
});
await check('a transient frame timeout retries the same image once and returns its actual transcript', async () => {
  const h = harness(true);
  const run = 'android-91-2';
  let calls = 0;
  h.state.response = async () => { if (++calls === 1) throw Error('Timeout was reached'); return '原文：复核成功'; };
  const result = JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,
    chatPage:{contact:'测试',rows:[{id:'M1',bubble:true,text:'复核成功',side:'左侧',time:'未显示'}]},
    schema:{summary:{type:'string'}},image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.match(result.summary,/原文：复核成功/);
  assert.equal(h.model.captureRequests,2);
  assert.equal(h.state.images,1);
  assert.deepEqual(h.state.requests.map(request => request.readTimeout), [10000, 20000]);
});
await check('a page with no messages for today is a valid stop with no transcript', async () => {
  const h = harness(true);
  const run = 'android-1234-77';
  h.state.response = async () => 'EMPTY';
  const result = JSON.parse(await h.model.execute('job', {...h.request, mode:'summary',captureOnly:true,
    captureDay:'2026-11-30',chatPage:{contact:'测试联系人',rows:[]},schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}},
    image:'workflows/runs/'+run+'/shot-2/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.deepEqual(result,{summary:'',contains_today_chat:false,continue_history:false,history_end:'no_today_messages'});
  assert.equal(h.model.captureRequests,1);
});
await check('today capture sends the workflow prompt with the screenshot and keeps long bubbles', async () => {
  const h = harness(true);
  const run = 'android-88-1';
  const record = (time, text) => '位置：右侧｜发送人：我｜聊天对象：测试｜时间原文：' + time + '｜原文：' + text;
  const large = '跨行消息第一行\n清单第二行\n清单第三行';
  h.state.response = async () => JSON.stringify({summary: [record('未显示','日期不明'),record('昨天 22:00', '旧消息'),record('09:30','9'),record('09:30',large)].join('\n'),
    contains_today_chat: false });
  const req = {...h.request, mode:'summary', captureOnly:true, captureDay:'2026-11-30',
    schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}},image:'workflows/runs/'+run+'/shot-1/page.jpg'};
  const read = async () => JSON.parse(await h.model.execute('job',req,()=>false,h.authorize,'/private',run));
  const result = await read();
  assert.deepEqual(result,{summary:[record('09:30','9'),record('09:30',large)].join('\n'),
    contains_today_chat:false,verified_today_summary:true,continue_history:false,history_end:'older_date'});
  assert.equal(h.model.captureRequests,1);
  assert.match(h.state.requests[0].messages[0].content[1].text,/fixture question/);
  assert.equal(h.state.requests[0].readTimeout,10000);
  assert.equal(h.state.requests[0].maxTokens,4096);
  h.state.prepare = async () => ['data:image/jpeg;base64,/9j/next'];
  h.state.response = async () => record('昨天 22:00','旧消息');
  assert.deepEqual(await read(),{summary:'',contains_today_chat:false,continue_history:false,history_end:'older_date'});
});
await check('the Decider may wrap the same five fields across lines or separate them with commas', () => {
  const parse=module('entry/src/main/ets/platform/WorkflowVlm.ets','chatTranscript',{nonTodayWechatTimeLabel});
  const fields=['位置：右侧','发送人：我','聊天对象：测试','时间原文：15:00','原文：7，原文：保留'];
  for (const separator of ['，','  \n','｜','; ']) {
    const row=fields.join(separator);
    const records=[row.replace('15:00','昨天 17:00'),row,row].join('\n\n');
    const expected=[fields.join('｜'),fields.join('｜')].join('\n');
    assert.equal(parse(records,'2026-11-30').summary,expected);
  }
});
await check('serialized today reads repair a quoted transcript with a literal newline', async () => {
  const h=harness(true), run='android-88-4';
  const line='位置：右侧｜发送人：我｜聊天对象：测试｜时间原文：09:12｜原文：第一行';
  h.state.response=async()=>JSON.stringify({summary:line+'\n第二行',contains_today_chat:true}).replace('\\n','\n');
  const result=JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
    schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}},
    image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.equal(result.summary,line+'\n第二行');
  assert.equal(result.continue_history,true);
  assert.equal(h.state.requests.length,1);
});
await check('an unreadable page continues only until a verified earlier date', async () => {
  const h=harness(true), run='android-88-2';
  h.state.response=async ()=>'UNREADABLE';
  const read = async (page, labels) => {
    h.state.prepare=async()=>['data:image/jpeg;base64,frame'+page];
    return JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
      chatPage:{body_key:String(page),time_labels:labels},schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}},
      image:'workflows/runs/'+run+'/shot-'+page+'/page.jpg'},()=>false,h.authorize,'/private',run));
  };
  assert.deepEqual(await read(1,[]),{summary:'',contains_today_chat:false,unreadable_page:true,
    read_timeout_count:0,continue_history:true,history_end:''});
  assert.deepEqual(await read(2,['昨天 22:00']),{summary:'',contains_today_chat:false,unreadable_page:true,
    read_timeout_count:0,continue_history:false,history_end:'older_date'});
});
await check('today history advances past five pages, empty and unreadable frames until an older date appears', async () => {
  const h=harness(true), run='android-88-3';
  async function read(page, reply, labels=[], body=String(page)) {
    h.state.prepare=async()=>['data:image/jpeg;base64,frame'+page];
    h.state.response=async()=>reply;
    return JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
      chatPage:{contact:'测试',rows:[],body_key:body,time_labels:labels},
      schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'},continue_history:{type:'boolean'}},
      image:'workflows/runs/'+run+'/shot-'+page+'/page.jpg'},()=>false,h.authorize,'/private',run));
  }
  const bubble=(time,text)=>JSON.stringify({
    summary:'位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：'+time+'｜原文：'+text, contains_today_chat:true
  });
  for (let i=1;i<=7;i++) {
    const out=await read(i,i===2?'EMPTY':i===4?'UNREADABLE':bubble('10:00','今天第'+i+'页'));
    assert.equal(out.continue_history,true);
    assert.equal(out.contains_today_chat,i!==2 && i!==4);
    assert.equal(!!out.unreadable_page,i===4);
  }
  assert.equal((await read(8,'EMPTY',[],'7')).continue_history,true);
  assert.equal((await read(9,bubble('09:00','新的一页'))).contains_today_chat,true);
  const last=await read(10,bubble('08:00','当天首条'),['昨天 23:50','08:00']);
  assert.equal(last.continue_history,false);
  assert.equal(last.history_end,'older_date');
  assert.match(last.summary,/当天首条/);
});
await check('history retries one stationary swipe and stops on the second without duplicating messages', async () => {
  const h=harness(true), run='android-88-4';
  for(let i=1;i<=3;i++) {
    h.state.prepare=async()=>['data:image/jpeg;base64,changingclock'+i];
    h.state.response=async()=>'EMPTY';
    const out=JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
      chatPage:{contact:'测试',rows:[],body_key:'same'},schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'},continue_history:{type:'boolean'}},
      image:'workflows/runs/'+run+'/shot-'+i+'/page.jpg'},()=>false,h.authorize,'/private',run));
    assert.equal(out.continue_history,i!==3);
    assert.equal(!!out.unchanged_page,i>1);
    assert.equal(out.summary,'');
    if (i===3) assert.equal(out.history_end,'no_movement');
  }
  assert.equal(h.model.captureRequests,1);
});
await check('two expired requests keep history running and mark this page unreadable', async () => {
  const h=harness(true), run='android-88-5';
  h.state.response=async()=>{ throw Error('Timeout was reached'); };
  const result=JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
    schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'},continue_history:{type:'boolean'}},
    image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.equal(result.continue_history,true);
  assert.equal(result.unreadable_page,true);
  assert.equal(result.read_timeout_count,2);
  assert.equal(result.summary,'');
  assert.equal(h.model.captureRequests,2);
  assert.equal(h.state.images,1);
});
await check('Harmony recovery reads a nested summary and restores its misplaced date field', async () => {
  const h=harness(true), run='android-88-6';
  const summary='位置：左侧｜发送人：测试｜聊天对象：我｜时间原文：10:00｜原文：第一行\n第二行';
  h.state.response=async()=>JSON.stringify({result:{summary:summary+'\n\ncontainsTodayChat: true'}});
  const result=JSON.parse(await h.model.execute('job',{...h.request,mode:'summary',captureOnly:true,captureDay:'2026-11-30',
    schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'},continue_history:{type:'boolean'}},
    image:'workflows/runs/'+run+'/shot-1/page.jpg'},()=>false,h.authorize,'/private',run));
  assert.equal(result.summary,summary);
  assert.equal(result.contains_today_chat,true);
  assert.equal(h.model.captureRequests,1);
});
await check('today WeChat checks each visible time field and preserves dates in message bodies', async () => {
  for (const [label, today] of [['未显示', true], ['下午 3:05', true], ['昨天 下午3:05', false]]) {
    const h = harness();
    const summary = '会话名称：合成联系人\n- 位置：右侧｜发送人：我｜聊天对象：合成联系人｜时间原文：' + label + '｜原文：昨天确认了材料';
    h.state.response = async () => JSON.stringify({summary, contains_today_chat:true});
    const result = JSON.parse(await h.model.execute('run', {...h.request, mode:'summary', captureOnly:true,
      captureDay:'2026-11-20', schema:{summary:{type:'string'},contains_today_chat:{type:'boolean'}}}, () => false, h.authorize));
    assert.equal(result.contains_today_chat, today); assert.equal(result.summary, summary);
    assert.match(h.state.requests[0].messages[0].content[1].text, /日期换算由App后续处理/);
    assert.equal(h.state.requests[0].repetition_penalty, 1.1);
  }
});
await check('Mika result image resolves inside the current run and requires confirmation', async () => {
  const h = harness();
  const runName = 'android-1234-56';
  const prefix = 'workflows/runs/' + runName + '/';
  const request = { ...h.request, image: prefix + 'gui-2/result_screenshot_02.jpg' };
  h.state.prepare = async images => {
    assert.equal(images[0], 'file:///app/files/' + request.image);
    return ['data:image/jpeg;base64,/9j/2Q=='];
  };
  for (const image of [request.image.replace(runName, 'android-1-2'), prefix + '../other.jpg']) {
    await assert.rejects(h.model.execute('run', { ...request, image }, () => false, h.authorize, '/app/files', runName), /私有图片/);
  }
  h.state.choice = 0;
  await assert.rejects(h.model.execute('run', request, () => false, h.authorize, '/app/files', runName), /取消/);
  assert.equal(h.state.images, 0);
  h.state.choice = 1;
  assert.equal(await h.model.execute('run', request, () => false, h.authorize, '/app/files', runName), 'actual model output');
});

await check('standalone loop image uses the exact named JPEG in its own run', async () => {
  const h = harness();
  const runName = 'android-120-8';
  const prefix = 'workflows/runs/' + runName + '/';
  const request = { ...h.request, image: prefix + 'shot-3/chat_2.jpg' };
  h.state.prepare = async ([image]) => {
    assert.equal(image, 'file:///app/files/' + request.image);
    return ['data:image/jpeg;base64,/9j/2Q=='];
  };
  for (const path of ['shot-3/../chat_2.jpg', 'shot-3/nested/chat_2.jpg', 'shot-3/chat_2.exe']) {
    await assert.rejects(h.model.execute('run', { ...request, image: prefix + path }, () => false, h.authorize, '/app/files', runName), /私有图片/);
  }
  assert.equal(await h.model.execute('run', request, () => false, h.authorize, '/app/files', runName), 'actual model output');
});

await check('blank Decider name survives workflow consent and uses the server default', async () => {
  const h = harness();
  h.settings.set('cloudDeciderModel', '  ');
  h.state.dialog = async options => { assert.ok(options.message.includes('服务端默认 Decider')); return {index: 1}; };
  const result = JSON.parse(await h.model.authorizeCollection(h.request, h.authorize, () => false));
  assert.equal(result.model, ''); assert.equal(result.url, h.settings.get('cloudDeciderBaseUrl'));
  assert.equal(h.state.requests.length, 0);
});
await check('configured test origin accepts workflow captures, confirms separately selected images and keeps the Planner key private', async () => {
  const h = harness();
  const origin = 'http://fixture.invalid:8080';
  h.state.allowedHttp = origin;
  h.settings.set('cloudDeciderBaseUrl', origin);
  h.settings.set('cloudDeciderApiKey', '');
  h.settings.set('cloudApiKey', 'planner-only');
  h.state.dialog = async options => { assert.match(options.message, /HTTP 明文/); return { index: 1 }; };
  const request = { id: 'authorize', mode: 'collection_authorize', question: '读取当前任务窗口', image: '' };
  const result = JSON.parse(await h.model.authorizeCollection(request, h.authorize, () => false));
  assert.equal(result.url, origin);
  assert.equal(result.key, '');
  assert.equal(h.state.images, 0);
  assert.equal(h.state.requests.length, 0);
  h.state.dialog = async options => { assert.match(options.message, /HTTP 明文/); return { index: 0 }; };
  await assert.rejects(h.model.execute('run', h.request, () => false, h.authorize), /取消/);
  assert.equal(h.state.images, 0);
  assert.equal(h.state.requests.length, 0);
  h.state.dialog = async options => { assert.match(options.message, /HTTP 明文/); return { index: 1 }; };
  await h.model.execute('run', h.request, () => false, h.authorize);
  assert.equal(h.state.requests.length, 1);
  assert.ok(!JSON.stringify(h.state.requests).includes('planner-only'));
  h.settings.set('cloudDeciderBaseUrl', 'http://fixture.invalid:9003');
  await assert.rejects(h.model.authorizeCollection(request, h.authorize, () => false), /HTTPS/);
  await assert.rejects(h.model.execute('run', h.request, () => false, h.authorize), /HTTPS/);
  assert.equal(h.state.images, 1);
  assert.equal(h.state.requests.length, 1);
});
await check('missing or unsafe endpoint fails before authorization, image reads and requests', async () => {
  for(const endpoint of ['', 'http://vision.invalid','https://user:password@vision.invalid','https://vision.invalid?secret=x']) {
    const h=harness(); h.settings.set('cloudDeciderBaseUrl',endpoint);
    await assert.rejects(h.model.execute('run',h.request,()=>false,async()=>assert.fail('no authorization')),/Decider/);
    assert.equal(h.state.images,0); assert.equal(h.state.requests.length,0);
  }
});
await check('Android canonical file URI spelling remains accepted before native private-root validation', async () => {
  const h=harness(); h.request.image='file:/fixture.jpg';
  assert.equal(await h.model.execute('run',h.request,()=>false,h.authorize),'actual model output');
});
await check('remote, content and raw base64 inputs are rejected before any read or upload', async () => {
  for(const image of ['https://image.invalid/x','content://photos/one','data:image/jpeg;base64,xxx','../secret']) {
    const h=harness(); h.request.image=image;
    await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/私有图片/);
    assert.equal(h.state.images,0); assert.equal(h.state.requests.length,0);
  }
});
await check('cancelling confirmation causes no image preparation or network request', async () => {
  const h=harness(); h.state.choice=0;
  await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/取消/);
  assert.equal(h.state.images,0); assert.equal(h.state.requests.length,0);
});
await check('configuration change during confirmation or image preparation requires a fresh confirmation', async () => {
  for(const when of ['dialog','image']) {
    const h=harness(); const mutate=()=>h.settings.set('cloudDeciderModel','different');
    if(when==='dialog') h.state.dialog=async()=>{mutate();return {index:1};};
    else h.state.prepare=async()=>{mutate();return ['data:image/jpeg;base64,/9j/2Q=='];};
    await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/配置已变化/);
    assert.equal(h.state.requests.length,0);
  }
});
await check('revocation during image preparation stops upload', async () => {
  const h=harness(); h.state.prepare=async()=>{h.state.accepted=false;return ['image'];};
  await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/revoked/); assert.equal(h.state.requests.length,0);
});
await check('late output after configuration change or background transition cannot be returned', async () => {
  for(const change of ['model','background']) {
    const h=harness(); h.state.response=async()=>{if(change==='model') h.settings.set('cloudDeciderModel','new');else h.state.pending=false;return 'late';};
    await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/配置已变化|前台/);
  }
});
await check('background transition actively cancels an outstanding HTTP request', async () => {
  const h=harness(); h.state.response=()=>{h.state.pending=false;return new Promise(()=>{});};
  await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/cancelled/); assert.equal(h.state.cancelled,true);
});
await check('cancelled or stale run never prompts or reads images', async () => {
  const h=harness(); h.state.dialog=()=>assert.fail('must not prompt'); h.state.pending=false;
  await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/前台/);
  await assert.rejects(h.model.execute('run',h.request,()=>true,h.authorize),/取消/); assert.equal(h.state.images,0);
});
await check('empty and oversized model responses fail without substituting fabricated text', async () => {
  for(const response of ['', 'x'.repeat(16001)]) {
    const h=harness(); h.state.response=async()=>response;
    await assert.rejects(h.model.execute('run',h.request,()=>false,h.authorize),/为空或超出/);
  }
});
await check('summary prefix and configured JSON output requirements preserve the original model contract', async () => {
  const h=harness(); h.request.mode='summary'; h.request.schema={summary:{type:'string'}};
  h.state.response=async()=>'{"summary":"real"}'; await h.model.execute('run',h.request,()=>false,h.authorize);
  const question=h.state.requests[0].messages[0].content[1].text;
  assert.ok(question.startsWith('请基于给定图片做总结：')); assert.ok(question.includes(JSON.stringify(h.request.schema)));
});
await check('screenshot summaries use Harmony read timeouts and at most two attempts on the same image', async () => {
  for (const firstFailure of ['timeout', 'envelope', 'invalid', 'missing']) {
    const h = harness();
    const request = { ...h.request, mode: 'summary', schema: { summary: { type: 'string' } } };
    h.state.response = async () => {
      if (h.state.requests.length > 1) return '{"summary":"recovered"}';
      if (firstFailure === 'timeout') throw Error('模型请求超时');
      if (firstFailure === 'envelope') return '{"action":"error","reason":"provider error"}';
      return firstFailure === 'missing' ? '{}' : 'invalid JSON';
    };
    h.state.validate = response => response.includes('recovered') ? '' : '模型结果未通过校验';
    assert.equal(await h.model.execute('run', request, () => false, h.authorize), '{"summary":"recovered"}');
    assert.equal(h.state.images, 1);
    assert.deepEqual(h.state.requests.map(request => request.readTimeout), [10000, 10000]);
    assert.deepEqual(h.state.requests[0].messages, h.state.requests[1].messages);
    assert.equal(h.state.requests[1].temperature, 0.2);
    assert.equal(h.state.requests[1].maxTokens, 4096);
  }
  const h = harness();
  h.state.response = async () => { throw Error('模型请求超时'); };
  await assert.rejects(h.model.execute('run', { ...h.request, mode: 'summary' }, () => false, h.authorize),
    /已尝试 2 次.*超时.*已保留/);
  assert.deepEqual(h.state.requests.map(request => request.readTimeout), [10000, 10000]);
});
await check('unparseable history replies keep paging and mark the screenshot unreadable after both attempts', async () => {
  const h = harness(true);
  const run = 'android-81-2';
  h.state.response = async () => 'could not parse the screenshot';
  const result = JSON.parse(await h.model.execute('job', {
    ...h.request, mode: 'summary', captureOnly: true, captureDay: '2026-11-30',
    schema: { summary: {}, contains_today_chat: {}, continue_history: {} },
    chatPage: { contact: 'fixture', rows: [] }, image: 'workflows/runs/' + run + '/shot-1/page.jpg'
  }, () => false, h.authorize, '/fixture', run));
  assert.equal(result.unreadable_page, true);
  assert.equal(result.continue_history, true);
  assert.equal(result.summary, '');
  assert.equal(h.state.requests.length, 2);
});
await check('summary timeout does not retry after revoke or a Decider configuration change', async () => {
  for (const revoke of [true, false]) {
    const h = harness();
    h.state.response = async () => {
      if (revoke) h.state.accepted = false;
      else h.settings.set('cloudDeciderModel', 'changed');
      throw Error('模型请求超时');
    };
    await assert.rejects(h.model.execute('run', { ...h.request, mode: 'summary' }, () => false, h.authorize),
      revoke ? /revoked/ : /配置已变化/);
    assert.equal(h.state.requests.length, 1);
  }
});
await check('terminal extraction reads ordered result screenshots in one ten-second model request', async () => {
  const h = harness(false, true);
  const run = 'android-7-2', prefix = 'workflows/runs/' + run + '/gui-4/';
  const paths = Array.from({ length: 8 }, (_, index) => prefix + 'result_screenshot_0' + (index + 1) + '.jpg');
  const request = { ...h.request, mode: 'gui_result', image: '', resultImages: paths };
  h.state.prepare = async uris => uris.map(uri => 'encoded-' + uri.slice(-6, -4));
  h.state.dialog = async options => { assert.match(options.message, /8张图片/); return { index: 1 }; };
  h.state.response = async () => '{"outcome":"found","summary":"confirmed"}';
  assert.match(await h.model.execute('run', request, () => false, h.authorize, '/fixture', run), /confirmed/);
  assert.equal(h.state.images, 2);
  assert.equal(h.state.requests.length, 1);
  const sent = h.state.requests[0];
  assert.equal(sent.readTimeout, 10000);
  const parts = Array.from(sent.messages[0].content);
  assert.deepEqual(parts.filter(part => part.type === 'image_url').map(part => part.image_url.url),
    paths.map(path => 'encoded-' + path.slice(-6, -4)));
  assert.match(parts.at(-3).text, /截图 8（最新状态）/);
  await assert.rejects(h.model.execute('run', { ...request, resultImages: [paths[0], paths[1].replace('/gui-4/', '/gui-5/')] },
    () => false, h.authorize, '/fixture', run), /本次步骤/);
  h.state.response = async () => { throw Error('模型请求超时'); };
  await assert.rejects(h.model.execute('run', request, () => false, h.authorize, '/fixture', run), /模型请求超时/);
  assert.equal(h.state.requests.length, 2);
});
await check('workflow receipts preserve published screenshots and earlier summaries after terminal or single-image timeout', async () => {
  for (const [terminal, autoSave] of [[true, false], [false, false], [false, true]]) {
    const files = new Map(), updates = [];
    let polled = 0, replies = 0;
    const screenshot = 'workflows/runs/android-9-2/gui-1/result_screenshot_01.jpg';
    const result = {
      status: terminal ? 'success' : 'failed', message: terminal ? 'GUI 已完成' : '第 2 步截图读取超时',
      resultSummary: '此前摘要', summaryEntries: [{ day: '2026-11-30', text: '此前摘要' }], hasSummaryReadFailure: !terminal,
      steps: [{ id: '1', type: 'gui_task', status: 'success', output: {
        result_screenshot_path: screenshot, result_screenshot_paths: [screenshot],
        ...(terminal ? { result: { outcome: 'uncertain', summary: '原核验结果', key_values: {}, items: [] },
          result_extraction_error: '模型请求超时' } : {})
      } }, { id: '3', type: 'android_accessibility', status: 'success', output: {
        action: 'collection_preview', saved: true
      } }, ...(terminal ? [{ id: '2', type: 'gui_action', status: 'success', output: {
        result_screenshot_path: 'workflows/runs/android-9-2/shot-2/other.jpg'
      } }] : [{ id: '2', type: 'tool', status: 'failed',
        output: { mode: 'summary', capture_day: '2026-11-30', summary_read_failed: true } }])]
    };
    if (autoSave) {
      result.summaryEntries.unshift({ day: '2026-11-29', text: '另一天的条目' });
      result.resultSummary = result.summaryEntries.map(entry => entry.text).join('\n');
    }
    const dailyLogEntryBlocks = module(sourceRoot + 'utils/DailyLogEntryIdentity.ets', 'dailyLogEntryBlocks', {});
    const Workflow = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', { dailyLogMaxEntryId, dailyLogEntryBlocks,
      Bridge: { createBridge: () => ({ async callMethod(method, run, request, payload) {
        if (method === 'workflowStartCollection') return 'native-run';
        if (method === 'workflowToolReply') { replies++; assert.match(JSON.parse(payload).response, /迟到/); return false; }
        assert.equal(method, 'workflowPoll');
        if (terminal && polled++ === 0) return JSON.stringify({ v: 1, status: 'running', tool: { id: 'late', mode: 'gui_result' } });
        return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify(result) });
      } }) },
      WorkflowVlm: class { async execute() { return '迟到回复'; } cancel() {} },
      WorkflowStorage: { updateTaskRun: (_, __, status, message) => updates.push({ status, message }),
        readTaskWorkflowJson: () => '{"steps":[{"type":"gui_task","action":"gui_operation"},{"type":"android_accessibility","action":"collection_preview"}]}',
        runsDir: () => '/runs' },
      DataManagerFacade: class { paths = { dailyLogRoot: '/log' }; storage = {
        ensureDir() {}, exists: () => false, writeJsonAtomic: (path, value) => files.set(path, JSON.stringify(value)),
        writeTextAtomic: (path, text) => files.set(path, text)
      }; ensureReady() {} },
      CollectionReminderService: { async recordSuccessfulCollection() {} }
    });
    const pending = Workflow.run('/files', { id: 'task', title: 'fixture', sceneId: 1 },
      { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} },
      undefined, false, autoSave, new Date(2026, 10, 30, 12).getTime());
    if (terminal) assert.equal(await pending, true);
    else await assert.rejects(pending, /截图读取超时/);
    assert.equal(replies, terminal ? 1 : 0);
    const receipt = JSON.parse([...files.values()].find(value => value.startsWith('{')));
    assert.equal(receipt.result_screenshot_path, screenshot);
    assert.equal(receipt.status, result.status);
    assert.match(updates.at(-1).message, /超时/);
    assert.ok(!receipt.steps.at(-1).output.daily_log_path);
    assert.match(files.get('/log/2026-11-30/android-task.md'), /1\. 此前摘要/);
    assert.ok(!files.has('/log/2026-11-29/android-task.md'));
    assert.ok(![...files.values()].join('\n').includes('迟到回复'));
    if (terminal) assert.equal(receipt.result_extraction_error, '模型请求超时');
  }
});
await check('actual workflow loop forwards model result, records provenance and only then saves real summary', async () => {
  const files=new Map(); let replied=false, marked=0, closed=0;
  const Workflow=module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow', { dailyLogMaxEntryId,
    Bridge:{createBridge:()=>({async callMethod(method,run,request,raw) {
      if(method==='workflowStart') return 'run';
      if(method==='workflowToolReply') {assert.equal(run,'run');assert.equal(request,'request');assert.equal(JSON.parse(raw).response,'model answer');replied=true;return true;}
      if(!replied) return JSON.stringify({v:1,status:'running',tool:{id:'request'}});
      return JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'done',resultSummary:'model summary',steps:[]})});
    }})},
    WorkflowVlm:class {async execute(){return 'model answer';}cancel(){closed++;}},
    WorkflowStorage:{updateTaskRun(){},readTaskWorkflowJson:()=>'{"steps":[]}',runsDir:()=>'/fixture/runs'},
    DataManagerFacade:class{paths={dailyLogRoot:'/fixture/log'};storage={ensureDir(){},exists:()=>false,readText:()=>'',writeJsonAtomic:(p,v)=>files.set(p,JSON.stringify(v)),writeTextAtomic:(p,v)=>files.set(p,v)};ensureReady(){}},
    CollectionReminderService:{async recordSuccessfulCollection(){assert.ok([...files.keys()].some(p=>p.endsWith('.md')));marked++;}}
  });
  await Workflow.run('/fixture',{id:'task',title:'fixture',sceneId:12},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}});
  assert.equal(marked,1); assert.equal(closed,1); assert.ok([...files.values()].every(v=>v.includes('android_workflow_model')));
});
await check('Xiaohongshu workflow nodes authorize the configured Decider through the common collection entry', async () => {
  const raw = JSON.stringify({ steps: [
    { type: 'gui_task', action: 'collection_open_app', package_name: 'com.xingin.xhs' },
    { type: 'gui_task', action: 'gui_operation', task_description: '打开公开笔记' },
    { type: 'android_accessibility', action: 'collection_read_pages' },
    { type: 'android_accessibility', action: 'collection_preview' }
  ] });
  const config = { url: 'https://vision.invalid', model: 'saved-model', key: 'private-key' };
  let authorized = false; let replied = false; let receipt;
  const Workflow = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', { dailyLogMaxEntryId,
    Bridge: { createBridge: () => ({ async callMethod(method, run, request, payload) {
      if (method === 'workflowStartCollection') {
        assert.equal(authorized, false); assert.equal(run, raw);
        assert.match(request, /^android-/); assert.equal(payload, false);
        assert.equal(arguments[4], ''); return 'native-run';
      }
      assert.equal(run, 'native-run');
      if (method === 'workflowToolReply') {
        assert.equal(request, 'authorize');
        assert.equal(authorized, true);
        assert.deepEqual(JSON.parse(JSON.parse(payload).response), config);
        replied = true; return true;
      }
      assert.equal(method, 'workflowPoll');
      return JSON.stringify(replied ? { v: 1, status: 'done', result: JSON.stringify({
        status: 'success', message: 'native save', steps: [], resultSummary: '', collectionModelRequests: 1
      }) } : { v: 1, status: 'running', tool: { id: 'authorize', mode: 'collection_authorize' } });
    } }) },
    WorkflowVlm: class {
      async authorizeCollection(tool, authorize) {
        assert.equal(tool.mode, 'collection_authorize');
        await authorize();
        return JSON.stringify(config);
      }
      cancel() {}
    },
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => raw, runsDir: () => '/fixture/runs' },
    DataManagerFacade: class { storage = { ensureDir() {}, writeJsonAtomic: (_, value) => { receipt = value; } }; ensureReady() {} }
  });
  assert.equal(await Workflow.run('/fixture', { id: 'xhs' }, {
    throwIfCancelled() {}, isCancelled: () => false, setHandler() {}
  }, async () => { authorized = true; }, true), false);
  assert.equal(receipt.message, 'native save · 采集模型请求 1 次');
  assert.equal(receipt.result_summary, '');
  assert.equal(receipt.collection_model_requests, 1);
});
await check('later deterministic summary preserves existing model provenance in an appended log', async () => {
  let saved='';
  const Workflow=module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow', { dailyLogMaxEntryId,
    Bridge:{createBridge:()=>({callMethod:async method=>method==='workflowStart'?'run':JSON.stringify({v:1,status:'done',result:JSON.stringify({status:'success',message:'done',resultSummary:'deterministic',steps:[]})})})},
    WorkflowStorage:{updateTaskRun(){},readTaskWorkflowJson:()=>'{"steps":[]}',runsDir:()=>'/fixture/runs'},
    DataManagerFacade:class{paths={dailyLogRoot:'/fixture/log'};storage={ensureDir(){},exists:()=>true,readText:()=> '<!-- DAILY_LOG_METADATA\n{"workflow_metadata":{"source_kind":"android_workflow_model"}}\n-->\n1. model text',writeJsonAtomic(){},writeTextAtomic:(_,text)=>{saved=text;}};ensureReady(){}},
    CollectionReminderService:{async recordSuccessfulCollection(){}}
  });
  await Workflow.run('/fixture',{id:'task',title:'fixture',sceneId:12},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}});
  assert.ok(saved.includes('android_workflow_model'));assert.ok(saved.includes('model text'));assert.ok(saved.includes('model text\n\n2. deterministic'));
});
await check('cross-midnight captures retain their dates, long evidence and numbered text in daily logs', async () => {
  const saved = new Map();
  const long = '合成记录'.repeat(1200) + '\n2. 证据末行';
  const summaryEntries = [{ day: '2026-11-19', text: long }, { day: '2026-11-20', text: '第二天' }];
  const result = { status: 'success', message: '完成', resultSummary: long + '\n第二天', summaryEntries, steps: [] };
  const Workflow = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', { dailyLogMaxEntryId,
    Bridge: { createBridge: () => ({ callMethod: async method => method === 'workflowStart' ? 'run' :
      JSON.stringify({ v: 1, status: 'done', result: JSON.stringify(result) }) }) },
    WorkflowStorage: { updateTaskRun() {}, readTaskWorkflowJson: () => '{"steps":[]}', runsDir: () => '/runs' },
    DataManagerFacade: class { paths = { dailyLogRoot: '/log' }; storage = { ensureDir() {}, exists: () => false, readText: () => '',
      writeJsonAtomic() {}, writeTextAtomic: (path, text) => saved.set(path, text) }; ensureReady() {} },
    CollectionReminderService: { async recordSuccessfulCollection() {} }
  });
  await Workflow.run('/files', { id: 'task', title: 'test', sceneId: 1 }, { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} });
  assert.ok(saved.get('/log/2026-11-19/android-task.md').includes(long.replace('\n2.', '\n  2.')));
  assert.ok(saved.get('/log/2026-11-20/android-task.md').includes('1. 第二天'));
  assert.equal(saved.size, 2);
});
await check('a full day log still leaves a terminal receipt for a saved named WeChat capture', async () => {
  const task={id:'default_weixin_today_chat',title:'今日聊天',sceneId:3};
  const capture={context:{contact_name:'测试'},steps:[
    {type:'gui_task',action:'collection_open_app',package_name:'com.tencent.mm'},
    {type:'gui_task',action:'gui_operation',conversation_title:'${context.contact_name}'},
    {type:'tool',tool_name:'vlm_qa',inputs:{time_context:'capture_only'}},
    {type:'gui_task',action:'gui_operation',operation_mode:'swipe',direction:'down'},
    {type:'android_accessibility',action:'collection_preview',result_source:'summaries'}
  ]};
  const raw=JSON.stringify(capture);
  const previous=Array.from({length:60},(_,i)=>String(i+1)+'. existing').join('\n\n');
  const result={status:'success',message:'部分采集',resultSummary:'模拟原文',steps:[{
    type:'android_accessibility',status:'success',output:{action:'collection_preview',saved:true}
  }],
    collectionModelRequests:1,summaryEntries:[{day:'2026-11-30',text:'模拟原文'}]};
  let receipt;
  const updates=[];
  const AndroidWorkflow=module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow',{
    dailyLogMaxEntryId, WorkflowStorage:{updateTaskRun:(_dir,_id,status,message)=>updates.push([status,message]),
      readTaskWorkflowJson:()=>raw,runsDir:()=>'/fixture/runs'},
    Bridge:{createBridge:()=>({callMethod:async (name, ...args)=>{
      if (name==='workflowStartCollection') {
        assert.equal(args[0], raw);
        assert.equal(args[4], true);
        return 'run';
      }
      return JSON.stringify({v:1,status:'done',result:JSON.stringify(result)});
    }})},
    DataManagerFacade:class {paths={dailyLogRoot:'/fixture/log'};
      storage={ensureDir(){},exists:()=>true,readText:()=>previous,writeJsonAtomic:(_,value)=>{receipt=value;},
        writeTextAtomic:()=>assert.fail('changed the full day log')};
      ensureReady(){}
    }
  });
  await AndroidWorkflow.run('/fixture',task,{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}},
    async()=>{},true,false);
  assert.equal(receipt.result_summary,'模拟原文');
  assert.equal(updates.at(-1)[0],'success');
  assert.match(updates.at(-1)[1],/当日日志已满，采集结果见本机采集/);
});
await check('the host answers page reads in workflow order and replies to each once', async () => {
  const events = [], replied = [];
  const tools = ['first','second'].map(id => ({ id, mode: 'summary' }));
  let receipt;
  const raw = '{"steps":[{"type":"android_accessibility","action":"collection_open_app","package_name":"com.tencent.mm"}]}';
  const AndroidWorkflow = module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow', {
    setTimeout: callback => setTimeout(callback, 1),
    WorkflowStorage: { readTaskWorkflowJson: () => raw, updateTaskRun() {}, runsDir: () => '/fixture' },
    WorkflowVlm: class {
      captureRequests = 2;
      captureReadMillis = 12;
      cancel() {}
      async execute(_run, tool) {
        events.push('execute:' + tool.id);
        return tool.id;
      }
    },
    Bridge: { createBridge: () => ({ async callMethod(name, ...args) {
      if (name === 'workflowStartCollection') return 'job';
      if (name === 'workflowToolReply') {
        replied.push(args[1]);
        events.push('reply:' + args[1]);
        assert.equal(JSON.parse(args[2]).response, args[1]);
        return true;
      }
      assert.equal(name, 'workflowPoll');
      const pending = tools.filter(tool => !replied.includes(tool.id));
      return JSON.stringify(pending.length ? { v:1, status:'running', tool:pending[0] } :
        { v:1, status:'done', result:JSON.stringify({ status:'success', message:'完成', resultSummary:'', steps:[] }) });
    } }) },
    DataManagerFacade: class { ensureReady() {} storage={ensureDir(){},writeJsonAtomic:(_path,value)=>{receipt=value;}}; }
  });
  await AndroidWorkflow.run('/fixture',{id:'fixture'},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}},async()=>{});
  assert.deepEqual(events, ['execute:first', 'reply:first', 'execute:second', 'reply:second']);
  assert.equal(receipt.collection_read_ms, 12);
});
await check('preview stop cancels the model and the next workflow reuses the registered bridge method', async () => {
  const h = harness(false, true);
  let signalRequest;
  const requestSent = new Promise(resolve => { signalRequest = resolve; });
  h.state.response = () => {
    signalRequest();
    return new Promise(() => {});
  };
  let runName, stopPreview, receipt, stopped = false, starts = 0;
  const updates = [];
  const AndroidWorkflow = module('entry/src/main/ets/platform/AndroidWorkflow.ets', 'AndroidWorkflow', {
    WorkflowStorage: {
      readTaskWorkflowJson: () => '{"steps":[{"type":"gui_task","action":"collection_open_app"}]}',
      updateTaskRun: (_dir, _id, status) => updates.push(status), runsDir: () => '/fixture'
    },
    WorkflowVlm: h.model.constructor,
    Bridge: { createBridge: () => ({
      async registerMethod({ name, method }) {
        assert.equal(name, 'workflowPreviewStopped');
        if (stopPreview) { throw new Error('Method already exists!'); }
        stopPreview = method;
      },
      async unRegisterMethod() { throw new Error('Bridge registry retained the method'); },
      async callMethod(name, ...args) {
        if (name === 'workflowStartCollection') { starts++; runName = args[1]; return 'job'; }
        assert.equal(name, 'workflowPoll');
        if (starts === 2) { return JSON.stringify({ v: 1, status: 'done', result: JSON.stringify({
          status: 'success', message: 'completed', resultSummary: '', steps: [], collectionModelRequests: 0
        }) }); }
        return JSON.stringify(stopped ? { v: 1, status: 'done', result: JSON.stringify({
          status: 'cancelled', message: '用户取消采集', resultSummary: '', steps: [], collectionModelRequests: 0
        }) } : { v: 1, status: 'running', tool: {
          ...h.request, image: 'workflows/runs/' + runName + '/shot-1/page.jpg'
        } });
      }
    }) },
    DataManagerFacade: class {
      ensureReady() {}
      storage = { ensureDir() {}, writeJsonAtomic: (_path, value) => { receipt = value; } };
    }
  });
  const pending = AndroidWorkflow.run('/fixture', { id: 'fixture' },
    { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} }, async () => {});
  await requestSent;
  assert.equal(stopPreview('other-run'), false);
  assert.equal(h.state.cancelled, false);
  stopped = true;
  assert.equal(stopPreview(runName), true);
  assert.equal(h.state.cancelled, true);
  await assert.rejects(pending, /用户取消采集/);
  assert.equal(h.state.requests.length, 1);
  assert.equal(receipt.status, 'cancelled');
  assert.equal(receipt.collection_model_requests, 1);
  assert.equal(updates.at(-1), 'cancelled');
  const stoppedRun = runName;
  assert.equal(stopPreview(stoppedRun), false);
  await AndroidWorkflow.run('/fixture', { id: 'fixture' },
    { throwIfCancelled() {}, isCancelled: () => false, setHandler() {} }, async () => {});
  assert.equal(starts, 2);
  assert.equal(receipt.status, 'success');
  assert.equal(stopPreview(stoppedRun), false);
  assert.equal(stopPreview(runName), false);
});
await check('picker cancellation and stale editor selection write no image', async () => {
  let prepared=0;
  const Vlm=module('entry/src/main/ets/platform/WorkflowVlm.ets','WorkflowVlm', {
    GalleryPhotoPicker:class{async selectImageUris(){return ['content://fixture'];}},
    ChatImages:{async prepare(){prepared++;assert.fail('no decode');}},
    WorkflowStorage:{ensureDirectory(){assert.fail('no directory');}}
  });
  assert.equal(await Vlm.pickImage('/fixture',()=>true),'');assert.equal(prepared,0);
});
await check('chosen image is reencoded locally and only decoded byte range is atomically saved', async () => {
  const files=new Map();let source;
  const Vlm=module('entry/src/main/ets/platform/WorkflowVlm.ets','WorkflowVlm', {
    GalleryPhotoPicker:class{async selectImageUris(max){assert.equal(max,1);return ['content://fixture'];}},
    ChatImages:{async prepare(uris){source=uris[0];return ['data:image/jpeg;base64,encoded'];}},
    WorkflowStorage:{ensureDirectory(){}},
    GalleryStorage:{writeBytes:(path,data)=>files.set(path,[...new Uint8Array(data)])},
    util:{Base64Helper:class{decodeSync(){return Uint8Array.from([1,2,255,216,255,217,3]).subarray(2,6);}}},
    fs:{statSync:path=>({size:files.get(path).length}),renameSync:(a,b)=>{files.set(b,files.get(a));files.delete(a);}}
  });
  const path=await Vlm.pickImage('/fixture',()=>false);assert.equal(source,'content://fixture');
  assert.deepEqual(files.get(path.slice(7)),[255,216,255,217]);assert.equal(files.size,1);
});
await check('editor leaving during decode prevents persistent image creation', async () => {
  let stopped=false;
  const Vlm=module('entry/src/main/ets/platform/WorkflowVlm.ets','WorkflowVlm', {
    GalleryPhotoPicker:class{async selectImageUris(){return ['content://fixture'];}},
    ChatImages:{async prepare(){stopped=true;return ['image'];}},
    WorkflowStorage:{ensureDirectory(){assert.fail('no directory');}}
  });
  assert.equal(await Vlm.pickImage('/fixture',()=>stopped),'');
});
for (const rejected of [true, false]) {
  await check(rejected ? 'expired mailbox preserves the original image refusal' : 'expired mailbox never saves a late successful model answer', async () => {
    const updates=[]; let cancelled=0, replies=0;
    const Workflow=module('entry/src/main/ets/platform/AndroidWorkflow.ets','AndroidWorkflow', { dailyLogMaxEntryId,
      Bridge:{createBridge:()=>({async callMethod(method) {
        if(method==='workflowStart') return 'expired-run';
        if(method==='workflowPoll') return JSON.stringify({v:1,status:'running',tool:{id:'expired-request'}});
        if(method==='workflowToolReply'){replies++;return false;}
        if(method==='workflowCancel'){cancelled++;return true;}
        assert.fail(method);
      }})},
      WorkflowVlm:class{async execute(){if(rejected)throw Error('用户取消视觉问答，未发送图片');return 'late answer must stay private';}cancel(){}},
      WorkflowStorage:{readTaskWorkflowJson:()=>'{"steps":[]}',updateTaskRun:(_,__,status,message)=>updates.push({status,message})},
      DataManagerFacade:class{constructor(){assert.fail('No terminal native result: never invent a summary or run record');}},
      CollectionReminderService:{recordSuccessfulCollection(){assert.fail('No collection success');}}
    });
    await assert.rejects(Workflow.run('/fixture',{id:'task'},{throwIfCancelled(){},isCancelled:()=>false,setHandler(){}}),
      rejected ? /用户取消视觉问答/ : /所属任务已结束/);
    assert.equal(replies,1);assert.equal(cancelled,1);
    assert.equal(updates.at(-1).status,'failed');
    assert.match(updates.at(-1).message,/所属任务已结束/);
    assert.ok(!updates.at(-1).message.includes('late answer must stay private'));
  });
}
console.log(JSON.stringify({passed,scope:'Controlled model ports, real ArkTS authorization/transport, local image import and workflow dispatch; no actual model quality claim'}));
