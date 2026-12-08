import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { stripTypeScriptTypes } from 'node:module';
import vm from 'node:vm';

const paths = path.resolve(import.meta.dirname, '../../entry/src/main/ets');
function load(relative, bindings, names) {
  const source = fs.readFileSync(path.join(paths, relative), 'utf8')
    .replace(/^import[\s\S]*?from ['"][^'"]+['"];?\s*/gm, '')
    .replace(/^export /gm, '');
  const script = stripTypeScriptTypes(source, { mode: 'strip' });
  return vm.runInNewContext(script + '\n({' + names.join(',') + '})', { ...bindings, setTimeout });
}

const { codexUtf8Bytes, codexUtf8Excerpt } = load('utils/CodexRequestBudget.ets', {}, ['codexUtf8Bytes', 'codexUtf8Excerpt']);
const tools = load('platform/CodexTool.ets', { ArkJSON: JSON },
  ['codexImageDelegationTask', 'codexTerminalMessage', 'parseCodexTaskArguments']);
assert.equal(tools.codexImageDelegationTask('/codex 把白板整理成 PDF'), '把白板整理成 PDF');
assert.equal(tools.codexImageDelegationTask('请把这张图片交给 Codex，做成课件'), '做成课件');
assert.equal(tools.codexImageDelegationTask('把白板整理成 PDF，请交给 Codex。'), '把白板整理成 PDF');
assert.equal(tools.codexImageDelegationTask('介绍 Codex 并分析照片'), '');
assert.equal(tools.codexImageDelegationTask('用 Codex 处理图片有什么区别？'), '');
assert.equal(tools.codexImageDelegationTask('/codex-extra 任务'), '');
assert.throws(() => tools.parseCodexTaskArguments('{"task":"x","imagePaths":["/secret.jpg"]}'), /imagePaths/);
assert.equal(tools.codexTerminalMessage('{"status":"uploadFailed"}'), '附件传输尚未完成。请在本聊天的原任务卡片重试附件。');

const root = '/private/files';
const assets = root + '/chat-sessions/assets';
const assetDir = assets + '/chosen';
const taskDir = root + '/workflows/runs/run-42';
const galleryDir = root + '/gallery-log/items';
const jpeg = Buffer.from([0xff, 0xd8, 0xff, 1, 2, 3]);
const png = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1]);
const virtualFiles = new Map();
const virtualDirs = new Set();
const links = new Set();
const openReads = [];
function addDir(directory) {
  for (let parent = directory; parent !== '/'; parent = path.posix.dirname(parent)) virtualDirs.add(parent);
}
function addFile(filename, bytes) {
  addDir(path.posix.dirname(filename));
  virtualFiles.set(filename, Buffer.from(bytes));
}
const stats = filename => ({
  size: virtualFiles.get(filename)?.byteLength ?? 0,
  isDirectory: () => !links.has(filename) && virtualDirs.has(filename),
  isFile: () => !links.has(filename) && virtualFiles.has(filename)
});
const portableFs = {
  OpenMode: { READ_ONLY: 1, CREATE: 2, WRITE_ONLY: 4, TRUNC: 8 },
  lstatSync(filename) {
    if (![virtualFiles, virtualDirs, links].some(entry => entry.has(filename))) throw new Error('missing');
    return stats(filename);
  },
  openSync(filename, flags) {
    if (flags === 1) {
      if (!virtualFiles.has(filename)) throw new Error('missing');
      openReads.push(filename);
    } else addFile(filename, []);
    return { fd: { filename, offset: 0 } };
  },
  statSync(handle) { return stats(handle.filename); },
  readSync(handle, data) {
    const buffer = virtualFiles.get(handle.filename);
    const slice = buffer.subarray(handle.offset, handle.offset + data.byteLength);
    handle.offset += slice.byteLength;
    new Uint8Array(data).set(slice);
    return slice.byteLength;
  },
  writeSync(handle, data) {
    virtualFiles.set(handle.filename, Buffer.concat([virtualFiles.get(handle.filename), Buffer.from(data)]));
    return data.byteLength;
  },
  unlinkSync(filename) { virtualFiles.delete(filename); },
  closeSync() {}
};
let uuid = 0;
class Base64Helper {
  decodeSync(text) { return new Uint8Array(Buffer.from(text, 'base64')); }
  encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); }
}
const resolverOutputs = new Map();
const attachments = load('pages/home/HomeCodexAttachments.ets', {
  fs: portableFs,
  util: { Base64Helper, generateRandomUUID: () => 'uuid-' + ++uuid },
  cryptoFramework: {
    createMd() {
      const hasher = createHash('sha256');
      return { updateSync(blob) { hasher.update(blob.data); }, digestSync() { return { data: hasher.digest() }; } };
    }
  },
  DataManagerPaths: class {},
  DataManagerStorage: class {},
  DataManagerImageResolver: class {
    resolveAll([ref]) {
      return [{ available: resolverOutputs.has(ref), uri: resolverOutputs.get(ref) || '' }];
    }
  },
  ChatSessionStorage: {
    rootDir: () => root + '/chat-sessions',
    assetsDir: () => assets,
    sessionAssetsDir: (_root, id) => assets + '/' + id,
    ensureSessionAssetsDir: (_root, id) => addDir(assets + '/' + id),
    sessionAssetPath: (_root, id, filename) => assets + '/' + id + '/' + filename
  },
  CODEX_MAX_FILE_BYTES: 8 * 1024 * 1024
}, ['prepareHomeCodexAttachments', 'prepareCodexChatAttachments']);

const safe = assetDir + '/image-1234-0.jpg';
const repeated = assetDir + '/image-1234-1.jpg';
const otherSession = assets + '/other/image-1234-1.jpg';
const tooLarge = assetDir + '/image-1234-2.jpg';
addFile(safe, jpeg);
addFile(repeated, jpeg);
addFile(otherSession, jpeg);
addFile(tooLarge, Buffer.alloc(8 * 1024 * 1024 + 1));
const photos = attachments.prepareCodexChatAttachments(root, 'chosen',
  ['file://' + safe, repeated, otherSession, tooLarge], () => {});
assert.deepEqual(Array.from(photos.paths), ['file://' + safe]);
assert.equal(photos.notices.length, 3);
assert.match(photos.notices[2], /相同图片/);
assert.ok(!openReads.includes(otherSession) && !openReads.includes(tooLarge));
assert.throws(() => attachments.prepareCodexChatAttachments(root, '../other', [otherSession], () => {}), /失效/);

addFile(taskDir + '/screen.png', png);
addFile(taskDir + '/other.png', png);
addFile(taskDir + '/link.png', png);
links.add(taskDir + '/link.png');
addFile(galleryDir + '/fixture.json', Buffer.from('{}'));
resolverOutputs.set('gallery-log/items/fixture.json#thumbnailUri', 'file://' + otherSession);
const screenshot = await attachments.prepareHomeCodexAttachments(root, 'chosen',
  ['runs/run-42/screen.png', 'file://' + taskDir + '/other.png', 'gallery-log/items/fixture.json#thumbnailUri'],
  () => {}, ['[S1]', '[S2]', '[S3]']);
assert.equal(screenshot.paths.length, 1);
assert.deepEqual(Array.from(screenshot.sources), ['[S1]']);
assert.ok(screenshot.paths[0].startsWith('file://' + assetDir + '/home-evidence-'));
assert.equal(screenshot.notices.length, 2);
assert.deepEqual(virtualFiles.get(screenshot.paths[0].slice(7)), png);
assert.ok(!openReads.includes(otherSession));

const invalid = await attachments.prepareHomeCodexAttachments(root, 'chosen',
  ['runs/run-42/link.png', 'workflows/runs/../daily-log/private.png', 'https://remote.invalid/a.png'], () => {});
assert.equal(invalid.paths.length, 0);
assert.ok(!openReads.includes(taskDir + '/link.png'));
const beforeCancel = virtualFiles.size;
let guards = 0;
await assert.rejects(attachments.prepareHomeCodexAttachments(root, 'chosen',
  [png.toString('base64'), 'file://' + taskDir + '/other.png'],
  () => { if (++guards === 3) throw new Error('authorization withdrawn'); }), /authorization withdrawn/);
assert.equal(virtualFiles.size, beforeCancel);
console.log('PASS explicit current-turn delegation, attachment ownership and signatures, byte bounds, content deduplication, and cancellation cleanup');

const { HomeCodexContextService } = load('datamanager/HomeCodexContext.ets', {
  compatibleDailyLogText: content => content,
  collectionFileContact: ref => ref.includes('__小青') ? '小青' : '',
  wechatConversationHeader: text => /^会话名称：([^\n]+)/.exec(text)?.[1] || '',
  normalizeLookupText: value => value.toLowerCase().trim(),
  parseDailyLogDocument: text => ({ body: text }),
  parseNumberedEntries: text => text.split('\n').map(line => /^(\d+)\.\s*(.*)$/.exec(line)).filter(Boolean)
    .map(line => ({ index: +line[1], text: line[2] })),
  stableUnique: values => [...new Set(values)],
  SyncWorkSlice: class { async checkpoint() {} },
  codexUtf8Bytes, codexUtf8Excerpt
}, ['HomeCodexContextService']);

const day = '2026-12-08/';
const anchor = day + 'wx__history__小青.md#1';
const nearby = day + 'wx__history__小青.md#2';
const foreign = day + 'wx__history__小周.md#3';
const unrelated = day + 'unrelated.md#1';
const localEvidence = day + 'other-known.md#1';
const rows = [
  { source_ref: anchor, text: '会话名称：小青\n我 · 19:05：讨论灯具比价\n[图片]', image_paths: ['runs/run-42/screen.png'] },
  { source_ref: nearby, text: '会话名称：小青\n我 · 19:05：讨论灯具比价\n小青 · 19:06：改到周五，再比较灯具含运费的价格', image_paths: ['runs/run-42/nearby.png'] },
  { source_ref: foreign, text: '会话名称：小周\n私密无关旁证', image_paths: ['runs/run-42/foreign.png'] },
  { source_ref: day + 'outside.md#1', text: '会话名称：小青\n超过邻近范围', image_paths: [] }
];
const requests = [];
const accessed = [];
const record = (id, refs, images, summary) => ({
  event_id: id, source_refs: refs, image_paths: images, event_date: '2026-12-09', summary, normalized_fact: ''
});
const indexes = {
  loadEventsByIds(ids) {
    requests.push(Array.from(ids));
    return {
      'wx-task': record('wx-task', [anchor], ['runs/run-42/screen.png'], '和小青比较灯具'),
      'known': record('known', [localEvidence], [], '下周取件')
    };
  },
  loadChatContextBatches() { return [{ complete: true, entries: rows }]; }
};
const service = new HomeCodexContextService({ dailyLogRoot: '/local/daily-log' }, {
  join: (...parts) => parts.join('/'),
  readText(filename) {
    accessed.push(filename);
    return '1. 原文已核对\n2. 另一个无关事项';
  }
}, indexes);

const context = await service.prepare({
  kind: 'reminder', id: 'task', title: '比价灯具', description: '灯具选型', goal: '请先看运费',
  userGoal: '比较两个型号', eventIds: ['wx-task', 'known', 'mail:private'],
  imageRefs: ['runs/run-42/unselected.png'],
  evidence: [{ label: '关联事实', summary: '关于别人', eventId: 'known' }]
}, () => {});
assert.deepEqual(requests, [['wx-task', 'known']]);
assert.ok(context.prompt.includes('比较两个型号') && context.prompt.includes('小青 · 19:06') && context.prompt.includes('[S1]'));
assert.equal(context.prompt.split('讨论灯具比价').length, 2);
assert.ok(context.prompt.includes('原文已核对') && !context.prompt.includes('另一个无关事项'));
assert.ok(context.message.includes('[S1]') && context.message.includes('原文已核对'));
assert.ok(!/小周|旁证|超过邻近范围|unrelated\.md|\/local|\/runs/.test(context.prompt));
assert.equal(codexUtf8Bytes(context.prompt) <= 16000, true);
assert.deepEqual(Array.from(context.imageRefs), ['runs/run-42/screen.png', 'runs/run-42/nearby.png']);
assert.match(context.imageSources[1], /^\[S3\]/);
assert.deepEqual(accessed, ['/local/daily-log/' + localEvidence.replace('#1', '')]);
await assert.rejects(service.prepare({
  kind: 'reminder', id: unrelated, title: '邮件', description: '', goal: '',
  eventIds: ['mail:1', 'calendar:1'], evidence: []
}, () => {}), /暂不支持/);
let contextActive = 0;
await assert.rejects(service.prepare({
  kind: 'reminder', id: 'task', title: '标题', description: '', goal: '',
  eventIds: ['wx-task'], evidence: []
}, () => { if (++contextActive > 1) throw new Error('task changed'); }), /task changed/);
console.log('PASS bounded indexed handoff with exact citation references, same-conversation evidence, and guard after asynchronous preparation');
