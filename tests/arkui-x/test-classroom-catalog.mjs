import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { randomUUID } from 'node:crypto';
import { stripTypeScriptTypes } from 'node:module';
import { fileURLToPath } from 'node:url';
import { runInNewContext } from 'node:vm';

const repository = fileURLToPath(new URL('../../', import.meta.url));
const directory = path.join(repository, 'entry/src/main/ets/pages/recording/classroom');
const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'classroom-catalog-'));
const resolveInside = value => path.join(temp, value);
let failCatalogRename = false;
let failAssetRename = false;
let failCopy = false;
const filePort = {
  OpenMode: { READ_ONLY: fs.constants.O_RDONLY, READ_WRITE: fs.constants.O_RDWR },
  mkdirSync: fs.mkdirSync,
  lstatSync: fs.lstatSync,
  statSync: value => typeof value === 'number' ? fs.fstatSync(value) : fs.statSync(value),
  openSync: (name, flags) => ({ fd: fs.openSync(name, flags) }),
  closeSync: value => fs.closeSync(typeof value === 'number' ? value : value.fd),
  fsyncSync: fs.fsyncSync,
  unlinkSync: fs.unlinkSync,
  rmdirSync: fs.rmdirSync,
  renameSync: (source, target) => {
    if (failCatalogRename && source.endsWith('catalog.json.tmp')) {
      throw new Error('catalog publication interrupted');
    }
    if (failAssetRename && source.endsWith('.pending')) throw new Error('asset publication interrupted');
    fs.renameSync(source, target);
  },
  copyFile: async (fd, name) => {
    if (failCopy) {
      fs.writeFileSync(name, 'partial');
      throw new Error('copy interrupted');
    }
    fs.writeFileSync(name, fs.readFileSync(fd));
  },
};
class Storage {
  exists(name) { return fs.existsSync(name); }
  listDir(name) { return fs.readdirSync(name); }
  ensureDir(name) { fs.mkdirSync(name, { recursive: true }); }
  readText(name) { return fs.readFileSync(name, 'utf8'); }
  writeText(name, value) {
    this.ensureDir(path.dirname(name));
    fs.writeFileSync(name, value, 'utf8');
  }
}
const context = {
  fs: filePort,
  util: { generateRandomUUID: randomUUID },
  DataManagerStorage: Storage,
  parseJsonCompat: JSON.parse,
  stringifyJsonCompat: JSON.stringify,
};
const evaluate = (name, registrations) => {
  const text = fs.readFileSync(path.join(directory, name), 'utf8')
    .replace(/^import .*;\r?\n/gm, '')
    .replace(/^export /gm, '');
  const js = stripTypeScriptTypes(text, { mode: 'transform' });
  return runInNewContext(js + '\n' + registrations, context, { filename: name });
};
evaluate('ClassroomAssets.ets', 'Object.assign(globalThis, { ClassroomAssets, CLASSROOM_UUID });');
const Catalog = evaluate('ClassroomCatalog.ets', 'ClassroomCatalog;');

try {
  const store = new Catalog(temp);
  const currentSource = resolveInside('original-notes.txt');
  fs.writeFileSync(currentSource, 'Course study sheet');
  const physics = store.saveCourse('物理');
  const math = store.saveCourse('数学');
  const first = store.saveLesson(physics.id, '运动与力');
  const second = store.saveLesson(physics.id, '惯性');
  const other = store.attachMeeting('', 'legacy-meeting', '已有 Android 录音');
  assert.equal(store.attachMeeting('', 'legacy-meeting', '名称变化').id, other.id);
  assert.equal(store.attachMeeting(first.id, 'current-meeting', '').id, first.id);
  assert.equal(store.attachMeeting(first.id, 'current-meeting', '').id, first.id);
  assert.throws(() => store.attachMeeting(second.id, 'current-meeting', ''), /已关联其他课时/);
  assert.throws(() => store.attachMeeting(first.id, 'new-meeting', ''), /已有录音/);
  assert.throws(() => store.saveCourse('物理'), /已有同名课程/);

  store.saveNotes(first.id, '牛顿第一定律');
  store.saveNotes(physics.id, '进度安排');
  const lessonAsset = await store.importAsset(first.id, currentSource, '要点.txt', 'file');
  const sameTitle = await store.importAsset(first.id, currentSource, '要点.txt', 'file');
  assert.notEqual(lessonAsset.id, sameTitle.id);
  const courseAsset = await store.importAsset(physics.id, currentSource, '课程表.txt', 'file');
  const runId = randomUUID();
  store.addRun(physics.id, runId);
  store.addRun(physics.id, runId);
  assert.throws(() => store.assetPath(physics.id, lessonAsset), /所选资料已变化/);
  store.moveLesson(first.id, math.id);
  store.removeCourse(physics.id);

  const restored = new Catalog(temp);
  assert.equal(restored.getCourse(physics.id), undefined);
  assert.equal(restored.getLesson(first.id).courseId, math.id);
  assert.equal(restored.getLesson(first.id).meetingId, 'current-meeting');
  assert.equal(restored.getLesson(first.id).notes, '牛顿第一定律');
  assert.equal(restored.getLesson(second.id).courseId, '');
  assert.equal(restored.getLesson(other.id).meetingId, 'legacy-meeting');
  const preserved = restored.getLesson(physics.id);
  assert.equal(preserved.courseId, '');
  assert.equal(preserved.notes, '进度安排');
  assert.deepEqual([...preserved.runIds], [runId]);
  assert.equal(fs.readFileSync(restored.assetPath(physics.id, courseAsset), 'utf8'), 'Course study sheet');
  assert.equal(fs.readFileSync(restored.assetPath(first.id, lessonAsset), 'utf8'), 'Course study sheet');
  console.log('PASS stable meeting ownership, course moves, legacy recordings, notes, same-name files, and preserved results');

  failCatalogRename = true;
  assert.throws(() => restored.moveLesson(first.id, ''), /catalog publication interrupted/);
  failCatalogRename = false;
  assert.equal(new Catalog(temp).getLesson(first.id).courseId, math.id);

  failAssetRename = true;
  await assert.rejects(restored.importAsset(first.id, currentSource, '可恢复.txt', 'file'), /asset publication interrupted/);
  failAssetRename = false;
  const reopened = new Catalog(temp);
  const recoveredAssets = reopened.getLesson(first.id).assets;
  assert.equal(recoveredAssets.filter(item => item.name === '可恢复.txt').length, 1);
  assert.equal(reopened.getLesson(first.id).assets.filter(item => item.name === '可恢复.txt').length, 1);

  failCopy = true;
  await assert.rejects(reopened.importAsset(first.id, currentSource, '失败稿.txt', 'file'), /copy interrupted/);
  failCopy = false;
  assert.equal(reopened.getLesson(first.id).assets.some(item => item.name === '失败稿.txt'), false);
  assert.equal(fs.readdirSync(resolveInside('classroom/assets/' + first.id)).some(name => name.endsWith('.pending')), false);
  reopened.removeAsset(first.id, lessonAsset);
  assert.deepEqual([...reopened.getLesson(first.id).assets.map(item => item.name)].sort(), ['可恢复.txt', '要点.txt']);
  console.log('PASS interrupted catalog replacement, complete import replay, incomplete import rollback, and removal');
} finally {
  const target = fs.realpathSync(temp);
  if (path.dirname(target) === fs.realpathSync(os.tmpdir()) && path.basename(target).startsWith('classroom-catalog-')) {
    fs.rmSync(target, { recursive: true, force: true });
  }
}

const classroomSource = fs.readFileSync(path.join(directory, 'ClassroomContent.ets'), 'utf8');
const pickerAction = classroomSource.match(/^  private async chooseAsset\([^]*?^  \}/m)?.[0];
assert.ok(pickerAction);
const pickerEvents = [];
const pickerPath = '/data/user/0/test/files/codex-pick/codex-42.upload';
const Host = runInNewContext(stripTypeScriptTypes('class Host { ' + pickerAction + ' }; Host'), {
  CodexPickers: { pickDocument: async kind => {
    assert.equal(kind, 'file');
    return { v: 1, status: 'done', value: pickerPath, name: '讲义.txt' };
  } },
  fs: { unlinkSync: source => pickerEvents.push(['release', source]) },
  showToastSafely() {}
});
const picker = Object.assign(new Host(), {
  alive: true, ownerId: () => 'current-course', perform: async action => action(),
  context: () => ({ cacheDir: '/data/user/0/test/cache' }),
  store: () => ({ importAsset: async (...args) => pickerEvents.push(['import', ...args]) }),
  refresh: () => pickerEvents.push(['refresh'])
});
await picker.chooseAsset('file');
assert.deepEqual(pickerEvents, [
  ['import', 'current-course', pickerPath, '讲义.txt', 'file'], ['refresh'], ['release', pickerPath]
]);
console.log('PASS classroom uses and releases the native document picker staging file');
