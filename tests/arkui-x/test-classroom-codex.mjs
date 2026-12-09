import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import vm from 'node:vm';

function load(path, bindings, names) {
  const file = new URL('../../entry/src/main/ets/' + path, import.meta.url);
  const program = stripTypeScriptTypes(readFileSync(file, 'utf8')
    .replace(/^import[\s\S]*?from ['"][^'"]+['"];?\s*/gm, '')
    .replace(/^export /gm, ''));
  return vm.runInNewContext(program + '\n({' + names.join(',') + '})', bindings);
}

const budget = load('utils/CodexRequestBudget.ets', {}, ['codexUtf8Bytes']);
const materials = load('pages/recording/classroom/ClassroomCodexMaterials.ets', budget,
  ['classroomCodexScope', 'classroomReceiptSession', 'prepareClassroomCodexDraft']);
const exam = { id: 'file-exam', name: '试卷.pdf', size: 1234, extension: 'pdf' };
const second = { ...exam, id: 'file-exam-2' };
const lessons = [
  { id: 'lesson-1', courseId: 'math', title: '线性代数第一课', meetingId: 'meeting-1', notes: '矩阵', assets: [exam], runIds: [] },
  { id: 'lesson-2', courseId: 'math', title: '线性代数第二课', meetingId: 'meeting-2', notes: '行列式', assets: [second], runIds: [] },
  { id: 'foreign', courseId: 'history', title: '其他课程', meetingId: 'unrelated', notes: '此课资料不发送', assets: [], runIds: [] }
];
const catalog = {
  getLesson: id => lessons.find(row => row.id === id),
  getCourse: id => id === 'math' ? { id, name: '线性代数', notes: '课堂提示', assets: [], runIds: ['existing-run'] } : undefined,
  listLessons: id => lessons.filter(row => row.courseId === id)
};
const course = materials.classroomCodexScope(catalog, 'math', '');
assert.equal(course.runIds[0], 'existing-run');
assert.equal(materials.classroomCodexScope(catalog, 'math', 'foreign'), undefined);
assert.equal(materials.classroomCodexScope(catalog, 'math', 'lesson-1').materials.length, 3);
assert.equal(course.materials.filter(item => item.ownerId === 'foreign').length, 0);

const lookups = [];
const readMeeting = async id => {
  lookups.push(id);
  return { id, document: { segments: [{ text: '这里有转写', speaker: 'teacher', start: 83 }],
    speaker_names: { teacher: '老师' }, transcript: '', revision: 4 } };
};
const chosen = ['lesson-1:asset:file-exam', 'lesson-2:asset:file-exam-2', 'lesson-2:transcript'];
const draft = await materials.prepareClassroomCodexDraft(course, chosen, 'examReview', readMeeting, () => {});
assert.match(draft.selection.manifest, /attachment-01.pdf/);
assert.match(draft.selection.manifest, /attachment-02.pdf/);
assert.match(draft.selection.manifest, /\[1:23\] 老师：这里有转写/);
assert.doesNotMatch(draft.selection.manifest, /课堂提示|此课资料不发送|## .*笔记/);
assert.match(draft.task, /真题分析/);
assert.doesNotMatch(draft.preview, /这里有转写/);
assert.deepEqual(lookups, ['meeting-2']);
assert.deepEqual(Array.from(draft.selection.files, file => file.id), ['file-exam', 'file-exam-2']);
await assert.rejects(() => materials.prepareClassroomCodexDraft(course, ['foreign:transcript'], 'keyPoints', readMeeting, () => {}), /仍在此课程/);
await assert.rejects(() => materials.prepareClassroomCodexDraft(course, Array(2).fill(chosen[0]), 'keyPoints', readMeeting, () => {}), /仍在此课程/);
await assert.rejects(() => materials.prepareClassroomCodexDraft(course, ['lesson-2:transcript'], 'keyPoints',
  async () => ({ id: 'wrong', document: {} }), () => {}), /无法读取所选转写/);
const oversized = { ...course, materials: [{ key: 'big', label: '大附件', ownerId: 'math', kind: 'asset',
  asset: { ...exam, size: 48 * 1024 * 1024 } }] };
await assert.rejects(() => materials.prepareClassroomCodexDraft(oversized, ['big'], 'keyPoints', readMeeting, () => {}), /48 MiB/);
console.log('PASS classroom scope, exact selections, transcript attribution, distinct file names, and package bounds');

let events = [];
let approve = true;
let authorized = true;
const { delegateClassroom } = load('pages/recording/classroom/ClassroomCodexDelegate.ets', {
  ...materials,
  AiServiceAccess: { requireAllowed() { if (!authorized) throw new Error('revoked'); } },
  PrivacyConsent: { requireAccepted() {} },
  PrivacyConsentDialog: { async show() { events.push('privacy'); return true; } },
  CodexConfirm: { async ask(_ui, title, description) {
    assert.equal(title, '确认发送课堂资料');
    assert.match(description, /唯一目标.*项目/);
    assert.match(description, /线性代数第二课 · 转写/);
    events.push('approval'); return approve;
  } },
  pickCodexChatTarget: async () => ({ connectionId: 'pc', workspaceId: 'app', fromDefault: true }),
  validateConfiguredCodexTarget: async () => ({ origin: 'https://pc.example', label: '唯一目标 · 项目' }),
  CodexDelegationReceipt: {
    async reserveClassroom(value, guard) {
      guard();
      assert.equal(value.expectedOrigin, 'https://pc.example');
      assert.equal(value.sessionId, 'classroom-math');
      assert.equal(value.classroomSelection.files.length, 2);
      events.push('reserve');
      return 'reserved-id';
    },
    async start(id, owner) {
      assert.equal(id, 'reserved-id');
      assert.equal(owner, 'classroom-math');
      events.push('start');
      return true;
    },
    async forget(id, owner) { events.push('forget'); assert.equal(owner, 'classroom-math'); assert.equal(id, 'reserved-id'); return true; }
  }
}, ['delegateClassroom']);
const action = { scope: course, selection: chosen, purpose: 'examReview', loadMeeting: readMeeting, ensureCurrent() {},
  record(id) { assert.equal(id, 'reserved-id'); events.push('saved'); } };
assert.equal(await delegateClassroom({}, action), true);
assert.deepEqual(events, ['privacy', 'approval', 'reserve', 'saved', 'start']);
events = [];
approve = false;
assert.equal(await delegateClassroom({}, action), false);
assert.deepEqual(events, ['privacy', 'approval']);
events = [];
approve = true;
await assert.rejects(() => delegateClassroom({}, { ...action, record() { throw new Error('storage blocked'); } }), /storage blocked/);
assert.deepEqual(events, ['privacy', 'approval', 'reserve', 'forget']);
events = [];
await assert.rejects(() => delegateClassroom({}, { ...action, record() { events.push('saved'); authorized = false; } }), /revoked/);
assert.deepEqual(events, ['privacy', 'approval', 'reserve', 'saved']);
console.log('PASS default target confirmation, stored owner-bound receipts, and fail-closed authorization before upload');
