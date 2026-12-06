import { styleFrontendDialogs } from './dialog-style.mjs';
import { replaceChecked, applyPatches } from './source-patches.mjs';
import { syncOverlays, recordPrepared } from './build-state.mjs';
import { buildChatContextSource } from './context-source.mjs';
import { buildAndroidGallerySource } from './gallery-source.mjs';
import { buildMimoProtocol } from './voice-source.mjs';
import { localChatControls, localModelSettings } from './local-inference-source.mjs';
import { androidPageTemplates, patchCollectionTaskPage } from './collection-workflow-source.mjs';
import { applyTaskHomeLayout } from './task-home-source.mjs';
import { applyTaskEditorShell } from './task-editor-source.mjs';
import { applyTaskEditorNodes } from './task-editor-nodes-source.mjs';
import { applyTaskEditorFields } from './task-editor-fields-source.mjs';
import { applyTaskEditorLoop } from './task-editor-loop-source.mjs';
import { applyTaskEditorCondition } from './task-editor-condition-source.mjs';
import { applyTaskEditorAppPicker } from './task-editor-app-picker-source.mjs';
import { applyTaskRenamePage, applyTaskRenameStorage } from './task-rename-source.mjs';
import { verifySources, toolchainPaths, checkedPath, checkedPaths } from './bootstrap.mjs';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '..');
const scratch = path.join(repo, '.arkui-x-validation');
const template = path.join(here, 'template');
const project = checkedPath(repo, '.arkui-x-validation/application/project');
const sourceInputs = verifySources(repo, path.join(scratch, 'reference'));
const tools = toolchainPaths(repo);
fs.mkdirSync(project, { recursive: true });
fs.writeFileSync(checkedPath(repo, '.arkui-x-validation/application/project/local.properties'),
  'sdk.dir=' + tools.openHarmonySdk.split(path.sep).join('/') + '\n' +
  'arkui-x.sdk.dir=' + tools.arkuiXSdk.split(path.sep).join('/') + '\n');
// Only reset these owned generated directories, after checking every old path
// for links. No source/template/SDK or private application data is removed.
for (const relative of ['AppScope', 'hvigor', 'entry/src/main/resources', 'entry/src/main/ets']) {
  const target = checkedPath(repo, '.arkui-x-validation/application/project/' + relative);
  const validate = directory => {
    for (const item of fs.readdirSync(directory, { withFileTypes: true })) {
      if (item.isSymbolicLink()) throw new Error('Generated resources must not contain links');
      if (item.isDirectory()) validate(path.join(directory, item.name));
    }
  };
  if (fs.existsSync(target)) { validate(target); fs.rmSync(target, { recursive: true }); }
}
// Only copy known template configuration and resources, never application data,
// local.properties, signing files, node_modules contents or build outputs.
for (const item of ['AppScope', 'hvigor', 'entry/src/main/ets/entryability']) {
  fs.cpSync(path.join(template, item), path.join(project, item), { recursive: true });
}
const resources = sourceInputs.files.filter(file => !file.path.includes('/ets/'));
const resourceTargets = checkedPaths(project, resources.map(input => input.target || input.path));
for (const [index, input] of resources.entries()) {
  const target = resourceTargets[index];
  fs.mkdirSync(path.dirname(target), { recursive: true });
  fs.writeFileSync(target, input.bytes);
}
const weiboConfig = 'entry/src/main/resources/rawfile/workflows/configs/default_weibo_hot_search.json';
const androidWeibo = fs.readFileSync(path.join(template, weiboConfig), 'utf8');
fs.writeFileSync(checkedPath(repo, '.arkui-x-validation/application/project/' + weiboConfig), androidWeibo);
const xhsConfig = 'entry/src/main/resources/rawfile/workflows/configs/default_xhs_public_notes.json';
const androidXhs = fs.readFileSync(path.join(template, xhsConfig), 'utf8');
fs.writeFileSync(checkedPath(repo, '.arkui-x-validation/application/project/' + xhsConfig), androidXhs);
const workflowRoot = 'entry/src/main/resources/rawfile/workflows/configs';
const pageTemplates = androidPageTemplates(id => {
  const input = sourceInputs.files.find(file => (file.target || file.path) === workflowRoot + '/' + id + '.json');
  if (!input) throw new Error('Missing locked workflow ' + id);
  return input.bytes.toString('utf8');
});
for (const { id, raw } of pageTemplates) {
  fs.writeFileSync(checkedPath(repo, '.arkui-x-validation/application/project/' + workflowRoot + '/' + id + '.json'), raw);
}
const androidWorkflowFallbacks = [
  ...pageTemplates, { id: 'default_weibo_hot_search', raw: androidWeibo },
  { id: 'default_xhs_public_notes', raw: androidXhs }
].map(({ id, raw }) => `    if (taskId === '${id}') { return ${JSON.stringify(raw)}; }`).join('\n');
const legacyChatSteps = pageTemplates.filter(({ legacySteps }) => legacySteps !== null)
  .map(({ id, legacySteps }) => `    if (taskId === '${id}') { return ${JSON.stringify(JSON.stringify(legacySteps))}; }`).join('\n');
const previousChatPageLimitSteps = pageTemplates.filter(({ previousPageLimitSteps }) => previousPageLimitSteps !== undefined)
  .map(({ id, previousPageLimitSteps }) => `    if (taskId === '${id}') { return ${JSON.stringify(JSON.stringify(previousPageLimitSteps))}; }`).join('\n');
const fixedRecentSteps = pageTemplates.find(({ id }) => id === 'default_weixin_chat').fixedSwipeSteps;
const previousRecentSteps = structuredClone(fixedRecentSteps);
const blockingRecentSteps = JSON.parse(JSON.stringify(previousRecentSteps));
blockingRecentSteps[1].steps[1].inputs.blocking = true;
blockingRecentSteps[1].steps[1].inputs.json_schema = { summary: { type: 'string' } };
previousRecentSteps[1].times = 5;
delete previousRecentSteps[1].steps[1].inputs.blocking;
delete previousRecentSteps[1].steps[1].inputs.json_schema;
const todayTemplate = pageTemplates.find(({ id }) => id === 'default_weixin_today_chat');
const fixedTodaySteps = todayTemplate.fixedSwipeSteps;
const previousAndroidToday = structuredClone(todayTemplate.previousPageLimitSteps);
previousAndroidToday[1].max_times = 5;
const previousAndroidNextPage = previousAndroidToday[1].steps[2];
previousAndroidNextPage.condition = {
  left: '${loop.last}:' + previousAndroidNextPage.condition.left, operator: '==', right: 'false:true'
};
const serialTrialToday = structuredClone(todayTemplate.prePaletteSteps);
const serialTrialCapture = serialTrialToday[1];
serialTrialCapture.break_if.left = '${steps.2.output.structured_output.contains_today_chat}';
serialTrialCapture.steps[2].condition.left = '${loop.last}:' + serialTrialCapture.break_if.left;
const previousTodaySteps = structuredClone(fixedTodaySteps);
const oldCapture = previousTodaySteps[1];
oldCapture.max_times = 5;
delete oldCapture.steps[1].inputs.json_schema.continue_history;
for (const condition of [oldCapture.break_if, oldCapture.steps[2].condition]) {
  condition.left = '${steps.2.output.structured_output.contains_today_chat}';
}
for (const item of ['hvigorfile.ts', 'oh-package.json5', 'entry/oh-package.json5', 'entry/hvigorfile.ts', 'entry/src/main/module.json5']) {
  fs.copyFileSync(path.join(template, item), checkedPath(repo, '.arkui-x-validation/application/project/' + item));
}
const writeJson = (name, value) => {
  const file = checkedPath(repo, '.arkui-x-validation/application/project/' + name);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(value, null, 2));
};
writeJson('build-profile.json5', { app: { signingConfigs: [], products: [{ name: 'default',
  compileSdkVersion: 20, compatibleSdkVersion: 20, targetSdkVersion: 20, runtimeOS: 'OpenHarmony' }],
  buildModeSet: [{ name: 'debug' }, { name: 'release' }] },
  modules: [{ name: 'entry', srcPath: './entry', targets: [{ name: 'default', applyToProducts: ['default'] }] }] });
writeJson('.arkui-x/arkui-x-config.json5', { crossplatform: true, modules: ['entry'] });
const app = JSON.parse(fs.readFileSync(path.join(project, 'AppScope/app.json5'), 'utf8'));
app.app.bundleName = 'com.clawmate.shared';
writeJson('AppScope/app.json5', app);
const modules = path.join(project, 'node_modules');
if (fs.lstatSync(modules, { throwIfNoEntry: false })?.isSymbolicLink()) {
  if (fs.realpathSync(modules) !== fs.realpathSync(path.join(tools.buildTools, 'node_modules'))) fs.unlinkSync(modules);
} else if (fs.existsSync(modules)) { throw new Error('Generated node_modules must be a toolchain link'); }
if (!fs.existsSync(modules)) fs.symlinkSync(path.join(tools.buildTools, 'node_modules'), modules, 'junction');
const generatedOverlay = path.join(scratch, 'application/overlays');
syncOverlays(path.join(here, 'adapters'), generatedOverlay, scratch);
const reference = path.join(scratch, 'reference/entry/src/main/ets');
const read = name => fs.readFileSync(path.join(reference, name), 'utf8');
const overlay = (name, value) => {
  const file = path.join(generatedOverlay, name);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, value);
};
// Keep the pinned Harmony collection and pagination rules; Android supplies the visible window.
const structuredRecovery = 'utils/WorkflowStructuredRecovery.ets';
overlay(structuredRecovery, applyPatches(read(structuredRecovery), [
  ["import { JSON as ArkJSON } from '@kit.ArkTS';", ''],
  ['ArkJSON.parse(', 'JSON.parse(', { all: true, expected: 2 }]
]));
const wechatCollector = 'utils/wechat/PhoneWechatAutoSummaryClient.ets';
overlay(wechatCollector, applyPatches(read(wechatCollector), [
  ["import { JSON as ArkJSON } from '@kit.ArkTS';", ''],
  ['ArkJSON.stringify(wechatContacts(root))', 'JSON.stringify(wechatContacts(root))'],
  ["import { PhoneHdcWorkflowBridge } from '../selfhdc/PhoneHdcWorkflowBridge';", ''],
  [/export class WechatPhoneHdcDevice implements WechatPhoneDevice \{[\s\S]+?\n\}\n/, ''],
  ["'先关闭再启动微信 · 手机直接 HDC'", "'正在打开已确认的微信窗口'"],
  ["if (DebugSettings.isEnabled()) { artifact = this.storage.writeRawArtifact(this.runId, 'ui_' + sequence + '.json', text); }", ''],
  ["import { DebugSettings } from '../DebugSettings';", '']
]));
const wechatParser = 'utils/wechat/WechatUiParser.ets';
overlay(wechatParser, applyPatches(read(wechatParser), [
  ["import { JSON as ArkJSON } from '@kit.ArkTS';", ''],
  ['ArkJSON.', 'JSON.', { all: true, expected: 4 }]
]));
const wechatTypes = 'utils/wechat/WechatAutoSummaryTypes.ets';
overlay(wechatTypes, replaceChecked(read(wechatTypes), '  history_mode?: string;\n}', '  history_mode?: string;\n  collection_stop_reason?: string;\n  coverage_complete?: boolean;\n}'));
overlay('utils/WorkflowTypes.ets', replaceChecked(read('utils/WorkflowTypes.ets'), '  action?: string;\n  x?: number;',
  '  action?: string;\n  operation_mode?: string;\n  allow_text_input?: boolean;\n  item_limit?: number;\n  collection_fields?: WorkflowJsonMap;\n  page_limit?: number;\n  ready_text?: string;\n  target_text?: string;\n  duration_ms?: number;\n  swipe_basis?: string;\n  x?: number;'));
overlay('utils/WorkflowStorage.ets', applyTaskRenameStorage(applyPatches(read('utils/WorkflowStorage.ets'), [
  ["import { AppLogger }", "import { DataManagerStorage } from '../datamanager/DataManagerStorage';\nimport { migrateCollectionWorkflow } from '../platform/CollectionWorkflowMigration';\nimport { WorkflowSwipeConfig } from '../platform/WorkflowSwipeConfig';\nimport { AppLogger }"],
  ["  {\n    id: 'default_xiaohongshu_history',", `  {
    id: 'default_xhs_public_notes',
    sceneId: 5,
    fileName: 'default_xhs_public_notes.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_xhs_public_notes.json'
  },
  {
    id: 'default_xiaohongshu_history',`],
  ['  private static defaultWorkflowJsonForConfig(filesDir: string, config: DefaultWorkflowConfig): string {',
    `  private static androidWorkflowFallback(taskId: string): string {
${androidWorkflowFallbacks}
    return '';
  }

  private static legacyChatSteps(taskId: string): string {
${legacyChatSteps}
    return '';
  }

  private static previousChatPageLimitSteps(taskId: string): string {
${previousChatPageLimitSteps}
    return '';
  }

  private static migrateLegacyChatWorkflow(taskId: string, raw: string, includeOlder: boolean = true): string {
    let original = WorkflowStorage.legacyChatSteps(taskId);
    if (original.length === 0) { return ''; }
    try {
      let stored = WorkflowStorage.validateWorkflowJson(raw, false);
      WorkflowSwipeConfig.clearSavedValues(stored.steps);
      let steps = stringifyJsonCompat(stored.steps as Object);
      let current = WorkflowStorage.validateWorkflowJson(WorkflowStorage.androidWorkflowFallback(taskId));
      let currentSteps = stringifyJsonCompat(current.steps as Object);
      if (steps === currentSteps || stored.steps.length === 0) { return ''; }
      // The graphical editor makes these two default values explicit when saving a contact.
      let open = stored.steps[0];
      if (open.name === undefined) { open.name = ''; }
      if (open.on_error === undefined) { open.on_error = 'stop'; }
      let editorSteps = stringifyJsonCompat(stored.steps as Object);
      const previousAndroid = taskId === 'default_weixin_today_chat' ? ${JSON.stringify(JSON.stringify(previousAndroidToday))} : '';
      const previousTrial = taskId === 'default_weixin_today_chat' ? ${JSON.stringify(JSON.stringify(serialTrialToday))} : '';
      if (editorSteps === WorkflowStorage.previousChatPageLimitSteps(taskId) || editorSteps === previousAndroid ||
        editorSteps === previousTrial) {
        let saved = WorkflowStorage.validateWorkflowJson(raw, false);
        saved.steps[0] = open;
        let loop = saved.steps[1];
        let currentLoop = current.steps[1];
        loop.times = currentLoop.times;
        loop.max_times = currentLoop.max_times;
        loop.break_if = currentLoop.break_if;
        if (loop.steps && currentLoop.steps) {
          loop.steps[1].inputs = currentLoop.steps[1].inputs;
          loop.steps[2].condition = currentLoop.steps[2].condition;
        }
        if (saved.metadata?.description === '收集指定微信用户近3页的聊天记录') {
          saved.metadata.description = current.metadata?.description;
        }
        return stringifyJsonCompat(saved as Object, 2);
      }
      if (!includeOlder) { return ''; }
      let fixedSwipe = taskId === 'default_weixin_chat' ? ${JSON.stringify(JSON.stringify(fixedRecentSteps))} :
        ${JSON.stringify(JSON.stringify(fixedTodaySteps))};
      let priorRecent = taskId === 'default_weixin_chat' ? ${JSON.stringify(JSON.stringify(previousRecentSteps))} : '';
      let blockingRecent = taskId === 'default_weixin_chat' ? ${JSON.stringify(JSON.stringify(blockingRecentSteps))} : '';
      let priorToday = taskId === 'default_weixin_today_chat' ? ${JSON.stringify(JSON.stringify(previousTodaySteps))} : '';
      if (steps !== original && editorSteps !== fixedSwipe && editorSteps !== priorRecent &&
        editorSteps !== blockingRecent && editorSteps !== priorToday && editorSteps !== currentSteps) {
        // Contact-only edits in the pre-Android upstream defaults have these exact step digests.
        let digest = taskId === 'default_weixin_chat' ? '3b9f1dfb8052fedc6051e09e3bb6586561e97c01f402c7234b257dde1b0eabe3' : '7f160813b6c9e58c3b0afb759f3094b24a83b4de042b131423156e68d496c3d5';
        if (new DataManagerStorage().sha256Text(steps) !== digest) { return ''; }
      }
      stored.steps = current.steps;
      if (stored.metadata?.description === '收集指定微信用户近3页的聊天记录') {
        stored.metadata.description = current.metadata?.description;
      }
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static normalizeCollectionGraph(taskId: string, raw: string): string {
    const history = WorkflowStorage.migrateLegacyChatWorkflow(taskId, raw) || raw;
    return migrateCollectionWorkflow(history, WorkflowStorage.androidWorkflowFallback('default_weibo_hot_search'),
      WorkflowStorage.androidWorkflowFallback('default_xhs_public_notes'));
  }

  private static prepareSwipeJson(raw: string, workflow: WorkflowDefinition): string {
    return WorkflowSwipeConfig.prepare(workflow) ? stringifyJsonCompat(workflow as Object, 2) : raw;
  }

  private static defaultWithSavedSwipes(template: string, saved: string): string {
    if (!saved.includes('"swipe_basis"') || !template.includes('"swipe"')) { return template; }
    try {
      let workflow = WorkflowStorage.validateWorkflowJson(saved);
      WorkflowSwipeConfig.clearSavedValues(workflow.steps);
      if (stringifyJsonCompat(workflow as Object) === stringifyJsonCompat(WorkflowStorage.validateWorkflowJson(template) as Object)) {
        return saved;
      }
    } catch (error) { }
    return template;
  }

  private static defaultWorkflowJsonForConfig(filesDir: string, config: DefaultWorkflowConfig): string {`],
  ['    if (filesDir.length > 0) {\n      try {\n        let path = WorkflowStorage.configPath(filesDir, config.fileName);',
    `    let androidDefault = WorkflowStorage.androidWorkflowFallback(config.id);
    if (androidDefault.length > 0) { return androidDefault; }
    if (filesDir.length > 0) {
      try {
        let path = WorkflowStorage.configPath(filesDir, config.fileName);`],
  ['    let userModified = storedTask.isUserModified === true;', `    let userModified = storedTask.isUserModified === true;
    let migratedChat = WorkflowStorage.migrateLegacyChatWorkflow(defaultTask.id, storedTask.workflowJson, userModified);`],
  ['workflowJson: userModified ? WorkflowStorage.nonEmptyOrDefault(storedTask.workflowJson, defaultTask.workflowJson) :',
    'workflowJson: migratedChat.length > 0 ? migratedChat : userModified ? WorkflowStorage.nonEmptyOrDefault(storedTask.workflowJson, defaultTask.workflowJson) :'],
  ['        defaultTask.workflowJson,\n      lastStatus:',
    '        WorkflowStorage.defaultWithSavedSwipes(defaultTask.workflowJson, storedTask.workflowJson),\n      lastStatus:'],
  [
    `    if (WorkflowStorage.isCodeDefinedDefaultTaskId(task.id) && task.isUserModified !== true) {
      return task;
    }
    if (task.configFileName.length === 0) {
      return task;
    }
    try {
      let rawJson = WorkflowStorage.readText(WorkflowStorage.configPath(filesDir, task.configFileName));
      let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
      let title = WorkflowStorage.titleForWorkflow(workflow);
      let source = WorkflowStorage.sourceForWorkflow(workflow);`,
    `    let usesIndex = (WorkflowStorage.isCodeDefinedDefaultTaskId(task.id) && task.isUserModified !== true) ||
      task.configFileName.length === 0;
    try {
      let rawJson = WorkflowStorage.readTaskWorkflowJson(filesDir, task);
      let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
      rawJson = WorkflowStorage.prepareSwipeJson(rawJson, workflow);
      let title = usesIndex ? task.title : WorkflowStorage.titleForWorkflow(workflow);
      let source = usesIndex ? task.source : WorkflowStorage.sourceForWorkflow(workflow);`
  ],
  ['  static readTaskWorkflowJson(filesDir: string, task: WorkflowTask): string {',
    `  static readTaskWorkflowJson(filesDir: string, task: WorkflowTask): string {
    return WorkflowStorage.normalizeCollectionGraph(task.id, WorkflowStorage.readStoredTaskWorkflowJson(filesDir, task));
  }

  private static readStoredTaskWorkflowJson(filesDir: string, task: WorkflowTask): string {`],
  ['let syncedRecovered = WorkflowStorage.syncCodeDefinedDefaultTasks(filesDir, recovered);',
    `let syncedRecovered = WorkflowStorage.syncTasksFromConfigFiles(filesDir,
            WorkflowStorage.syncCodeDefinedDefaultTasks(filesDir, recovered));`, { all: true, expected: 2 }],
  ['let task = WorkflowStorage.createTaskFromJson(filesDir, sceneId, rawJson, taskId);',
    'let task = WorkflowStorage.createTaskFromJson(filesDir, sceneId, rawJson, taskId, false);'],
  [
    `        if (defaultTask) {
          task = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
        }
        recovered.push(task);`,
    `        if (defaultTask) {
          // A recovered config can be the only copy of a user's edits.
          task.isUserModified = stringifyJsonCompat(WorkflowStorage.validateWorkflowJson(task.workflowJson, false) as Object) !==
            stringifyJsonCompat(WorkflowStorage.validateWorkflowJson(defaultTask.workflowJson, false) as Object);
          task = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
        }
        recovered.push(task);`],
  [`filesDir: string, sceneId: number, rawJson: string, existingId?: string): WorkflowTask {
    let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);`,
    `filesDir: string, sceneId: number, rawJson: string, existingId?: string, prepareSwipes: boolean = true): WorkflowTask {
    rawJson = WorkflowStorage.normalizeCollectionGraph(existingId || '', rawJson);
    let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
    if (prepareSwipes) { rawJson = WorkflowStorage.prepareSwipeJson(rawJson, workflow); }`],
  ['static createDefaultTasks(filesDir: string): WorkflowTask[] {',
    'static createDefaultTasks(filesDir: string, prepareSwipes: boolean = true): WorkflowTask[] {'],
  ['WorkflowStorage.defaultWorkflowJsonForConfig(filesDir, config), config.id));',
    'WorkflowStorage.defaultWorkflowJsonForConfig(filesDir, config), config.id, prepareSwipes));'],
  ['let defaults = WorkflowStorage.createDefaultTasks(filesDir);\n    let deletedDefaults',
    'let defaults = WorkflowStorage.createDefaultTasks(filesDir, false);\n    let deletedDefaults'],
  ['let defaults = WorkflowStorage.createDefaultTasks(filesDir);\n    for (let i = 0; i < defaults.length; i++)',
    'let defaults = WorkflowStorage.createDefaultTasks(filesDir, false);\n    for (let i = 0; i < defaults.length; i++)'],
  ['      return WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);\n    }\n    return task;',
    `      task = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
    }
    task.workflowJson = WorkflowStorage.normalizeCollectionGraph(task.id, task.workflowJson);
    task.workflowJson = WorkflowStorage.prepareSwipeJson(task.workflowJson, WorkflowStorage.validateWorkflowJson(task.workflowJson, false));
    return task;`],
  [/  static defaultWeixinWorkflow\(\): string \{[^]*?\n  \}/,
    "  static defaultWeixinWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_weixin_chat'); }"],
  [/  static defaultWeixinTodayWorkflow\(\): string \{[^]*?\n  \}/,
    "  static defaultWeixinTodayWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_weixin_today_chat'); }"],
  [/  static defaultWeiboWorkflow\(\): string \{[^]*?\n  \}/,
    '  static defaultWeiboWorkflow(): string { return ' + JSON.stringify(androidWeibo) + '; }'],
  ["stepType === 'loop' || stepType === 'if';", "stepType === 'loop' || stepType === 'if' || stepType === 'android_accessibility';"],
  ['      title: WorkflowStorage.nonEmptyOrDefault(storedTask.title, defaultTask.title),\n      source: WorkflowStorage.nonEmptyOrDefault(storedTask.source, defaultTask.source),',
    `      title: defaultTask.id === 'default_weibo_hot_search' && !userModified ? defaultTask.title :
        defaultTask.id === 'default_weixin_chat' && storedTask.title === '收集指定微信用户近3页的聊天记录' &&
          (!userModified || migratedChat.length > 0) ? defaultTask.title :
        WorkflowStorage.nonEmptyOrDefault(storedTask.title, defaultTask.title),
      source: defaultTask.id === 'default_weibo_hot_search' && !userModified ? defaultTask.source :
        WorkflowStorage.nonEmptyOrDefault(storedTask.source, defaultTask.source),`]
])));
const mainTabs = read('pages/main/FloatingMainTabs.ets');
const navigationConstants = ['TAB_BAR_HEIGHT', 'TAB_BAR_BOTTOM_MARGIN', 'TAB_BAR_SIDE_MARGIN'].map(name => {
  const match = mainTabs.match(new RegExp(`const ${name}: number = \\d+;`));
  if (!match) throw new Error('Upstream navigation metric changed: ' + name);
  return 'export ' + match[0];
});
const sourceIndex = read('pages/Index.ets');
overlay('platform/UpstreamMimoVoice.ets', buildMimoProtocol(read('utils/voice/MimoVoiceClient.ets')));
overlay('platform/UpstreamChatContext.ets', buildChatContextSource(sourceIndex));
const navigationMethods = ['tabIconResource', 'tabBarStyle'].map(name => {
  const match = sourceIndex.match(new RegExp(`  private ${name}\\([^]*?\\n  \\}`));
  if (!match) throw new Error('Upstream navigation method changed: ' + name);
  const method = replaceChecked(match[0], 'private ', 'static ');
  return name === 'tabBarStyle' ? replaceChecked(method, 'this.tabIconResource', 'NavigationStyle.tabIconResource') : method;
});
overlay('platform/NavigationStyle.ets', "import { AppTheme } from '../utils/AppTheme';\n" +
  "import { MainTabIndex, mainTabIcon, mainTabLabel } from '../pages/main/MainTabConfig';\n" +
  navigationConstants.join('\n') + '\nexport const MAIN_NAVIGATION_INSET: number = TAB_BAR_HEIGHT + TAB_BAR_BOTTOM_MARGIN + 12;\n' +
  'export class NavigationStyle {\n' + navigationMethods.join('\n') + '\n}\n');
overlay('utils/gallery/GalleryAnalyzer.ets', replaceChecked(read('utils/gallery/GalleryAnalyzer.ets'), 'this.ocrService.recognize(pixelMap)', 'this.ocrService.recognizeUri(uri)'));
// Keep the native setup reason with its originating receipt across chat reloads and UI copies.
overlay('pages/chat/ChatSessionTypes.ets', applyPatches(read('pages/chat/ChatSessionTypes.ets'), [
  ['export interface ChatMessage {', 'export interface ChatMessage {\n  readEvidence?: string;\n  setupIssue?: string;\n  codexRunIds?: string[];'],
  ['        trace: message.trace.slice(),', '        readEvidence: message.readEvidence,\n        setupIssue: message.setupIssue,\n        codexRunIds: message.codexRunIds?.slice(),\n        trace: message.trace.slice(),', { all: true, expected: 2 }]
]));
overlay('utils/ChatSessionStorage.ets', applyPatches(read('utils/ChatSessionStorage.ets'), [
  ["import fs from", "import { MemoryChangeJournal } from '../datamanager/MemoryChangeJournal';\nimport { DataManagerStorage } from '../datamanager/DataManagerStorage';\nimport fs from"],
  ['static saveSession(filesDir: string, session: ChatSessionRecord): void {',
    "static saveSession(filesDir: string, session: ChatSessionRecord): void {\n    new MemoryChangeJournal(filesDir, new DataManagerStorage()).mark('chat', session.id);"],
  ['static deleteSession(filesDir: string, sessionId: string): boolean {',
    "static deleteSession(filesDir: string, sessionId: string): boolean {\n    new MemoryChangeJournal(filesDir, new DataManagerStorage()).mark('chat', sessionId);"],
  ['        content: visibleContent,', '        content: visibleContent,\n        readEvidence: message.readEvidence,\n        setupIssue: message.setupIssue,'],
  ['      let voiceMetadata = chatMessageVoiceMetadataForStorage(message);', `      if (Array.isArray(message.codexRunIds)) {
        const valid = message.codexRunIds.filter((id: string): boolean => typeof id === 'string' && /^[a-zA-Z0-9-]{32,36}$/.test(id));
        if (valid.length > 0) { normalizedMessage.codexRunIds = Array.from(new Set<string>(valid)).slice(0, 8); }
      }
      let voiceMetadata = chatMessageVoiceMetadataForStorage(message);`]
]));
overlay('pages/chat/ChatMessageUiModel.ets', applyPatches(read('pages/chat/ChatMessageUiModel.ets'), [
  ['export class ChatMessageDetailUiModel {', "export class ChatMessageDetailUiModel {\n  readEvidence: string = '';\n  setupIssue: string = '';\n  codexRunIds: string[] = [];"],
  ['    if (this.content !== message.content)', `    this.readEvidence = message.readEvidence || '';
    this.setupIssue = message.setupIssue || '';
    const codexRunIds = message.codexRunIds || [];
    if (this.codexRunIds.length !== codexRunIds.length ||
      this.codexRunIds.some((id: string, index: number): boolean => id !== codexRunIds[index])) {
      this.codexRunIds = codexRunIds.slice();
    }
    if (this.content !== message.content)`],
  ['      content: this.detail.content,', '      content: this.detail.content,\n      readEvidence: this.detail.readEvidence,\n      setupIssue: this.detail.setupIssue,\n      codexRunIds: this.detail.codexRunIds.slice(),']
]));
let messageList = replaceChecked(read('pages/chat/ChatMessageList.ets'), "import { pasteboard } from '@kit.BasicServicesKit';",
  "import { pasteboard } from '../../platform/Pasteboard';\nimport { PhoneSetupActions } from './PhoneSetupActions';\nimport { PhoneReadEvidence } from './PhoneReadEvidence';");
messageList = applyPatches(messageList, [
  [/(struct (?:ChatMessageList|ChatMessageRow|ChatMessageContentBlock|ChatMessageBubbleBody|ChatBubbleView) \{)/g,
    '$1\n  onPhoneSetup: (id: string, retry: boolean) => void = () => {};', { expected: 5 }],
  [/((?:ChatMessageRow|ChatMessageContentBlock|ChatMessageBubbleBody|ChatBubbleView)\(\{\n)( +)message: /g,
    '$1$2onPhoneSetup: this.onPhoneSetup,\n$2message: ', { expected: 5 }],
  ["import { PhoneReadEvidence } from './PhoneReadEvidence';", "import { PhoneReadEvidence } from './PhoneReadEvidence';\nimport { CodexChatRunCard } from '../codex/CodexChatRunCard';"],
  [/(struct (?:ChatMessageList|ChatMessageRow|ChatMessageContentBlock) \{)/g,
    "$1\n  @Prop codexSessionId: string = '';", { expected: 3 }],
  [/((?:ChatMessageRow|ChatMessageContentBlock)\(\{\n)( +)onPhoneSetup: /g,
    '$1$2codexSessionId: this.codexSessionId,\n$2onPhoneSetup: ', { expected: 3 }],
  ['    }\n    .width(MESSAGE_BUBBLE_WIDTH)\n  }\n}\n\n@Component\nstruct ChatMessageRow', `      ChatCodexResults({ detail: this.message.detail, sessionId: this.codexSessionId })
    }
    .width(MESSAGE_BUBBLE_WIDTH)
  }
}

@Component
struct ChatCodexResults {
  @ObjectLink detail: ChatMessageDetailUiModel;
  @Prop sessionId: string = '';

  build() {
    if (this.sessionId) {
      ForEach(this.detail.codexRunIds, (runId: string): void => {
        CodexChatRunCard({ runId: runId, sessionId: this.sessionId })
      }, (runId: string): string => this.sessionId + '/' + runId)
    }
  }
}

@Component
struct ChatMessageRow`],
  ['      ChatMarkdownContentView({ detail: this.message.detail, role: this.role })',
    '      ChatMarkdownContentView({ detail: this.message.detail, role: this.role })\n      PhoneReadEvidence({ detail: this.message.detail })\n      PhoneSetupActions({ detail: this.message.detail, messageId: this.messageId, onAction: this.onPhoneSetup })'],
  ["return '上下文';", "return messageId.startsWith('assistant-') ? '回复状态' : '上下文';"],
  ["return '压';", "return messageId.startsWith('assistant-') ? '提' : '压';"],
  ['function chatRoleLabelFor(role:', 'function chatRoleLabelFor(messageId: string, role:'],
  ['function chatAvatarTextFor(role:', 'function chatAvatarTextFor(messageId: string, role:'],
  [/chatRoleLabelFor\(this.role/g, 'chatRoleLabelFor(this.messageId, this.role'],
  ['chatAvatarTextFor(this.role', 'chatAvatarTextFor(this.messageId, this.role']
]);
messageList = replaceChecked(messageList, 'message.kind !== CHAT_MESSAGE_KIND_TASK_TRACE);',
  "message.kind !== CHAT_MESSAGE_KIND_TASK_TRACE || message.id.startsWith('phone-trace-'));");
messageList = replaceChecked(messageList, '  private replayAvailable(): boolean {',
  "  private replayAvailable(): boolean {\n    if (this.detail.voice.provider === 'android-system-tts') { return this.voiceStatus !== 'synthesizing'; }");
messageList = replaceChecked(messageList, '          .opacity(this.synthesizing() ? 0.72 : 1)',
  "          .opacity(this.synthesizing() ? 0.72 : 1)\n          .accessibilityText(this.playing() ? '暂停朗读' : this.synthesizing() ? '取消语音生成' : this.detail.voice.status === 'paused' ? '继续朗读' : '朗读消息')");
messageList = replaceChecked(messageList, '          .enabled(this.replayAvailable())', "          .enabled(this.replayAvailable())\n          .accessibilityText('重播缓存语音')");
messageList = replaceChecked(messageList, "Text('已执行 ' + String(chatToolCallCount(this.role, this.kind, this.detail)) + ' 次工具调用')",
  'Text(this.activitySummary())');
messageList = replaceChecked(messageList,
  '  build() {\n    if (chatToolCallCount(this.role, this.kind, this.detail) > 0) {',
  `  private activitySummary(): string {
    const updates = this.detail.trace.filter((line: string): boolean => line.startsWith('Mika · '));
    if (updates.length > 0) {
      return this.detail.streamingActive ? updates[updates.length - 1] : 'Mika 手机任务过程';
    }
    return '已执行 ' + String(chatToolCallCount(this.role, this.kind, this.detail)) + ' 次工具调用';
  }
  build() {
    if (chatToolCallCount(this.role, this.kind, this.detail) > 0) {`);
overlay('pages/chat/ChatMessageList.ets', applyPatches(messageList, [
  ['app.media.chat_assistant_avatar', 'app.media.clawmate_secretary'],
  ['ClawMate 卡通猫助手', '小C']
]));
overlay('pages/chat/DigitalAvatarView.ets', applyPatches(read('pages/chat/DigitalAvatarView.ets'), [
  ['app.media.chat_assistant_avatar', 'app.media.clawmate_secretary'],
  ['app.media.home_explorer_mascot', 'app.media.clawmate_secretary'],
  ['ClawMate 卡通猫助手', '小C', { all: true, expected: 2 }]
]));
// Use the shared board and calendar sheet with Android's own data sources.
let homePage = applyPatches(read('pages/home/HomePage.ets'), [
  ["import { showMailTodayDialog } from '../../components/MailTodayDialog';",
    "import { HomePersonalSources } from '../../platform/HomePersonalSources';"],
  ['  @Prop active: boolean = false;', "  @Prop @Watch('refreshHomeSources') active: boolean = false;"],
  ['  private sourceOpen: boolean = false;', `  private sourceOpen: boolean = false;
  private secretaryArea: Area | null = null;
  private sources: HomePersonalSources = new HomePersonalSources();
  @State private calendarAvailable: boolean = false;
  @State private mailAvailable: boolean = false;
  @State private calendarItems: HomeRecommendationViewModel[] = [];
  @StorageProp('androidCalendarSourceRevision') @Watch('calendarSourceChanged') calendarRevision: number = 0;

  private boardReminders(): HomeRecommendationViewModel[] {
    return this.sources.reminders(this.profile.recommendations, this.calendarItems);
  }

  private calendarSourceChanged(): void { this.sources.invalidate(); this.refreshHomeSources(); }

  aboutToAppear(): void { this.refreshHomeSources(); }

  private async refreshHomeSources(): Promise<void> {
    if (!this.active) { return; }
    await this.sources.refresh((calendar: boolean, mail: boolean, items: HomeRecommendationViewModel[]): void => {
      if (!this.active) { return; }
      this.calendarAvailable = calendar;
      this.mailAvailable = mail;
      this.calendarItems = items;
    });
  }`],
  ['this.profile.recommendations.filter((item: HomeRecommendationViewModel): boolean => !item.completed).length',
    'this.boardReminders().filter((item: HomeRecommendationViewModel): boolean => !item.completed).length'],
  ['            AiGeneratedBadge({ compact: true })',
    "            if (!note.reminder?.id.startsWith('calendar:android:')) { AiGeneratedBadge({ compact: true }) }"],
  ['homeNoteBoard(this.profile.recommendations,', 'homeNoteBoard(this.boardReminders(),', { all: true, expected: 2 }],
  ['this.profile.recommendations.some(', 'this.boardReminders().some(', { all: true, expected: 2 }],
  ["item.completed && !item.id.startsWith('calendar:') && item.id !== 'mail:overview'", "item.completed && item.id !== 'mail:overview'"],
  ['if (note.reminder) { this.onSetRecommendationCompleted(note.reminder.id, !note.completed); }',
    `if (note.reminder?.id.startsWith('calendar:android:')) {
                  this.calendarItems = this.sources.complete(this.calendarItems, note.reminder.id, !note.completed);
                } else if (note.reminder) { this.onSetRecommendationCompleted(note.reminder.id, !note.completed); }`],
  ['this.profile.mailReminder', 'this.mailAvailable'],
  ['this.profile.calendarEnabled', 'this.calendarAvailable'],
  ["if (await showCalendarWeekDialog(this.getUIContext(), this.profile.recommendations, true,\n          this.profile.calendarError || '', this.onSetRecommendationCompleted)) { this.onOpenCalendarSettings(); }",
    `await this.refreshHomeSources();
        if (await showCalendarWeekDialog(this.getUIContext(), this.calendarItems, true,
          this.sources.calendarError, (id: string, completed: boolean): void => {
            this.calendarItems = this.sources.complete(this.calendarItems, id, completed);
          })) { this.onOpenCalendarSettings(); }`],
  ['} else if (await showMailTodayDialog(this.getUIContext(), this.onMailChanged)) { this.onOpenMailSettings(); }',
    '} else { this.onOpenMailSettings(); }'],
  ["      .onAreaChange((_old: Area, area: Area): void => {", `      .onVisibleAreaChange([0.0], (visible: boolean): void => { if (visible) { this.refreshHomeSources(); } })
      .onAreaChange((_old: Area, area: Area): void => {`]
]);
homePage = applyPatches(homePage, [
  ['  @State private sheetOpen: boolean = false;', `  @State @Watch('reportAndroidSheet') private sheetOpen: boolean = false;
  @StorageProp('androidHomeBackRequested') @Watch('closeAndroidSheet') private androidBack: number = 0;
  private reportAndroidSheet(): void { AppStorage.setOrCreate('androidHomeOverlayOpen', this.sheetOpen); }
  private closeAndroidSheet(): void { if (this.active) { this.sheetOpen = false; } }`],
  ["    this.bubble = '';\n  }", "    this.sheetOpen = false;\n    this.bubble = '';\n  }"],
  ["    this.speak('收到，交给' + secretaryRouteLabel(route) + '办理。');", "    this.speak('正在处理交办请求…');"]
]);
// Use an in-app gesture so no note payload leaves the app.
homePage = applyPatches(homePage, [
  [/  private drop\(event: DragEvent\): void \{[^]*?\n  \}/, `  private dragTarget(event: GestureEvent): boolean {
    const finger = event.fingerList[0];
    const target = this.secretaryArea;
    if (!finger || target === null) { return false; }
    const x = target.globalPosition.x;
    const y = target.globalPosition.y;
    if (x === undefined || y === undefined) { return false; }
    const left = parseFloat(x.toString());
    const top = parseFloat(y.toString());
    return finger.globalX >= left && finger.globalX <= left + parseFloat(target.width.toString()) &&
      finger.globalY >= top && finger.globalY <= top + parseFloat(target.height.toString());
  }

  private drop(): void {
    const note = this.lifted;
    const accepted = this.overSecretary;
    this.endDrag();
    if (!accepted || !note) { return; }
    const current = this.board().find((item: HomeNote): boolean => item.key === note.key);
    if (current && current.canDelegate && !current.completed) { this.accept(current); }
  }`],
  [/\n      \.allowDrop\(\['general.plain-text'\]\)[^]*?\.onDrop\(\(event: DragEvent\): void => \{ this.drop\(event\); \}\)/,
    "\n      .onAreaChange((_old: Area, area: Area): void => { this.secretaryArea = area; })"],
  ['                onRelease: (): void => { this.endDrag(); },', `                onMove: (event: GestureEvent): void => { this.overSecretary = this.dragTarget(event); },
                onFinishDrag: (): void => { this.drop(); },
                onRelease: (): void => { this.endDrag(); },`]
]);
overlay('pages/home/HomePage.ets', homePage);
overlay('pages/home/SecretaryNoteCard.ets', applyPatches(read('pages/home/SecretaryNoteCard.ets'), [
  ["import { unifiedDataChannel } from '@kit.ArkData';\n", ''],
  ['  onRelease: () => void = (): void => {};',
    '  onMove: (event: GestureEvent) => void = (_event: GestureEvent): void => {};\n  onFinishDrag: () => void = (): void => {};\n  onRelease: () => void = (): void => {};'],
  [/  private lift\(event: DragEvent\): DragItemInfo \{[^]*?\n  \}\n\n/, ''],
  [/        \.width\('100%'\).height\('100%'\).draggable\(true\)[^]*?\.onDragEnd\(\(\): void => \{ this.onRelease\(\); \}\)/,
    `        .width('100%').height('100%')
        .priorityGesture(GestureGroup(GestureMode.Sequence,
          LongPressGesture().onAction((): void => { this.onLift(); }),
          PanGesture().onActionUpdate((event: GestureEvent): void => { this.onMove(event); })
            .onActionEnd((): void => { this.onFinishDrag(); })
        ).onCancel((): void => { this.onRelease(); }))`]
]));
// The existing Android Codex handoff handles target confirmation and optional local excerpts.
const homeContext = read('datamanager/HomeCodexContext.ets');
overlay('datamanager/HomeCodexContext.ets', homeContext.slice(homeContext.indexOf('export interface HomeCodexEvidence'),
  homeContext.indexOf('export function homeCodexImageLabel')));
overlay('pages/home/HomeSecretary.ets', applyPatches(read('pages/home/HomeSecretary.ets'), [
  ["'千问'", "'云端聊天'"],
  ["!r.id.startsWith('calendar:') && r.id !== 'mail:overview'", "r.id !== 'mail:overview'"]
]));
overlay('components/HomeTaskExecutionSheet.ets', replaceChecked(read('components/HomeTaskExecutionSheet.ets'),
  "'在手机上的千问新对话中发送需求，需已安装并登录千问。'", "'开启新会话，将需求发送到你已配置的云端模型。'"));
let debug = applyPatches(read('utils/DebugSettings.ets'), [
  ["import native from 'libentry.so';\n", ''],
  [/^.*native\.(initLogFile|setDebugLogging).*\n/gm, '']
]);
overlay('utils/DebugSettings.ets', debug);
let settings = applyPatches(read('pages/settings/SettingsCenterPage.ets'), [
  ["import { AppTheme }", "import { InstalledModels } from '../../platform/InstalledModels';\nimport { AppTheme }"],
  ["SettingsNavigationRow({ title: '手机 HDC',", "SettingsNavigationRow({ title: '手机控制',"],
  ...['Planner', 'Decider'].flatMap(role => [
    [new RegExp(`DEFAULT_ENDPOINT_CONFIG\\.cloud${role}BaseUrl(?=[,)])`, 'g'), `InstalledModels.defaultBaseUrl('${role}')`],
    [`defaultValue: DEFAULT_ENDPOINT_CONFIG.cloud${role}ApiKey,`,
      `defaultValue: InstalledModels.key('${role}', this.cloud${role}BaseUrl),`],
    [`this.cloud${role}BaseUrl = value;`, `this.cloud${role}BaseUrl = value.trim() ? value : InstalledModels.defaultBaseUrl('${role}');`],
    [`this.cloud${role}BaseUrl = next.${role.toLowerCase()}BaseUrl;`,
      `this.cloud${role}BaseUrl = next.${role.toLowerCase()}BaseUrl.trim() ? next.${role.toLowerCase()}BaseUrl : InstalledModels.defaultBaseUrl('${role}');`]
  ]),
  ['  @Builder UnifiedCloudModelGroup() {', `  private usesSeparateCloudSettings(): boolean {
    const defaults = defaultChatCloudConfig();
    defaults.plannerBaseUrl = InstalledModels.defaultBaseUrl('Planner');
    defaults.deciderBaseUrl = InstalledModels.defaultBaseUrl('Decider');
    return cloudSettingsUseSeparateValues(this.storedCloudSettings(), defaults);
  }

  @Builder UnifiedCloudModelGroup() {`],
  ['if (cloudSettingsUseSeparateValues(this.storedCloudSettings(), defaultChatCloudConfig()))', 'if (this.usesSeparateCloudSettings())'],
  ['        this.DebugSwitch()', `        this.DebugSwitch()
        SettingsListDivider()
        FloatingNotesSwitch()`],
  ["        this.WechatAutoSummaryInput('默认时间范围（天）',", `        CollectionFormInput({ label: '电脑采集桥地址', value: this.hdcServerIp, placeholder: '电脑控制时填写 HTTPS 服务地址',
          onChangeValue: (value: string): void => { this.hdcServerIp = value; SettingsStore.scheduleSave(); } })
        this.WechatAutoSummaryInput('默认时间范围（天）',`],
  ['import { FrameCallback, promptAction, router }', "import { FloatingNotesSwitch } from '../../components/FloatingNotesSwitch';\nimport { promptAction, router }"],
  [/class SettingsScrollFrame extends FrameCallback \{[^]*?\n\}\n\n/, ''],
  [/this.getUIContext\(\).postFrameCallback\(new SettingsScrollFrame\(\(\): void => \{([^]*?)\n    \}\)\);/,
    'setTimeout((): void => {$1\n    }, 32);'],
  [/^import .*?(?:StartupSourceSync|CalendarMemoryPanel|MailSettingsPanel).*;\n/gm, ''],
  ["import { HuaweiPrivacyAccess } from '../../utils/HuaweiPrivacyAccess';", "import { AndroidPrivacyPolicy } from '../../platform/AndroidPrivacyPolicy';"],
  ['HuaweiPrivacyAccess.openPolicy(this.getUIContext());', 'AndroidPrivacyPolicy.open();'],
  ["import { PRIVACY_STATE_KEY } from '../../utils/PrivacyConsent';\n", ''],
  ["  @StorageProp(PRIVACY_STATE_KEY) privacyConsentState: string = 'unselected';\n", ''],
  [/^import \{ PERSONAL_MEMORY_A2A_STATE_KEY, PersonalMemoryAccess \}[^\n]*\n/m, ''],
  [/^  @StorageLink\(PERSONAL_MEMORY_A2A_STATE_KEY\)[^\n]*\n/m, ''],
  [/^    PersonalMemoryAccess\.isEnabled\([^]*?\n    \}\);\n/m, ''],
  [/      SettingsGroupCard\(\{\n        title: '小艺读取个人记忆',[^]*?\n      \}\)/,
    `      SettingsGroupCard({
        title: '云端处理授权',
        contentBuilder: () => {
          CollectionFormAction({ label: '管理云端处理授权',
            onAction: (): void => { AndroidPrivacyPolicy.reviewConsent(this.getUIContext()); } })
        }
      })`],
  [/  @Builder XiaoyiPersonalMemoryGroup\(\) \{[^]*?(?=  @Builder PrivacyDeclarationEntry)/, ''],
  ["import { HUAWEI_ACCOUNT_SESSION_KEY } from '../../utils/AiServiceAccess';\n", ''],
  ['  @StorageLink(HUAWEI_ACCOUNT_SESSION_KEY) private huaweiAccountSessionActive: boolean = false;\n', ''],
  [/^  .*STARTUP_SOURCE_SYNC_ENABLED_KEY.*\n/gm, ''],
  [/^    this.startupSyncEnabled = new StartupSourceSync.*\n/gm, ''],
  ["import { AppTheme }", "import { PersonalSourceEntry } from '../../components/PersonalSourceEntry';\nimport { SettingsStore } from '../../platform/SettingsStore';\nimport { AppTheme }"],
  ["import { HuaweiAccountCard } from './HuaweiAccountCard';\n", ''],
  ['      HuaweiAccountCard({ sessionActive: $huaweiAccountSessionActive })\n', ''],
  [/    CollectionSourceRow\(\{ title: '日历分析'[^]*?SettingsSectionId.MailAnalysis\); \} \}\)/,
    "    PersonalSourceEntry({ kind: 'calendar', target: 'pages/settings/CalendarSourcesPage' })\n    CollectionFormDivider()\n    PersonalSourceEntry({ kind: 'mail', target: 'pages/settings/MailSourcesPage' })"],
  [/  private changeStartupSyncEnabled\([^]*?(?=  @Builder DataCollectionSection)/, ''],
  [/      CollectionFormGroup\(\{ title: '同步', footer: [^]*?this.StartupSyncSettings\(\); \} \}\)\n/, ''],
  [/      if \(this.selectedSectionId === SettingsSectionId.CalendarAnalysis\) \{[^]*?else if \(this.selectedSectionId === SettingsSectionId.WechatCollection\)/,
    '      if (this.selectedSectionId === SettingsSectionId.WechatCollection)'],
  [/^  @StorageLink\('avatar[^\n]+\n/gm, '', { expected: 5 }],
  [/    this\.avatarImageApiKey = restoreMaskedSensitiveSettingDefault\(this\.avatarImageApiKey,\n      DEFAULT_ENDPOINT_CONFIG\.avatarImageApiKey\);\n/, ''],
  [/  @Builder AvatarImageServiceGroup\(\) \{[^]*?\n  \}\n\n/, ''],
  [/      SettingsGroupCard\(\{\n        title: '数字分身图片服务',[^]*?\n      \}\)\n/, ''],
  ["    CollectionSourceRow({ title: '文字识别'", `    CollectionSourceRow({ title: '界面采集与规划', icon: $r('app.media.settings_automation'),
      onOpen: (): void => { router.pushUrl({ url: 'pages/task/GuiPlanPage' }); } })
    CollectionFormDivider()
    CollectionSourceRow({ title: '聊天长期记忆与本机索引', icon: $r('app.media.settings_storage'),
      onOpen: (): void => { router.pushUrl({ url: 'pages/settings/MemorySyncPage' }); } })
    CollectionFormDivider()
    CollectionSourceRow({ title: '文字识别'`],
  ['  @Builder ContextCompressionGroup() {', "  @Builder ContextCompressionGroup() {\n    Text('达到估算阈值时自动摘要较早历史。完整历史保留在本机。').fontSize(12).fontColor($r('app.color.ui_text_secondary')).width('100%')"],
  ['      this.SectionTitle(SettingsSectionId.TaskAutomation)', `      this.SectionTitle(SettingsSectionId.TaskAutomation)
      Column() {
        SettingsNavigationRow({ title: 'Mika 最近运行', icon: $r('app.media.settings_automation'),
          onOpen: (): void => { router.pushUrl({ url: 'pages/LogView' }); } })
      }.width('100%').backgroundColor($r('app.color.ui_surface')).borderRadius(22).clip(true)`],
  ['    this.cloudApiKey = next.apiKey', '    SettingsStore.scheduleSave();\n    this.cloudApiKey = next.apiKey']
]);
settings = localModelSettings(settings);
overlay('pages/settings/SettingsCenterPage.ets', settings);
overlay('pages/settings/SettingsCenterTypes.ets', replaceChecked(read('pages/settings/SettingsCenterTypes.ets'),
  "export { DownloadedModelItem } from '../../utils/LocalModelRecommendation';\n", ''));
// Public defaults contain no environment service endpoints, credentials or tokens.
const endpointNames = new Set([...settings.matchAll(/DEFAULT_ENDPOINT_CONFIG\.(\w+)/g)].map(match => match[1]));
overlay('config/DefaultEndpointConfig.ets',
  'interface AndroidEndpointDefaults {\n' + [...endpointNames].sort().map(name =>
    `  ${name}: ${name === 'voiceTtsStreamingEnabled' ? 'boolean' : 'string'};`).join('\n') + '\n}\n' +
  'export const DEFAULT_ENDPOINT_CONFIG: AndroidEndpointDefaults = {\n' + [...endpointNames].sort().map(name =>
    `  ${name}: ${name === 'voiceTtsStreamingEnabled' ? 'false' : "''"},`).join('\n') + '\n};\n' +
  "export function configuredEndpointValueOrDefault(value: string, fallback: string = ''): string { return value.trim() || fallback; }\n" +
  "export function configuredEndpointSecretOrDefault(value: string, fallback: string = ''): string { return value.trim() || fallback; }\n");
const stringKeys = new Set([...settings.matchAll(/@StorageLink\('([^']+)'\)/g)].map(match => match[1]));
['firstLaunchOnboardingVersion', 'androidTaskControlMode', 'threadNumInput', 'desktopCompanionDownloadUrl', 'secretaryCodexComputer', 'secretaryCodexWorkspace',
  'androidCalendarCompletedIds'].forEach(key => stringKeys.add(key));
const booleanKeys = ['androidCollectedResultsReady', 'androidCloudAccessGranted', 'appDarkMode', 'autoConfirm', 'cloudAutoConfirm'];
stringKeys.delete('voiceTtsStreamingEnabled');
booleanKeys.push('voiceTtsStreamingEnabled');
overlay('platform/SettingsKeys.ets',
  'export const SETTINGS_STRING_KEYS: string[] = ' + JSON.stringify([...stringKeys].sort()) + ';\n' +
  'export const SETTINGS_BOOLEAN_KEYS: string[] = ' + JSON.stringify(booleanKeys) + ';\n');
const galleryConstants = [...new Set([...settings.matchAll(/\b(?:DEFAULT_GALLERY_\w+|GALLERY_\w+_DEFAULT_SNAPSHOT)\b/g)].map(match => match[0]))];
overlay('utils/gallery/GallerySettingsDefaults.ets', galleryConstants.sort().map(name => {
  let value = name.endsWith('_SNAPSHOT') ? name.toLowerCase() : /CONCURRENCY$/.test(name) ? '1' :
    name === 'DEFAULT_GALLERY_IMAGE_SCALE' ? '1' : /(?:SKIP_OCR|USE_OCR_KEYWORD_FILTER|PARALLEL_FIELD_REQUESTS)$/.test(name) ? 'false' : '';
  return `export const ${name}: string = ${JSON.stringify(value)};`;
}).join('\n') + '\nexport function registerGallerySettingsDefaults(): void {}\n' +
  "export function galleryApiUsesLegacyDefaults(url: string, model: string): boolean { return url.length === 0 && model.length === 0; }\n");
let controls = read('pages/settings/SettingsCenterControls.ets');
controls = "import { SettingsStore } from '../../platform/SettingsStore';\n" + replaceChecked(controls, 'this.onValueChange(value);', 'this.onValueChange(value); SettingsStore.scheduleSave();', { all: true });
controls = replaceChecked(controls, 'this.getUIContext().getFocusController().requestFocus(', 'focusControl.requestFocus(');
controls = replaceChecked(controls, '  private previewText(): string {',
  "  private previewText(): string {\n    if (this.value.trim().length === 0 && this.defaultValue.trim().length === 0) { return this.defaultPreviewText === '默认' ? '未配置' : this.defaultPreviewText; }");
overlay('pages/settings/SettingsCenterControls.ets', controls);
overlay('pages/codex/CodexChatTargetPicker.ets', applyPatches(read('pages/codex/CodexChatTargetPicker.ets'), [
  [/^import /, "import { SettingsStore } from '../../platform/SettingsStore';\nimport "],
  [/^PersistentStorage.persistProp\(SECRETARY_\w+, ''\);\n/gm, ''],
  ['  AppStorage.setOrCreate(SECRETARY_WORKSPACE, workspaceId);', '  AppStorage.setOrCreate(SECRETARY_WORKSPACE, workspaceId);\n  SettingsStore.scheduleSave();'],
  ["  let selected: number | null = saved.findIndex((item: CodexSavedConnection): boolean => item.id === preferred);",
    "  let selected: number | null = secretary ? saved.findIndex((item: CodexSavedConnection): boolean => item.id === preferred) : -1;"]
]));
overlay('pages/chat/ChatSessionDrawer.ets', replaceChecked(read('pages/chat/ChatSessionDrawer.ets'), '选择会话后由上层恢复上下文', '选择历史会话继续聊天'));
let privacy = read('components/PrivacyConsentDialog.ets');
let start = privacy.indexOf('export const PRIVACY_DECLARATION: string =');
let end = privacy.indexOf('// Native ArkUI alert dialog', start);
if (start < 0 || end < 0) throw new Error('Privacy declaration boundary changed');
privacy = privacy.slice(0, start) + 'export const PRIVACY_DECLARATION: string = ' + JSON.stringify(
  '聊天、配置和索引保存在此应用的本地存储。云端处理默认开启。使用云端功能时，相关输入和上下文会发送至所选模型服务。体验版内置的鸿蒙 Planner 和 Decider 使用 HTTP 明文传输请求内容和服务凭据。可在“我的 → 模型与智能体”改用 HTTPS 服务。\n\n' +
  '服务提供方的数据保留规则由该服务决定，本应用无法保证其删除或不留存。不要向不信任的服务发送隐私信息。\n\n' +
  '拒绝后仍可浏览和编辑本地内容。可在“我的 → 个人与隐私 → 管理云端处理授权”撤回授权。应用将停止新的云端请求，并尝试取消进行中的请求。已发送的数据无法收回。相册和麦克风权限会在使用对应功能时另行申请。\n\n') +
  " + '声明版本：' + PRIVACY_VERSION;\n\n" + privacy.slice(end);
overlay('components/PrivacyConsentDialog.ets', privacy);
overlay('components/AiLoginGuard.ets', replaceChecked(read('components/AiLoginGuard.ets'), "title: '请先登录'", "title: '请先授权云服务'"));
overlay('utils/PrivacyConsent.ets', applyPatches(read('utils/PrivacyConsent.ets'), [
  ["export const PRIVACY_VERSION: string = '2026-09-30-v2';", "export const PRIVACY_VERSION: string = '2026-10-26-android-v1';"],
  ['// Fail closed until the local preference has been loaded. Never infer consent from usage.',
    '// Load the saved choice before applying the Android default.'],
  ["return version === PRIVACY_VERSION ? normalizePrivacyChoice(choice) : 'unselected';",
    "return choice === 'rejected' || version === PRIVACY_VERSION ? normalizePrivacyChoice(choice) : 'unselected';"],
  ["PrivacyConsent.store !== null && !PrivacyConsent.saving && PrivacyConsent.choice === 'accepted'",
    "PrivacyConsent.store !== null && !PrivacyConsent.saving && PrivacyConsent.choice !== 'rejected'"]
]));
// Kotlin preserves Android content grants; the SDK picker converts them to _data file paths.
overlay('utils/gallery/GalleryPhotoPicker.ets', fs.readFileSync(path.join(here, 'adapters/utils/gallery/GalleryPhotoPicker.ets'), 'utf8'));
let collectionSources = applyPatches(read('pages/collection/CollectionPage.ets'), [
  ['  onStopWechatAutoSummary: () => void', '  onOpenWechatSummary: () => void = (): void => {};\n  onStopWechatAutoSummary: () => void'],
  ['        this.WechatCaptureContent()', "        this.WechatCaptureContent()\n        CollectionFormDivider()\n        CollectionFormAction({ label: '查看最近采集摘要', onAction: this.onOpenWechatSummary })"],
  ["import { FrostedPage }", "import { PersonalSourceEntry } from '../../components/PersonalSourceEntry';\nimport { FrostedPage }"],
  ['  onOpenDataCollectionSettings: () => void = () => {};',
    '  onOpenDataCollectionSettings: () => void = () => {};\n  onOpenMeeting: () => void = () => {};'],
  ["route: string) {\n    Button", "open: () => void) {\n    Button"],
  [".onClick((): void => { router.pushUrl({ url: route }); })", '.onClick(open)'],
  ["'#28618A', 'pages/gallery/GalleryPage')", "'#28618A', (): void => { router.pushUrl({ url: 'pages/gallery/GalleryPage' }); })"],
  ["this.AnalysisShortcut('录音分析', $r('app.media.source_recording_white'), '#D96B56', '#AC425F', 'pages/recording/RecordingPage')",
    "this.AnalysisShortcut('录音分析', $r('app.media.source_recording_white'), '#D96B56', '#AC425F', this.onOpenMeeting)"],
  [/        CollectionSourceRow\(\{ title: '日历分析'[^]*?this.onOpenMailAnalysis\(\); \} \}\)/,
    "        PersonalSourceEntry({ kind: 'calendar', target: 'pages/settings/CalendarSourcesPage' })\n        CollectionFormDivider()\n        PersonalSourceEntry({ kind: 'mail', target: 'pages/settings/MailSourcesPage' })"]
]);
collectionSources = applyPatches(collectionSources, [
  ["import { PersonalInfoSection }", "import { CollectionGroupSelection } from './CollectionGroupSelection';\nimport { PersonalInfoSection }"],
  ['  @State private groupPageIndex:', '  @State private byCaptureDate: boolean = false;\n  @State private groupPageIndex:'],
  ['  @Builder RecordsSection()', `  @Builder GroupMode(label: string, byDate: boolean) {
    Button(label).height(36).fontSize(14).padding({ left: 12, right: 12 })
      .backgroundColor(byDate === this.byCaptureDate ? $r('app.color.ui_soft_purple') : Color.Transparent)
      .fontColor(byDate === this.byCaptureDate ? $r('app.color.ui_accent_purple') : $r('app.color.ui_text_secondary'))
      .accessibilityText(label + (byDate === this.byCaptureDate ? '，已选中' : ''))
      .onClick((): void => { this.byCaptureDate = byDate; this.groupPageIndex = 0; })
  }

  @Builder RecordsSection()`],
  ["        Text('从记录中整理').fontSize(14).fontWeight(FontWeight.Medium)\n          .fontColor($r('app.color.ui_text_secondary')).layoutWeight(1)", `        if (this.currentView().dateGroups !== undefined) {
          this.GroupMode('按话题', false)
          this.GroupMode('按日期', true)
          Blank()
        } else {
          Text('从记录中整理').fontSize(14).fontWeight(FontWeight.Medium)
            .fontColor($r('app.color.ui_text_secondary')).layoutWeight(1)
        }`],
  ["        router.pushUrl({ url: 'pages/collection/CollectionGroupDetailPage'", `        const selected = this.domainGroups().find(item => item.id === group.id);
        if (selected) { CollectionGroupSelection.prepare(this.collectionModule, selected); }
        router.pushUrl({ url: 'pages/collection/CollectionGroupDetailPage'`],
  ['  onOpenMeeting: () => void = () => {};', '  onOpenMeeting: () => void = () => {};\n  onOpenLocalCaptures: () => void = () => {};'],
  ["'#AC425F', this.onOpenMeeting)", "'#AC425F', this.onOpenMeeting)\n      Divider().vertical(true).height(26).strokeWidth(0.5).color($r('app.color.ui_border'))\n      this.AnalysisShortcut('本机采集', $r('app.media.settings_collection'), '#5266AE', '#4658A0', this.onOpenLocalCaptures)"]
]);
collectionSources = applyPatches(collectionSources, [
  ["import { PersonalSourceEntry }", "import { FloatingArchive } from '../../platform/FloatingArchive';\nimport { PersonalSourceEntry }"],
  ['  @Prop viewModels:', '  @Prop floatingGroups: CollectionGroupViewModel[] = [];\n  @Prop viewModels:'],
  ['  private groupCount(): number {', `  private domainGroups(): CollectionGroupViewModel[] {
    const dates = this.currentView().dateGroups;
    if (this.byCaptureDate && dates !== undefined) { return dates; }
    return this.floatingGroups.filter((group: CollectionGroupViewModel): boolean =>
      group.domain === String(this.collectionModule)).concat(this.currentView().groups);
  }

  private groupCount(): number {`],
  ['return this.currentView().groups.length;', 'return this.domainGroups().length;'],
  ["this.currentView().countLabel + '记录 · '", "this.domainRecordCount() + ' 条记录 · '"],
  ['  private setGroupPage(index: number): void {', `  private domainRecordCount(): number {
    let count = parseInt(this.currentView().countLabel, 10) || 0;
    for (let group of this.floatingGroups) {
      if (group.domain === String(this.collectionModule)) { count += group.eventCount; }
    }
    return count;
  }

  private setGroupPage(index: number): void {`],
  ['return this.currentView().groups.slice(', 'return this.domainGroups().slice('],
  ['        const params: CollectionGroupRouteParams', `        if (group.id.startsWith('floating:')) { FloatingArchive.open(this.collectionModule, group.id.slice(9)); return; }
        const params: CollectionGroupRouteParams`]
]);
overlay('pages/collection/CollectionPage.ets', collectionSources);
overlay('components/CollectionFormControls.ets', applyPatches(read('components/CollectionFormControls.ets'), [
  ['  @Prop syncing: boolean = false;', "  @Prop syncing: boolean = false;\n  @Prop syncLabel: string = '';"],
  ["Button(this.syncing ? '同步中' : '同步')", "Button(this.syncLabel || (this.syncing ? '同步中' : '同步'))"],
  ["this.title + (this.syncing ? '同步中' : '同步')",
    "this.title + (this.syncLabel || (this.syncing ? '同步中' : '同步'))"]
]));
let gallery = read('pages/gallery/GalleryPage.ets');
gallery = buildAndroidGallerySource(gallery);
gallery = replaceChecked(gallery, 'import { abilityAccessCtrl, common, Permissions }', 'import { common }');
gallery = replaceChecked(gallery, /  private async ensureMediaLocationPermission\([^]*?\n  \}/,
  '  private async ensureMediaLocationPermission(ctx: common.UIAbilityContext): Promise<boolean> {\n' +
  '    return false; // No broad Android library/location permission is requested.\n  }');
gallery = replaceChecked(gallery, '  onPageHide(): void {',
  '  onBackPress(): boolean {\n' +
  '    if (this.hdcSheetOpen) { this.hdcSheetOpen = false; return true; }\n' +
  '    if (this.settingsOpen) { this.settingsOpen = false; return true; }\n' +
  "    if (this.selectedDetailId.length > 0) { this.closeResultDetail(); return true; }\n" +
  '    router.back(); return true;\n  }\n  onPageHide(): void {');
overlay('pages/gallery/GalleryPage.ets', gallery);
let galleryStorage = read('utils/gallery/GalleryStorage.ets');
galleryStorage = replaceChecked(galleryStorage, "import fs from '@ohos.file.fs';", "import fs from '@ohos.file.fs';\nimport { GalleryScanCheckpoint } from '../../platform/GalleryScanCheckpoint';");
galleryStorage = replaceChecked(galleryStorage, /  static loadScanSession\(filesDir: string\): GalleryScanSession \| null \{[^]*?\n  \}/,
  '  static loadScanSession(filesDir: string): GalleryScanSession | null {\n    GalleryStorage.ensureWorkspace(filesDir);\n    return GalleryScanCheckpoint.read(GalleryStorage.scanSessionPath(filesDir), filesDir);\n  }');
galleryStorage = replaceChecked(galleryStorage, '    GalleryStorage.writeText(GalleryStorage.scanSessionPath(filesDir), ArkJSON.stringify(session, null, 2));',
  '    GalleryScanCheckpoint.write(GalleryStorage.scanSessionPath(filesDir), session, filesDir);');
overlay('utils/gallery/GalleryStorage.ets', galleryStorage);
for (const route of ['pages/collection/CollectionGroupDetailPage', 'pages/collection/PeopleInfoPage', 'pages/task/WorkflowFileViewer']) {
  let page = read(route + '.ets');
  page = replaceChecked(page, /struct (\w+) \{/, 'struct $1 {\n  onBackPress(): boolean { router.back(); return true; }');
  if (route === 'pages/task/WorkflowFileViewer') {
    page = replaceChecked(page, '  private containsAiGeneratedContent(): boolean {',
      '  private containsAiGeneratedContent(): boolean {\n    if (/"source_kind"\\s*:\\s*"android_workflow"/.test(this.fileText)) { return false; }');
  }
  overlay(route + '.ets', page);
}
overlay('utils/gallery/GalleryImageStore.ets', applyPatches(read('utils/gallery/GalleryImageStore.ets'), [
  ['fileIo as fs, fileUri', 'fileIo as fs'],
  ['fileUri.getUriFromPath(path)', "'file://' + path.split('/').map((part: string): string => encodeURIComponent(part)).join('/')"]
]));
// Data-pipeline requests must use the saved model and reject cancelled results
// before validators/checkpoints or later stages can commit them.
// Android receipts retain ordered step arrays for the task viewer. The evidence reader expects step IDs.
overlay('datamanager/WorkflowRunEvidence.ets', applyPatches(read('datamanager/WorkflowRunEvidence.ets'), [
  ["  if (!payload || !payload['steps']", `  if (payload && Array.isArray(payload['steps'])) {
    let steps: Record<string, JsonMap> = {};
    for (let row of payload['steps'] as JsonMap[]) {
      if (row && typeof row['id'] === 'string') { steps[row['id'] as string] = row; }
    }
    payload['steps'] = steps;
  }
  if (!payload || !payload['steps']`]
]));
overlay('datamanager/DataManagerPaths.ets', applyPatches(read('datamanager/DataManagerPaths.ets'), [
  [/^const AVATAR_\w+.*;\n/gm, '', { expected: 3 }],
  [/^  readonly avatar\w+: string;\n/gm, '', { expected: 3 }],
  [/^    this\.avatar\w+ = .*;\n/gm, '', { expected: 3 }],
  [/^      this\.avatar\w+,\n/gm, '', { expected: 3 }]
]));
overlay('datamanager/DataManagerTypes.ets', applyPatches(read('datamanager/DataManagerTypes.ets'), [
  ["import { AvatarHomeViewModel } from './avatar/AvatarTypes';\n", ''],
  ['HomeProfileViewModel extends AvatarHomeViewModel', 'HomeProfileViewModel'],
  ['export interface DataManagerModelConfig {', 'export interface DataManagerModelConfig {\n  ensureActive?: () => void;\n  checkpoint?: () => Promise<void>;']
]));
overlay('utils/gallery/GalleryMemorySync.ets', applyPatches(read('utils/gallery/GalleryMemorySync.ets'), [
  ['  static hasNewValidResultsSince(', `  static analysedDetails(filesDir: string): CollectionGalleryDetailViewModel[] {
    return GalleryMemorySync.loadValidResults(filesDir, new DataManagerStorage()).valid
      .map((item: GalleryAnalysisResult): CollectionGalleryDetailViewModel => GalleryMemorySync.detailViewModel(item));
  }
  static hasNewValidResultsSince(`]
]));
overlay('datamanager/DataManagerFacade.ets', applyPatches(read('datamanager/DataManagerFacade.ets'), [
  ["import { AvatarService } from './avatar/AvatarService';\n", ''],
  [/import \{\n  AvatarGenerateRequest,[^]*?\} from '\.\/avatar\/AvatarTypes';\n/, ''],
  [/function createHomeProfileAvatarDefaults\(\): AvatarHomeViewModel \{[^]*?\n\}\n\n/, ''],
  [/^  let avatar = createHomeProfileAvatarDefaults\(\);\n/m, ''],
  [/^ +avatar\w+: avatar\.\w+,\n/gm, '', { expected: 16 }],
  [/^  private avatarService: AvatarService;\n/m, ''],
  [/^    this\.avatarService\..*;\n/m, ''],
  [/^    this\.avatarService = new AvatarService\(this\.paths, this\.storage\);\n/m, ''],
  [/^ +let avatar = this\.avatarService\..*;\n/gm, '', { expected: 2 }],
  [/^      empty\.avatar\w+ = avatar\.\w+;\n/gm, '', { expected: 2 }],
  [/  buildAvatarGenerateRequest\([^]*?  listAvatarVersions\(\): AvatarVersionViewModel\[\] \{[^]*?\n  \}\n\n/, ''],
  [/  private profileCompleteness\(profile: ProfileState\): number \{[^]*?\n  \}\n\n/, ''],
  ["import { DataManagerPaths }", "import { captureDayGroups } from './CaptureDayGroups';\nimport { DataManagerPaths }"],
  ["    let document = this.collectionGroupingService.loadGroupsDocument(tabIndex);\n    for (let group", `    if (targetGroupId.startsWith('capture-day/')) {
      const spec = collectionTabSpecByIndex(tabIndex);
      const events = this.indexService.query(spec.query, false).events;
      return captureDayGroups(events, [], (event: IndexedEvent): CollectionEventViewModel => this.collectionEventView(event), targetGroupId)[0] || null;
    }
    let document = this.collectionGroupingService.loadGroupsDocument(tabIndex);
    for (let group`],
  ["      countLabel: `${totalEvents} 条`,", "      countLabel: `${totalEvents} 条`,\n      dateGroups: spec.tabId === 'chat' ? captureDayGroups(events, groups, (event: IndexedEvent): CollectionEventViewModel => this.collectionEventView(event)) : undefined,"],
  ['let summary = normalizeFreeText(event.summary || event.normalized_fact);',
    'let summary = event.wechat_card?.title || normalizeFreeText(event.summary || event.normalized_fact);'],
  ["import { DataManagerPaths }", "import { compatibleDailyLogText } from './DailyLogReferenceCompatibility';\nimport { DataManagerPaths }"],
  ["let content = this.storage.readText(path, '');", "let content = this.readDailyLog(path);", { all: true, expected: 3 }],
  ['  hasDailyLogData(): boolean {', `  private readDailyLog(path: string): string {
    let text = this.storage.readText(path, '\\u0000');
    if (text === '\\u0000') { throw new Error('读取采集日志失败，请重试同步'); }
    return compatibleDailyLogText(text, path, this.paths, this.storage);
  }
  hasDailyLogData(): boolean {`],
  ['if (this.canSkipRefresh(previousSnapshot, currentSnapshot)) {',
    'if (this.canSkipRefresh(previousSnapshot, currentSnapshot) && this.indexService.hasCompletePublishedIndex(modelConfig)) {\n      await this.indexService.refreshDueProfileRollups(this.indexService.completion(), modelConfig, progress);'],
  ['heuristicCollectionGroups }', 'heuristicCollectionGroups, readableCollectionGroupTitle }'],
  ['title: group.title,', 'title: readableCollectionGroupTitle(group, eventMap),'],
  ['HomeRecommendationBuildResult, HomeRecommendationService }', 'HomeRecommendationBuildResult, HomeRecommendationService, homeRecommendationSection }'],
  ['let recommendation: HomeRecommendationViewModel = {', 'let recommendation: HomeRecommendationViewModel = {\n        section: homeRecommendationSection(item, eventMap),'],
  ["updatedLabel: '暂无画像',", "secretaryNote: '',\n    updatedLabel: '暂无画像',"],
  ['updatedLabel: this.lastSyncLabel([]),', 'secretaryNote: collectionProfileNote(profile),\n      updatedLabel: this.lastSyncLabel([]),'],
  ['groupingModelConfig?: DataManagerModelConfig): Promise<RefreshSummary>', 'groupingModelConfig?: DataManagerModelConfig, collectionOnly: boolean = false): Promise<RefreshSummary>'],
  [/    GalleryMemorySync\.sync\(this\.paths\.filesDir\);\n    let chatSummary = [^]*?\.factCount\} 条相关信息` : '';/,
    `    let chatMessage = '';
    if (!collectionOnly) {
      await modelConfig.checkpoint?.();
      GalleryMemorySync.sync(this.paths.filesDir);
      await modelConfig.checkpoint?.();
      let chatSummary = await new ChatMemorySync(this.paths, this.storage, this.modelClient).sync(modelConfig, progress);
      if (chatSummary.processedParts > 0) { chatMessage = '已检查近 7 天未处理聊天，提取 ' + chatSummary.factCount + ' 条相关信息'; }
    }`],
  // Gate both index-recovery paths and the final snapshot, including collection-only/local runs.
  ...[
    [/^( +)(let currentSnapshot = this\.buildDailyLogSnapshot\(\);)/gm, 1],
    [/^( +)(await this\.indexService\.refreshDueProfileRollups\()/gm, 1],
    [/^( +)(let consolidation = await this\.consolidationService\.consolidateAll\()/gm, 1],
    [/^( +)(let index = await this\.indexService\.build\()/gm, 2],
    [/^( +)(let (?:groups|collectionGroups) = await this\.collectionGroupingService\.buildAll\()/gm, 3],
    [/^( +)(let recommendations(?:: HomeRecommendationBuildResult)? = await this\.homeRecommendationService\.build\()/gm, 3],
    [/^( +)(this\.writeDailyLogSnapshot\(currentSnapshot\);)/gm, 3]
  ].map(([phase, expected]) => [phase, '$1await modelConfig.checkpoint?.();\n$1$2', { expected }]),
  [/^import /, "import { collectionProfileNote } from './CollectionProfileNote';\nimport "],
  ['import { GalleryMemorySync }', "import { addGalleryDomainRecords } from '../platform/GalleryDomainRecords';\nimport { CollectionGalleryDetailViewModel } from './DataManagerTypes';\nimport { GalleryMemorySync }"],
  ['    return collectionTabSpecs().map((spec) => this.loadCollectionViewModel(spec.tabIndex));',
    '    const gallery = GalleryMemorySync.analysedDetails(this.paths.filesDir);\n    return collectionTabSpecs().map((spec) => this.loadCollectionViewModel(spec.tabIndex, gallery));'],
  ['loadCollectionViewModel(tabIndex: number): CollectionViewModel {',
    'loadCollectionViewModel(tabIndex: number, gallery: CollectionGalleryDetailViewModel[] = GalleryMemorySync.analysedDetails(this.paths.filesDir)): CollectionViewModel {'],
  ['return this.collectionViewModelFromQueryResult(tabIndex, result.events, result.total_events);',
    'return addGalleryDomainRecords(this.collectionViewModelFromQueryResult(tabIndex, result.events, result.total_events), tabIndex, gallery);'],
  ['constructor(filesDir: string) {', 'constructor(filesDir: string, modelClient: DataPipelineModelClient = new DataPipelineModelClient()) {'],
  ['this.modelClient = new DataPipelineModelClient();', 'this.modelClient = modelClient;'],
  ['  loadProfileMarkdown(): string {', `  loadCollectionSecretaryNote(): string { return collectionProfileNote(this.indexService.loadProfileState()); }

  hasPublishedProfileClaims(): boolean { return this.indexService.loadProfileState().claim_count > 0; }

  loadProfileMarkdown(): string {`]
]));
overlay('datamanager/DataPipelineModelClient.ets', applyPatches(read('datamanager/DataPipelineModelClient.ets'), [
  ['for (let attempt = 0; attempt < temperatures.length; attempt++) {',
    'for (let attempt = 0; attempt < temperatures.length; attempt++) {\n        await config.checkpoint?.();'],
  ['          let result = await this.cloudClient.chatCompletionStream(options, {', '          config.ensureActive?.();\n          let result = await this.cloudClient.chatCompletionStream(options, {'],
  ['onProgress: (value: CloudChatStreamProgress): void => {', 'onProgress: (value: CloudChatStreamProgress): void => {\n              config.ensureActive?.();'],
  ['          content = result.content;', '          config.ensureActive?.();\n          content = result.content;'],
  ['logResponseContent: profileRequest ? false : undefined', "logResponseContent: profileRequest || kind === 'chat.memory' ? false : undefined"]
]));
let taskPage = applyPatches(read('pages/task/TaskPage.ets'), [
  ['我的 > 手机 HDC', '我的 > 手机控制'],
  ["import { AppTheme }", "import { AUTO_SYNC_AFTER_BATCH_TASKS } from '../../config/TaskExecutionConfig';\nimport { AppTheme }"],
  ["showToastSafely('任务执行中断：' + err.message, 2500);\n          }\n          break;", "showToastSafely('任务未完成：' + err.message, 2500);\n          }\n          if (stoppedByCancel) { break; }"],
  ['  private async runSelectedWorkflow(', `  private async syncSavedCollections(): Promise<void> {
    if (this.batchSyncing) { return; }
    this.batchSyncFailed = false;
    this.batchSyncing = true;
    try {
      if (await this.onSyncCollectedTasks()) { this.androidCollectedResultsReady = false; }
    } catch (error) {
      this.androidCollectedResultsReady = true;
      this.batchSyncFailed = true;
      showToastSafely((error as Error).message, 2500);
    }
    finally { this.batchSyncing = false; SettingsStore.save(); }
  }
  private async runSelectedWorkflow(`],
  ["showToastSafely('任务无法启动：' + (e as Error).message, 2500);",
    `let terminal = this.runningTaskId === task.id ? WorkflowStorage.loadTasks(this.filesDir)
        .find((row: WorkflowTask): boolean => row.id === task.id) : undefined;
      let finished = terminal && ['failed', 'blocked', 'not_configured', 'cancelled'].includes(terminal.lastStatus);
      let detail = finished && terminal ? terminal.lastMessage : (e as Error).message;
      showToastSafely(detail || '任务无法启动，请查看任务卡的运行结果', 2500);`],
  ["import { AppTheme }", "import Bridge from '@arkui-x.bridge';\nimport { SettingsStore } from '../../platform/SettingsStore';\nimport { taskServiceLabel, taskStatusLabel } from '../../platform/TaskServices';\nimport { WorkflowVlm } from '../../platform/WorkflowVlm';\nimport { AppTheme }"],
  ['  @State private batchSyncing: boolean = false;', `  @State private batchSyncing: boolean = false;
  @State private batchSyncFailed: boolean = false;
  @StorageLink('androidCollectedResultsReady') private androidCollectedResultsReady: boolean = false;`],
  ['onSyncCollectedTasks: () => Promise<void> = async (): Promise<void> => {',
    'onSyncCollectedTasks: () => Promise<boolean> = async (): Promise<boolean> => {'],
  [/  onRunWorkflow: [^]*?(?=  onRunPhoneWorkflow:)/,
    '  onRunWorkflow: (task: WorkflowTask, cancellation: WorkflowCancellation) => Promise<boolean> = async (): Promise<boolean> => false;\n'],
  [/  onRunPhoneWorkflow: [^]*?\n  \};/,
    '  onRunPhoneWorkflow: (task: WorkflowTask, cancellation: WorkflowCancellation, interactive: boolean, autoSave: boolean, reviewStarted: number) => Promise<boolean> =\n    async (): Promise<boolean> => false;'],
  ["import { AiLoginGuard } from '../../components/AiLoginGuard';\n", ''],
  ["import { SelfHdcSetupGuard } from '../../utils/selfhdc/SelfHdcSetupGuard';\n", ''],
  [/^    if \(!AiLoginGuard.ensure\(this.getUIContext\(\)\)\) \{(?: return; \}|\n      return;\n    \})\n/gm, ''],
  [/^        if \(!AiLoginGuard.ensure\(this.getUIContext\(\)\)\) \{\n          stoppedByCancel = true;\n          break;\n        \}\n/m, ''],
  [/      let preparedSettings: SelfHdcTaskSettings[^]*?else if \(!await this.onEnsureDesktopCompanion\(\)\) \{ return; \}/,
    "      if (this.taskControlMode !== 'phone' && !await this.onEnsureDesktopCompanion()) { return; }"],
  [/^    let preparedSettings: SelfHdcTaskSettings[^]*?^    \}\n/m, ''],
  ['      await this.runSelectedWorkflow(currentTask, new WorkflowCancellation(), preparedSettings);',
    '      this.batchCancellation = new WorkflowCancellation();\n      await this.runSelectedWorkflow(currentTask, this.batchCancellation, true);'],
  ['      this.preparingTaskId = \'\';\n      this.runningTaskId = \'\';', "      this.preparingTaskId = '';\n      this.runningTaskId = '';\n      this.batchCancellation = null;"],
  [/  private async runSelectedWorkflow\([^]*?\n  \}/, `  private async runSelectedWorkflow(task: WorkflowTask, cancellation: WorkflowCancellation,
    interactive: boolean = false, autoSave: boolean = false, reviewStarted: number = 0): Promise<boolean> {
    cancellation.throwIfCancelled();
    const saved = this.taskControlMode === 'phone' ? await this.onRunPhoneWorkflow(task, cancellation, interactive, autoSave, reviewStarted) :
      await this.onRunWorkflow(task, cancellation);
    if (saved) { this.androidCollectedResultsReady = true; SettingsStore.save(); }
    return saved;
  }`],
  ['    let attemptedTasks = 0;', '    let collectedSummaries = 0;\n    const reviewStarted = Date.now();'],
  ['          attemptedTasks++;\n          await this.runSelectedWorkflow(currentTask, cancellation, i === 0 ? preparedSettings : undefined);',
    '          if (await this.runSelectedWorkflow(currentTask, cancellation, false, !automatic, reviewStarted)) { collectedSummaries++; }'],
  ["            this.tasks = WorkflowStorage.updateTaskRun(this.filesDir, currentTask.id, 'failed', err.message);",
    '            this.tasks = WorkflowStorage.loadTasks(this.filesDir);'],
  [/      \} else if \(attemptedTasks > 0\) \{[^]*?\n      \}\n    \} finally \{/,
    `      } else if (collectedSummaries > 0) {
        if (AUTO_SYNC_AFTER_BATCH_TASKS && this.active) { await this.syncSavedCollections(); }
        else { showToastSafely('采集结果已保存，可同步到汇总', 2200); }
      } else if (!stoppedByError) {
        showToastSafely('已完成回顾，没有新增可同步的内容', 1800);
      }
    } finally {`],
  ['      this.lastAutomaticReminderRequest = request;', `      const choice = await promptAction.showDialog({ title: '执行已开启的任务？',
        message: '将依次执行已开启的 Android 任务。可随时停止。',
        buttons: [{ text: '取消', color: '#65718B' }, { text: '执行任务', color: '#276EF1' }] });
      if (choice.index !== 1) { CollectionReminderService.clearRequest(request); return; }
      if (!this.active || !this.reminderWindowReady || this.reminderRequest !== request) { return; }
      this.lastAutomaticReminderRequest = request;`],
  ['!CollectionReminderService.claim(reminderRequest)', '!await CollectionReminderService.claim(reminderRequest)'],
  ["      AppStorage.setOrCreate('collectionReminderActiveBatch', true);", "      if (!this.active || (automatic && !this.reminderWindowReady)) { return; }\n      AppStorage.setOrCreate('collectionReminderActiveBatch', true);"],
  ['  aboutToDisappear(): void {', '  aboutToDisappear(): void {\n    this.batchCancellation?.cancel();'],
  ["this.runningTaskId === task.id ? '执行中' : '运行'", "this.runningTaskId === task.id ? '停止' : '运行'"],
  ['.borderRadius(20).enabled(!this.isTaskExecutionBusy())\n          .onClick((): void => { this.runTask(task); })',
    '.borderRadius(20).enabled(this.runningTaskId === task.id || !this.isTaskExecutionBusy())\n' +
    '          .onClick((): void => { if (this.runningTaskId === task.id) { this.batchCancellation?.cancel(); } else { this.runTask(task); } })'],
  ["if (this.batchSyncing) { return '正在同步分析…'; }", "if (this.batchSyncing) { return '回顾你的一天'; }"],
  ['  @Builder BatchRunPanel() {\n    Column({ space: 10 }) {\n      Row({ space: 12 }) {',
    `  @Builder BatchRunPanel() {
    Column({ space: 6 }) {
      Flex({ wrap: FlexWrap.Wrap, alignItems: ItemAlign.Center }) {`],
  [`        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Button({ type: ButtonType.Capsule }) {
          Text(this.batchPreparing`,
    `        }.flexGrow(1).flexShrink(0).alignItems(HorizontalAlign.Start).margin({ right: 6 })
        Row({ space: 6 }) {
          Button({ type: ButtonType.Capsule }) {
          Text(this.batchPreparing`],
  ['.width(156).height(44).padding({ left: 12, right: 12 }).flexShrink(0)',
    '.height(40).padding({ left: 14, right: 14 }).flexShrink(0)'],
  ['        })\n      }.width(\'100%\')\n      if (this.batchRunStatusText.length > 0) {', `        })
          if ((this.androidCollectedResultsReady || this.batchSyncing) && !this.batchRunning) {
            Button({ type: ButtonType.Capsule }) {
              Text(this.batchSyncing ? '正在同步…' : '同步采集结果')
                .fontSize(13).fontWeight(FontWeight.Medium).fontColor($r('app.color.ui_text_secondary')).maxLines(1)
            }
            .height(40).padding({ left: 12, right: 12 }).backgroundColor($r('app.color.ui_surface_soft'))
            .border({ width: 1, color: $r('app.color.ui_border'), radius: 20 })
            .enabled(!this.batchSyncing && !this.isTaskExecutionBusy())
            .onClick(async (): Promise<void> => {
              if (this.batchSyncing || this.isTaskExecutionBusy()) { return; }
              await this.syncSavedCollections();
            })
          }
        }.flexShrink(0)
      }.width('100%')
      if (this.batchRunStatusText.length > 0) {`],
  ['  @Builder SimpleTaskRow(task: WorkflowTask) {', `  private androidTaskService(task: WorkflowTask): string {
    try {
      const raw = WorkflowStorage.readTaskWorkflowJson(this.filesDir, task);
      return raw.length <= 256000 ? taskServiceLabel(WorkflowStorage.validateWorkflowJson(raw).steps) : '检查任务配置';
    } catch (error) { return '检查任务配置'; }
  }

  @Builder SimpleTaskRow(task: WorkflowTask) {`],
  ["      Text((task.enabled ? task.lastStatus : '已暂停') + ' · ' + task.lastRun)", `      Text(this.androidTaskService(task)).fontSize(12).fontColor($r('app.color.ui_text_secondary')).width('100%')
      Text((task.enabled ? taskStatusLabel(task.lastStatus) : '已暂停') + ' · ' + task.lastRun)`],
  ['  @Builder ToolEditor() {', `  private async pickAndroidWorkflowImage(): Promise<void> {
    let selected = this.selectedPath; let task = this.editingTaskId;
    try {
      let path = await WorkflowVlm.pickImage(this.filesDir, (): boolean => !this.editorOpen || this.selectedPath !== selected || this.editingTaskId !== task);
      if (path.length > 0 && this.editorOpen && this.selectedPath === selected && this.editingTaskId === task) { this.updateSelectedToolInput('image', path); }
    } catch (error) { showToastSafely((error as Error).message); }
  }
  @Builder ToolEditor() {`],
  ["        this.FieldLabel('图片变量')", `        this.FieldLabel('图片引用（Android 使用本机图片）')
        Button('选择本机图片').fontSize(12).onClick(() => { this.pickAndroidWorkflowImage(); })
        Text('采集时自动将本次任务的截图交给已配置的 Decider。').fontSize(11).fontColor(AppTheme.text('#6F7584'))`],
  ['  private fileViewerContainsAiGeneratedContent(): boolean {',
    '  private fileViewerContainsAiGeneratedContent(): boolean {\n    if (/"source_kind"\\s*:\\s*"android_workflow"/.test(this.fileViewerText)) { return false; }'],
  ['  private pageScroller: Scroller = new Scroller();', `  @StorageProp('androidWorkflowBackRequested') @Watch('handleAndroidBack') private androidBackRequest: number = 0;
  private pageScroller: Scroller = new Scroller();
  private handleAndroidBack(): void { if (this.active && this.configViewOpen) { this.closeConfigView(); } }
  private requestCloseEditor(): void {
    promptAction.showDialog({ title: '放弃当前编辑？', message: '未保存的修改将丢失。', buttons: [
      { text: '继续编辑', color: '#65718B' }, { text: '放弃修改', color: '#B42318' }
    ] }).then((result: promptAction.ShowDialogSuccessResponse): void => { if (result.index === 1) { this.editorOpen = false; } }).catch(() => {});
  }`],
  ['  private closeConfigView(): void {', '  private closeConfigView(): void {\n    if (this.editorOpen) { this.requestCloseEditor(); return; }'],
  ['.onClick(() => { this.editorOpen = false; })', '.onClick(() => { this.requestCloseEditor(); })']
]);
taskPage = applyTaskHomeLayout(patchCollectionTaskPage(taskPage));
taskPage = applyTaskEditorFields(applyTaskEditorNodes(applyTaskEditorShell(taskPage)));
taskPage = applyTaskEditorCondition(applyTaskEditorLoop(taskPage));
overlay('pages/task/TaskPage.ets', applyTaskRenamePage(applyTaskEditorAppPicker(taskPage)));
writeJson('entry/src/main/resources/base/profile/main_pages.json', { src: [
  'pages/Index', 'pages/gallery/GalleryPage', 'pages/collection/CollectionGroupDetailPage',
  'pages/collection/PeopleInfoPage', 'pages/collection/PersonInfoPage',
  'pages/task/WorkflowFileViewer', 'pages/settings/DesktopCompanionPage', 'pages/settings/SelfHdcTestPage',
  'pages/LogView', 'pages/OpTest', 'pages/ProfileTest', 'pages/settings/MemorySyncPage', 'pages/settings/CalendarSourcesPage', 'pages/settings/MailSourcesPage', 'pages/meeting/MeetingPage', 'pages/task/GuiPlanPage' ] });
overlay('pages/onboarding/OnboardingTypes.ets', applyPatches(read('pages/onboarding/OnboardingTypes.ets'), [
  [/^export const FIRST_LAUNCH_ONBOARDING_SLIDE_AVATAR:.*;\n/m, ''],
  [/  \{\n    id: 'usage_avatar',[^]*?\n  \},\n/, ''],
  [/  \{\n    id: FIRST_LAUNCH_ONBOARDING_SLIDE_AVATAR,[^]*?\n  \},\n/, ''],
  ['三步建立你的个人智能助手：汇总数据，生成数字分身，最后 Agent 执行任务。',
    '汇总个人资料，并通过聊天和任务使用小 C。']
]));
overlay('pages/onboarding/FirstLaunchOnboarding.ets', applyPatches(read('pages/onboarding/FirstLaunchOnboarding.ets'), [
  ['  FIRST_LAUNCH_ONBOARDING_SLIDE_AVATAR,\n', ''],
  [/      \} else if \(slide\.id === FIRST_LAUNCH_ONBOARDING_SLIDE_AVATAR\) \{[^]*?(?=      \} else if)/, '']
]));
for (const name of ['onboarding_agent', 'onboarding_data_home']) {
  fs.copyFileSync(path.join(repo, 'shared-frontend/media', name + '.png'),
    path.join(project, 'entry/src/main/resources/base/media', name + '.png'));
}
const prepared = spawnSync(process.execPath, [path.join(repo, 'experiments/arkui-x/prepare-project.mjs'),
  '--project', project, '--entry', path.join(here, 'app/Index.ets'),
  '--extra-lock', path.join(here, 'upstream-lock.json'), '--overlay', generatedOverlay, '--keep-facade',
  '--routes', path.join(project, 'entry/src/main/resources/base/profile/main_pages.json')],
  { cwd: repo, stdio: 'inherit' });
if (prepared.status !== 0) process.exit(prepared.status || 1);
for (const name of ['InputMethod', 'PlatformUi', 'Pasteboard']) {
  const file = path.join(project, 'entry/src/main/ets/platform', name + '.ets');
  fs.writeFileSync(file, replaceChecked(fs.readFileSync(file, 'utf8'), 'ClawMateProbe', 'ClawMatePlatform', { all: true }));
}
// Android adjustResize already shortens the window. Keep the keyboard tracker
// for scroll-follow, but do not apply a second sheet offset or bottom padding.
// Keep the existing IME/focus platform adaptation before applying the chat UI delta.
const chatPageFile = path.join(project, 'entry/src/main/ets/pages/chat/ChatPage.ets');
fs.writeFileSync(chatPageFile, applyPatches(localChatControls(fs.readFileSync(chatPageFile, 'utf8')), [
  ['        messageScroller: this.pageScroller,', '        codexSessionId: this.activeSessionId,\n        messageScroller: this.pageScroller,'],
  ['  onToggleTaskTrace: (id: string) => void', '  onPhoneSetup: (id: string, retry: boolean) => void = () => {};\n  onToggleTaskTrace: (id: string) => void'],
  ['        onToggleTaskTrace:', '        onPhoneSetup: this.onPhoneSetup,\n        onToggleTaskTrace:'],
]));
const comfortFile = path.join(project, 'entry/src/main/ets/pages/home/HomeComfortSection.ets');
fs.writeFileSync(comfortFile, applyPatches(fs.readFileSync(comfortFile, 'utf8'), [
  ['bottom: this.keyboardHeightVp', 'bottom: 0'],
  ['.translate({ y: -this.keyboardHeightVp })', '.translate({ y: 0 })']
]));
for (const route of ['pages/settings/DesktopCompanionPage', 'pages/settings/SelfHdcTestPage', 'pages/LogView', 'pages/OpTest', 'pages/ProfileTest']) {
  const file = path.join(project, 'entry/src/main/ets', route + '.ets');
  const source = fs.readFileSync(file, 'utf8');
  fs.writeFileSync(file, replaceChecked(source, /struct (\w+) \{/, 'struct $1 {\n  onBackPress(): boolean { router.back(); return true; }'));
}
// Codex page adaptations run inside prepare-project.mjs, before the import walk, because
// they add imports that the walk must follow.
console.log(JSON.stringify({ product: 'com.clawmate.shared', project, sourceCommit: app.sourceCommit }));

// Some API-20 Android transports do not settle the request Promise on destroy.
// Non-streaming memory/home requests need the same explicit cancellation as SSE.
const diagnosticsFile = path.join(project, 'entry/src/main/ets/utils/CloudHttpDiagnostics.ets');
fs.writeFileSync(diagnosticsFile, replaceChecked(fs.readFileSync(diagnosticsFile, 'utf8'),
  '  const text = responseText.toLowerCase();',
  "  const text = responseText.toLowerCase();\n  if (/model.{0,50}(required|must be a nonempty string|must not be empty)|missing.{0,16}model/.test(text)) { return 'model_required'; }"));
const cloudFile = path.join(project, 'entry/src/main/ets/utils/CloudModelClient.ets');
let cloud = fs.readFileSync(cloudFile, 'utf8');
cloud = applyPatches(cloud, [
  [/^import /, "import { InstalledModels } from '../platform/InstalledModels';\nimport { PlannerReply } from '../platform/UpstreamPlanner';\nimport "],
  ['    return plannerApiKey.trim();', "    return InstalledModels.key('Planner', config.plannerBaseUrl, plannerApiKey.trim());"],
  ['    return deciderApiKey.trim();', "    return InstalledModels.key('Decider', config.deciderBaseUrl, deciderApiKey.trim());"],
  [`    let httpReq = PrivacyConsent.createHttp();
    this.registerActiveRequest(httpReq);
    let url = this.normalizeChatUrl(options.baseUrl);`, `    let url = this.normalizeChatUrl(options.baseUrl, options.workflowDecider === true);
    let httpReq = PrivacyConsent.createHttp();
    this.registerActiveRequest(httpReq);`, { all: true, expected: 2 }],
  ['export interface CloudChatCompletionOptions {', 'export interface CloudChatCompletionOptions {\n  workflowDecider?: boolean;'],
  ['  private normalizeChatUrl(baseUrl: string): string {', '  private normalizeChatUrl(baseUrl: string, workflowDecider: boolean = false): string {'],
  ['    return normalizeCloudChatUrl(baseUrl);', `    const allowed = workflowDecider ? InstalledModels.isDeciderService(baseUrl) : InstalledModels.isPlannerService(baseUrl);
    if (!baseUrl.trim().startsWith('https://') && !allowed) { throw new Error(workflowDecider ? '请使用内置 Decider 或 HTTPS 看图服务地址' : '请使用内置 Planner 或 HTTPS 模型地址'); }
    return normalizeCloudChatUrl(baseUrl);`],
  ['  private normalizeEmbeddingUrl(baseUrl: string): string {', `  private normalizeEmbeddingUrl(baseUrl: string): string {
    if (!baseUrl.trim().startsWith('https://')) { throw new Error('向量模型服务需要 HTTPS 地址'); }`],
  ['  async chatCompletion(options: CloudChatCompletionOptions)', `  private requestCancellable(request: http.HttpRequest, url: string, options: http.HttpRequestOptions,
    timeout: number): Promise<http.HttpResponse> {
    return new Promise<http.HttpResponse>((resolve, reject) => {
      let settled = false;
      let timer = -1;
      let fail = (message: string): void => {
        if (settled) { return; }
        settled = true; clearTimeout(timer); reject(new Error(message));
        PrivacyConsent.destroyHttp(request);
      };
      timer = setTimeout((): void => { fail('模型请求超时'); }, timeout);
      this.streamCancellers.set(request, (): void => { fail('用户取消请求'); });
      PrivacyConsent.onHttpCancel(request, (): void => { fail('隐私授权已撤回'); });
      request.request(url, options).then((response: http.HttpResponse): void => {
        if (settled) { return; }
        settled = true; clearTimeout(timer); resolve(response);
      }).catch((error: Error): void => { fail(error.message); });
    });
  }

  async chatCompletion(options: CloudChatCompletionOptions)`],
  ['let response = await httpReq.request(url, requestOptions);', `let response: http.HttpResponse | PlannerReply;
      const timeout = Math.min(120000, options.readTimeout || 60000) + 10000;
      const call = InstalledModels.openPlanner(options.baseUrl);
      if (call !== null) {
        this.streamCancellers.set(httpReq, (): void => { call.cancel(); });
        PrivacyConsent.onHttpCancel(httpReq, (): void => { call.cancel(); });
        response = await call.complete(url, options.apiKey, requestOptions.extraData as string, timeout);
      } else {
        response = await this.requestCancellable(httpReq, url, requestOptions, timeout);
      }`],
  ['      let cleanup = (): void => {\n        httpReq.off', '      const nativePlanner = InstalledModels.openPlanner(options.baseUrl);\n      let cleanup = (): void => {\n        nativePlanner?.cancel();\n        httpReq.off'],
  ["      httpReq.on('dataReceive', (data: ArrayBuffer) => {", '      const receive = (data: ArrayBuffer): void => {'],
  ["      });\n      httpReq.on('dataEnd', () => {\n        textBuffer", "      };\n      const endData = (): void => {\n        textBuffer"],
  [`      });
      reportProgress('waiting');
      httpReq.requestInStream(this.normalizeChatUrl(options.baseUrl), requestOptions).then((code: number) => {`, `      };
      reportProgress('waiting');
      let status: Promise<number>;
      if (nativePlanner !== null) {
        status = nativePlanner.read(url, options.apiKey, requestOptions.extraData as string,
          Math.min(120000, options.readTimeout || 60000) + 10000, receive).then((code: number): number => {
          endData(); return code;
        });
      } else {
        httpReq.on('dataReceive', receive);
        httpReq.on('dataEnd', endData);
        status = httpReq.requestInStream(url, requestOptions);
      }
      status.then((code: number) => {`]
]);
fs.writeFileSync(cloudFile, cloud);
styleFrontendDialogs(path.join(project, 'entry/src/main/ets'));
recordPrepared(repo);
