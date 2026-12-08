import assert from 'node:assert/strict';
import fs from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const sources = ['platform/SettingsKeys.ets', 'platform/SettingsStore.ets', 'pages/codex/CodexChatTargetPicker.ets']
  .map(path => fs.readFileSync(new URL('../../entry/src/main/ets/' + path, import.meta.url), 'utf8'))
  .map(source => source.replace(/^import .*;\r?\n/gm, '').replace(/^export /gm, ''));
const source = stripTypeScriptTypes(sources.join('\n')) + `
  ({ SettingsStore, CODEX_DELEGATION_DEFAULT_KEY, configureDefaultTarget, configuredCodexTarget, defaultTargetLabel,
     validateConfiguredCodexTarget, clearDefaultTarget, pickCodexChatTarget });`;

const computer = { id: 'computer-01', name: '电脑', origin: 'https://fixture.invalid' };
const workspace = { id: 'project-01', name: '项目' };
const model = { id: 'model-01', model: 'fixture-model', supportedReasoningEfforts: [{ reasoningEffort: 'high' }] };
const settings = { model: model.model, effort: '' };
const legacy = new Map([['secretaryCodexComputer', 'older-computer'], ['secretaryCodexWorkspace', 'older-workspace']]);

function fixture(disk = new Map(legacy)) {
  const state = {
    storage: new Map(), disk, queries: [], dialogs: [], clientsClosed: 0, computers: [computer], cancelled: false,
    info: { ready: true, artifactsSupported: true, permissionSettingsSupported: true, workspaces: [workspace], models: [model] }
  };
  const api = runInNewContext(source, {
    ArkJSON: JSON,
    AppStorage: {
      get: key => state.storage.get(key),
      setOrCreate: (key, value) => state.storage.set(key, value)
    },
    InstalledModels: { configure() {}, defaultBaseUrl: () => '' },
    preferences: { getPreferencesSync: () => ({
      hasSync: key => disk.has(key),
      getSync: (key, fallback) => disk.get(key) ?? fallback,
      putSync: (key, value) => disk.set(key, value),
      flushSync() {}
    }) },
    CodexCredentialStore: {
      list: async () => state.computers,
      load: async id => state.computers.find(item => item.id === id) ?? null
    },
    CodexClient: class {
      configure(connection) { assert.ok(connection.id); }
      async call(route) { state.queries.push(route); return state.info; }
      close() { state.clientsClosed++; }
    },
    async showCodexSelectionDialog(_ui, title, description, options, folder, loadProjects) {
      state.dialogs.push({ title, description, options, folder });
      if (state.cancelled) { return null; }
      if (loadProjects) {
        assert.equal(folder, false);
        await loadProjects(0);
      }
      return 0;
    },
    async confirmCodexDelegation(_ui, summary, models, configuring) {
      state.dialogs.push({ summary, models, configuring });
      return settings;
    }
  });
  api.SettingsStore.initialize({});
  return { ...api, state };
}

const first = fixture();
assert.equal(first.configuredCodexTarget(), null, 'legacy secretary preferences do not become a default');
await first.configureDefaultTarget({});
const saved = JSON.parse(first.state.disk.get(first.CODEX_DELEGATION_DEFAULT_KEY));
assert.deepEqual(saved, {
  connectionId: computer.id, computerName: computer.name, workspaceId: workspace.id, workspaceName: workspace.name, settings
});
assert.equal(first.state.disk.get('secretaryCodexComputer'), 'older-computer');
assert.equal(first.state.disk.get('secretaryCodexWorkspace'), 'older-workspace');
assert.deepEqual(first.state.queries, ['/v1/info']);
assert.equal(first.state.dialogs.at(-1).configuring, true);
console.log('PASS configure persists only the selected target, independent of legacy secretary hints');

const reopened = fixture(first.state.disk);
const selected = await reopened.pickCodexChatTarget({}, '做个报告', 0);
assert.equal(selected.connectionId, computer.id);
assert.equal(selected.workspaceId, workspace.id);
assert.equal(selected.fromDefault, true);
assert.match(reopened.defaultTargetLabel(), /模型默认强度/);
assert.equal(reopened.state.dialogs.length, 0);
await reopened.validateConfiguredCodexTarget(selected);
assert.deepEqual(reopened.state.queries, ['/v1/info']);

for (const [patch, message] of [
  [{ ready: false }, /尚未就绪/],
  [{ artifactsSupported: false }, /更新电脑端连接器/],
  [{ permissionSettingsSupported: false }, /更新电脑端连接器/],
  [{ workspaces: [{ id: 'replacement' }] }, /工作目录已移除/],
  [{ models: [] }, /模型已不可用/]
]) {
  const prior = reopened.state.info;
  reopened.state.info = { ...prior, ...patch };
  await assert.rejects(reopened.validateConfiguredCodexTarget(selected), message);
  reopened.state.info = prior;
}
await assert.rejects(reopened.validateConfiguredCodexTarget({ ...selected,
  settings: { ...settings, effort: 'unavailable' } }), /思考强度已不可用/);
assert.equal(reopened.state.clientsClosed, reopened.state.queries.length);
console.log('PASS relaunched preset is used only after readiness, capability, directory, model and effort checks');

const fallback = await reopened.pickCodexChatTarget({}, '做个报告', 0, true, false, '项目已移除');
assert.equal(fallback.fromDefault, undefined);
assert.match(reopened.state.dialogs[0].description, /项目已移除/);
assert.equal(reopened.state.dialogs.at(-1).configuring, false);
assert.equal(reopened.state.disk.get('secretaryCodexComputer'), 'older-computer');
reopened.state.cancelled = true;
await reopened.configureDefaultTarget({});
assert.equal(reopened.configuredCodexTarget().connectionId, computer.id);

reopened.clearDefaultTarget('different-computer');
assert.equal(reopened.configuredCodexTarget().connectionId, computer.id);
reopened.state.computers = [];
await assert.rejects(reopened.validateConfiguredCodexTarget(selected), /连接已移除/);
reopened.clearDefaultTarget(computer.id);
assert.equal(fixture(reopened.state.disk).configuredCodexTarget(), null);
reopened.state.disk.set(first.CODEX_DELEGATION_DEFAULT_KEY, '{"connectionId":42,"settings":null}');
assert.equal(fixture(reopened.state.disk).configuredCodexTarget(), null);
console.log('PASS fallback prompts explicitly, cancelled edits retain defaults, and forgotten or corrupt defaults fail safely');

const selectionSource = fs.readFileSync(
  new URL('../../entry/src/main/ets/pages/codex/CodexSelectionDialog.ets', import.meta.url), 'utf8');
const selectionLogic = selectionSource.slice(selectionSource.indexOf('struct CodexSelectionContent'),
  selectionSource.indexOf('  @Builder private OptionRow'))
  .replace('struct CodexSelectionContent', 'class CodexSelectionContent').replace(/@State /g, '');
const Selection = runInNewContext(stripTypeScriptTypes(selectionLogic + '}\nCodexSelectionContent;'),
  { CodexSelectionParams: class {} });
const selection = new Selection();
let finish = false;
selection.params = {
  loadProjects: async () => { throw new Error('电脑离线'); },
  onFinish: () => { finish = true; }
};
selection.select(0);
await selection.continueSelection();
assert.equal(selection.loadError, '电脑离线');
assert.equal(selection.loading, false);
assert.equal(finish, false);

let resolveProjects;
selection.params.loadProjects = () => new Promise(resolve => { resolveProjects = resolve; });
const loading = selection.continueSelection();
assert.equal(selection.loading, true);
selection.select(1);
assert.equal(selection.selectedIndex, 0);
selection.aboutToDisappear();
resolveProjects();
await loading;
assert.equal(finish, false);
console.log('PASS connection dialog exposes retryable errors and ignores selections or completion after cancellation');
