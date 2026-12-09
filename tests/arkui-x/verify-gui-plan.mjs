import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';
const base='.arkui-x-validation/application/project/entry/src/main/ets/';
const text=fs.readFileSync('entry/src/main/ets/platform/GuiPlan.ets','utf8');
const prompts=fs.readFileSync(base+'utils/CloudDeciderPrompt.ets','utf8');
const source=stripTypeScriptTypes((prompts+'\n'+text.replace(/^import\s+[^;]+;\s*/gm,'')).replace(/^export /gm,''));
let allowed=true,active=true,configuration=new Map([['cloudDeciderBaseUrl','https://fixture.invalid/v1'],['cloudDeciderModel','fixture-model'],['cloudDeciderApiKey','synthetic']]);
let nativeReady=true;
let call,reply='{"reasoning":"A visible button","action":"click","parameters":{"bbox":[10,20,50,60]}}',after=()=>{};
const context={InstalledModels:{key:(_role,_url,value)=>value},Bridge:{createBridge:()=>({callMethod:async()=>nativeReady})},AppStorage:{get:key=>configuration.get(key)},AiServiceAccess:{requireAllowed(){assert.ok(allowed,'revoked')}},PrivacyConsent:{requireAccepted(){assert.ok(allowed,'revoked')}},setInterval,clearInterval,
 CloudModelClient:class{cancelActiveRequests(){} async chatCompletionText(value){call=value;after();return reply}}};
const {GuiPlan,parseGuiProposal}=runInNewContext(source+'\n({GuiPlan,parseGuiProposal});',context);
let passed=0; const check=async(name,fn)=>{await fn();passed++;console.log('PASS '+name)};
await check('original Decider prompts and screenshot dimensions reach model without execution',async()=>{const p=new GuiPlan();const r=await p.plan('show settings','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>active);assert.equal(r.action,'click');assert.ok(call.messages[0].content.includes('You are a phone-use AI agent.'));assert.ok(call.messages[0].content.includes('100x200'));assert.equal(call.messages[1].content[1].image_url.url,'data:image/jpeg;base64,AAAA');assert.ok(call.messages[1].content[0].text.includes('No actions executed.'));});
await check('upstream 0–1000 coordinates map once to the displayed image',()=>{const p=parseGuiProposal('{"reasoning":"ok","action":"click","parameters":{"bbox":[500,200,1000,800]}}',200,400,true);assert.deepEqual(Array.from(p.parameters.bbox),[100,80,199,320]);});
await check('strict JSON and known actions reject commands and wrapped output',()=>{for(const s of ['[]','null','```json\n{}\n```','{"reasoning":"x","action":"shell","parameters":{}}','{"reasoning":"x","action":"wait","parameters":{},"command":"bad"}'])assert.throws(()=>parseGuiProposal(s,100,200));});
await check('bounds, finite coordinates and positive regions are enforced',()=>{for(const box of [[-1,0,30,40],[10,20,100,60],[50,20,10,60],[0,1,null,3],[1,2,3]])assert.throws(()=>parseGuiProposal(JSON.stringify({reasoning:'x',action:'click',parameters:{bbox:box}}),100,200));});
await check('required parameters and statuses reject incomplete proposals',()=>{for(const action of ['swipe','click_input','input','open_app','done'])assert.throws(()=>parseGuiProposal(JSON.stringify({reasoning:'x',action,parameters:{}}),100,200));assert.equal(parseGuiProposal('{"reasoning":"claim only","action":"done","parameters":{"status":"success"}}',100,200).action,'done');});
await check('unsafe endpoints are rejected before network',()=>{for(const url of ['http://fixture.invalid','https://u:p@fixture.invalid','https://fixture.invalid?k=x','']){configuration.set('cloudDeciderBaseUrl',url);assert.throws(()=>new GuiPlan().config());}configuration.set('cloudDeciderBaseUrl','https://fixture.invalid/v1');});
await check('revocation prevents request and discards pending reply',async()=>{const p=new GuiPlan();allowed=false;await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>true));allowed=true;after=()=>{allowed=false};await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>true));allowed=true;after=()=>{};});
await check('navigation and configuration changes discard pending reply',async()=>{const p=new GuiPlan();after=()=>{active=false};await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>active));active=true;after=()=>configuration.set('cloudDeciderModel','changed');await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>true));after=()=>{};});
await check('empty task, untrusted data URL and oversized inputs never send',async()=>{const p=new GuiPlan();for(const args of [['','data:image/jpeg;base64,AAAA'],['x','https://fixture.invalid/image'],['x'.repeat(2001),'data:image/jpeg;base64,AAAA']])await assert.rejects(p.plan(...args,100,200,p.config(),()=>true));});
await check('native foreground rejection blocks starts and drops returned proposals',async()=>{const p=new GuiPlan();nativeReady=false;await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>true));nativeReady=true;after=()=>{nativeReady=false};await assert.rejects(p.plan('x','data:image/jpeg;base64,AAAA',100,200,p.config(),()=>true));nativeReady=true;after=()=>{};});
const pageText = fs.readFileSync(base + 'pages/task/GuiPlanPage.ets', 'utf8');
const settingsText = fs.readFileSync(base + 'pages/settings/SettingsCenterPage.ets', 'utf8');
const bridgeText = fs.readFileSync('shared-app/src/main/java/com/clawmate/shared/PlatformBridge.kt', 'utf8');
const assistantText = fs.readFileSync('android-capabilities/src/main/java/com/clawmate/platform/display/WirelessPairingActivity.kt', 'utf8');
await check('wireless debugging opens its assistant directly and foreground control retains its own authorization route', () => {
  assert.match(settingsText, /title: '无线调试连接'[^\n]*\n\s+onOpen:.*openWirelessAssistant/);
  assert.match(pageText, /title: '无线调试连接'[^\n]*\n\s+action:.*guiWirelessPairing/);
  assert.match(bridgeText, /fun guiWirelessPairing\(\)[\s\S]*?startActivity\(Intent\(activity, .*WirelessPairingActivity::class.java\)\)/);
  assert.match(bridgeText, /fun guiControlSettings\(\)/);
  assert.ok(pageText.includes("this.open('guiControlSettings')"));
  assert.ok(pageText.includes("this.open('guiControlOpen')"));
  assert.doesNotMatch(bridgeText, /guiWirelessTaskSetupManual|mikaAppAccessSettings|guiControlGrants|mikaPaceSettings/);
  assert.doesNotMatch(assistantText, /EditText|手动连接|WirelessDisplayPairing\.(?:pair|connect)\(/);
  assert.match(assistantText, /WirelessDisplayPairing\.autoSetup\(/);
  assert.match(assistantText, /开发者选项/);
  assert.match(assistantText, /使用配对码配对设备/);
});
await check('the settings entry reports launch failure and coalesces repeated taps', async () => {
  const launch = settingsText.slice(settingsText.indexOf('  private openingWirelessAssistant:'),
    settingsText.indexOf('  @Builder WirelessAssistantEntry'));
  const calls = [], toasts = [];
  let failure = '打开页面失败', waiting;
  const SettingsEntry = runInNewContext(stripTypeScriptTypes('class SettingsEntry {' + launch + '}\nSettingsEntry'), {
    showToastSafely: message => toasts.push(message),
    Bridge: { createBridge: () => ({ async callMethod(method) {
      calls.push(method);
      if (failure) throw new Error(failure);
      await waiting;
    } }) }
  });
  const page = new SettingsEntry();
  await page.openWirelessAssistant();
  assert.deepEqual(toasts, [failure]);
  assert.equal(page.openingWirelessAssistant, false);
  failure = undefined;
  calls.length = 0;
  let finish;
  waiting = new Promise(resolve => { finish = resolve; });
  const first = page.openWirelessAssistant();
  await page.openWirelessAssistant();
  assert.deepEqual(calls, ['guiWirelessPairing']);
  finish();
  await first;
  assert.equal(page.openingWirelessAssistant, false);
});
console.log(JSON.stringify({passed,scope:'Shared planner contract and native settings routes on the generated page'}));
