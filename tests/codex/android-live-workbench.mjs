import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { createContext, runInContext } from 'node:vm';

const sources = new URL('../../entry/src/main/ets/', import.meta.url);
const read = path => readFileSync(new URL(path, sources), 'utf8');
const page = read('pages/codex/CodexPage.ets');
const types = read('pages/codex/CodexTypes.ets');
const strip = source => stripTypeScriptTypes(source, { mode: 'transform' });

function method(name, source = page) {
  const start = source.search(new RegExp('^  private (?:async )?' + name + '\\(', 'm'));
  assert.ok(start >= 0, name);
  const rest = source.slice(start + 2);
  const end = rest.search(/^  (?:private |@Builder|build\()/m);
  return rest.slice(0, end);
}

const pending = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
};
const enter = () => new Promise(resolve => setImmediate(resolve));

function harness() {
  const files = new Map();
  const context = createContext({
    TASK_LIST_REFRESH_MS: 10000, LIVE_TASK_POLL_GAP_MS: 250,
    util: {
      generateRandomUUID: () => '00000000-new-turn',
      Base64Helper: class { encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); } }
    },
    CollectedMemory: { attachForCodex: async message => message + ' (confirmed)' },
    fileIo: {
      OpenMode: { READ_ONLY: 'read' },
      async open(path) {
        if (!files.has(path)) { throw new Error('missing attachment'); }
        return { fd: path };
      },
      async stat(path) { return { size: files.get(path).length }; },
      async read(path, dest, { offset, length }) {
        const part = files.get(path).subarray(offset, offset + length);
        new Uint8Array(dest).set(part);
        return part.length;
      },
      async close() {},
      async unlink(path) { files.delete(path); }
    }
  });
  runInContext(strip(types.replaceAll('export ', '')), context);
  const instance = runInContext(strip(`new class {
    ${[
      'recordReachability', 'running', 'composerLocked', 'refreshTasks', 'waitsForLiveTask', 'clearPendingTurn',
      'applyTask', 'poll', 'send', 'clearPendingUpload', 'uploadAttachment', 'retryUpload'
    ].map(name => method(name)).join('\n')}
    schedulePoll(delay) { this.nextPoll = delay; }
    receiveArtifacts(task) { this.artifactInput = task; }
    scrollToLatest() {}
    getUIContext() { return { getHostContext() { return { filesDir: '/sandbox' }; } }; }
  }`), context);
  const task = {
    id: 'coordinated-thread', workspaceId: 'project', model: 'fixture', revision: 2,
    status: 'idle', items: [], artifacts: [], sharedThread: true, desktopConnected: true, executionTransport: 'desktop'
  };
  Object.assign(instance, {
    screen: 2, active: true, connected: true, taskUpdatesSupported: true, taskDeltaSupported: true,
    permissionSettingsSupported: true, pollGeneration: 1, epoch: 1, task,
    workspaceId: task.workspaceId, modelId: task.model, effort: '', mode: 'workspace-write', approvalMode: 'ask',
    connectedOrigin: 'https://fixture.invalid', draft: 'Please keep this draft', attachments: [],
    pendingTurn: null, pendingUpload: null
  });
  return { instance, files, task };
}

{
  const { instance, task } = harness();
  const response = pending();
  const file = { id: 'artifact', name: '已在电脑生成的附件' };
  instance.client = { call: async (route, body) => {
    if (route.endsWith('/turns')) { return response.promise; }
    if (route === '/v1/tasks') { return { tasks: [{ id: task.id }] }; }
    assert.match(route, /revision=2&waitMs=12000&sync=delta/);
    return { task: { ...task, revision: 4, lastRequestId: 'desktop-send', artifacts: [file] } };
  } };
  const sending = instance.send();
  await enter();
  assert.equal(instance.busy, false, 'the POST does not hold the interaction lock');
  assert.equal(instance.submittingTaskId, task.id);
  await Promise.all([instance.poll(), instance.refreshTasks(true)]);
  assert.equal(instance.task.revision, 4);
  assert.equal(instance.tasks[0].id, task.id);
  assert.equal(instance.artifactInput.artifacts[0], file);
  assert.match(instance.draft, /keep this draft/);
  response.resolve({ task: { ...task, revision: 3, lastRequestId: instance.pendingRequestId, lastRequestConfirmed: true } });
  await sending;
  assert.equal(instance.task.revision, 4, 'an older submit receipt acknowledges the local turn without replacing the latest snapshot');
  assert.equal(instance.pendingRequestId, '');
  assert.equal(instance.draft, '');
}

{
  const { instance, task } = harness();
  const requests = [];
  instance.attachments = [{ id: 'upload-verified', name: 'a.png', size: 9, image: true }];
  instance.client = { call: async (route, body) => {
    if (route === '/v1/tasks') { return { tasks: [] }; }
    requests.push(JSON.stringify(body));
    if (requests.length === 1) { throw new Error('interrupted'); }
    return { task: { ...task, revision: 3, lastRequestId: body.requestId, lastRequestConfirmed: true } };
  } };
  await instance.send();
  assert.match(instance.errorText, /重试将沿用同一条消息/);
  assert.equal(instance.attachments.length, 1);
  instance.modelId = 'catalog-change';
  await instance.send();
  assert.equal(requests[0], requests[1]);
  assert.match(requests[1], /upload-verified/);
  assert.equal(instance.pendingRequestId, '');
}

{
  const { instance, files } = harness();
  const upload = { path: '/sandbox/input.png', name: 'input.png', image: true, workspaceId: 'project' };
  const confirmed = { id: 'earlier', name: 'old.jpg', image: true, size: 4 };
  files.set(upload.path, Buffer.from([1, 2, 3]));
  instance.pendingUpload = upload;
  instance.attachments = [confirmed];
  let attempts = 0;
  instance.client = { call: async (route, body) => {
    assert.equal(route, '/v1/uploads');
    assert.equal(body.workspaceId, upload.workspaceId);
    assert.equal(body.base64, 'AQID');
    if (++attempts === 1) { throw new Error('upload interrupted'); }
    return { attachment: { id: 'new-attachment', name: upload.name, image: true, size: 3 } };
  } };
  await instance.retryUpload();
  assert.equal(attempts, 1, 'a lost response does not trigger another upload automatically');
  assert.equal(instance.pendingUpload, upload);
  assert.ok(files.has(upload.path));
  instance.workspaceId = 'unrelated';
  await instance.retryUpload();
  assert.equal(attempts, 1);
  instance.workspaceId = upload.workspaceId;
  await instance.retryUpload();
  assert.equal(attempts, 2);
  assert.equal(instance.pendingUpload, null);
  assert.equal(files.has(upload.path), false);
  assert.equal(instance.attachments[0], confirmed);
  assert.equal(instance.attachments[1].id, 'new-attachment');
}

{
  const { instance } = harness();
  instance.recordReachability(true, '', 2000);
  instance.recordReachability(false, 'an older upload timed out', 1000);
  assert.equal(instance.networkText, '');
  assert.equal(instance.lastNetworkFailure, 0);
}

{
  const page = read('pages/settings/DesktopCompanionPage.ets');
  const clipboard = [];
  const opened = [];
  const notices = [];
  const context = createContext({
    url: { URL: { parseURL: value => new URL(value) } },
    Bridge: { createBridge: () => ({ async callMethod(name, value) {
      assert.equal(name, 'openUrl');
      opened.push(value);
      return true;
    } }) },
    pasteboard: {
      getSystemPasteboard: () => ({ setData: async value => clipboard.push(value) }),
      createData: (mime, value) => value
    },
    showToastSafely: message => notices.push(message)
  });
  const settings = runInContext(strip(`new class {
    ${['configuredLink', 'openDownload', 'copyDownload'].map(name => method(name, page)).join('\n')}
  }`), context);
  for (const downloadUrl of ['javascript:alert(1)', 'http://example.test/app', 'https://user:secret@example.test/app',
    'https://:443/path', 'https:///']) {
    settings.downloadUrl = downloadUrl;
    await settings.openDownload();
    await settings.copyDownload();
  }
  assert.deepEqual(opened, []);
  assert.deepEqual(clipboard, []);
  settings.downloadUrl = ' https://example.test/app?version=1 ';
  await settings.openDownload();
  await settings.copyDownload();
  assert.deepEqual(opened, ['https://example.test/app?version=1']);
  assert.deepEqual(clipboard, opened);
  assert.match(notices.at(-1), /已复制/);
}

console.log('PASS independent desktop updates and list refresh, stable turn retry, recoverable upload, and safe desktop address actions');
