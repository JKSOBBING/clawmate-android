import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import vm from 'node:vm';

function read(path, bindings, names) {
  const file = new URL('../../entry/src/main/ets/' + path, import.meta.url);
  const source = readFileSync(file, 'utf8').replace(/^import[\s\S]*?from ['"][^'"]+['"];?\s*/gm, '').replace(/^export /gm, '');
  return vm.runInNewContext(stripTypeScriptTypes(source) + '\n({' + names.join(',') + '})', bindings);
}

const { summaryTextChunks } = read('utils/recording/RecordingSummaryText.ets', {}, ['summaryTextChunks']);
const record = {
  id: 'a'.repeat(32), title: '录音样本', status: 'ready', transcription_complete: true,
  document: { revision: 4, source_hash: 'b'.repeat(64), transcript: '选择范围内文字。'.repeat(1900),
    segments: [{ text: '选择范围内文字。' }], audio_id: 'private-audio-id' },
  summary: { text: '旧纪要', source: 'local', source_hash: 'c'.repeat(64) }
};
let authorized = true;
let allowPrivacy = true;
let approve = true;
let current = record;
let calls = [];
let onCompletion = () => {};
const { RecordingSummaryFlow, canSummarizeRecording } = read('pages/recording/RecordingSummaryFlow.ets', {
  summaryTextChunks, RECORDING_SUMMARY_SYSTEM: '仅按审批的文字整理记录',
  CloudModelClient: class {
    cancelActiveRequests() {}
    async chatCompletion(options) {
      assert.equal(options.logResponseContent, false);
      assert.equal(options.baseUrl, 'https://planner.example');
      assert.equal(options.messages.length, 2);
      const text = options.messages[1].content;
      assert.doesNotMatch(text, /private-audio-id/);
      calls.push(['network', text]);
      onCompletion();
      return { content: '{"title":"摘要","overview":"已核对"}', finishReason: 'stop' };
    }
  },
  parseRecordingSummary(response, _model, logContent) {
    assert.equal(logContent, false);
    return JSON.parse(response);
  },
  AiServiceAccess: { requireAllowed() { if (!authorized) throw new Error('授权已撤回'); } },
  PrivacyConsent: { requireAccepted() {} },
  PrivacyConsentDialog: { async show() { calls.push(['privacy']); return allowPrivacy; } },
  CodexConfirm: { async ask(_ui, title, body) {
    assert.match(body, /Planner：https:\/\/planner.example/);
    assert.match(body, /发送此录音的转写文字/);
    calls.push(['confirm', title]);
    return approve;
  } },
  recordingPlannerOptions: () => ({ baseUrl: 'https://planner.example', apiKey: 'test-key', model: 'fixture' })
}, ['RecordingSummaryFlow', 'canSummarizeRecording']);

const api = {
  async request(operation, args) { assert.equal(args.id, record.id); calls.push([operation]); return current; },
  async saveCloudRecordingSummary(id, input) {
    assert.equal(id, record.id);
    assert.equal(input.base_revision, record.document.revision);
    assert.equal(input.source_hash, record.document.source_hash);
    assert.equal(input.expected_text, '旧纪要');
    assert.equal(input.expected_source, 'local');
    calls.push(['saved']);
    return current;
  }
};
const flow = new RecordingSummaryFlow();
const cloud = { source: 'cloud', automatic: true, ensureCurrent() {} };
assert.equal(canSummarizeRecording(record), true);
assert.equal(canSummarizeRecording({ ...record, transcription_complete: false }), false);
assert.equal(canSummarizeRecording({ ...record, document: { ...record.document, segments: [{ text: ' ' }] } }), false);
approve = false;
assert.equal(await flow.generate({}, api, record, cloud), 'cancelled');
assert.deepEqual(calls.map(call => call[0]), ['meeting', 'privacy', 'confirm']);
assert.match(calls[2][1], /转写完成/);
approve = true;
allowPrivacy = false;
calls = [];
assert.equal(await flow.generate({}, api, record, cloud), 'cancelled');
assert.deepEqual(calls.map(call => call[0]), ['meeting', 'privacy']);
allowPrivacy = true;
calls = [];
assert.equal(await flow.generate({}, api, { ...record, summary: { text: '已整理', source_hash: record.document.source_hash } }, cloud), 'cancelled');
assert.deepEqual(calls, []);

assert.equal(await flow.generate({}, api, record, cloud), 'saved');
const uploads = calls.filter(call => call[0] === 'network').map(call => call[1]);
const transcriptParts = uploads.filter(part => part.startsWith('录音转写资料：\n'));
assert.equal(transcriptParts.length, 3);
assert.ok(transcriptParts.every(part => part.length <= 6010));
assert.equal(calls.at(-1)[0], 'saved');

calls = [];
onCompletion = () => { authorized = false; };
await assert.rejects(() => flow.generate({}, api, record, cloud), /授权已撤回/);
assert.equal(calls.filter(call => call[0] === 'network').length, 1);
assert.equal(calls.some(call => call[0] === 'saved'), false);
authorized = true;
onCompletion = () => {};
current = { ...record, document: { ...record.document, revision: 5 } };
calls = [];
await assert.rejects(() => flow.generate({}, api, record, cloud), /转写或摘要已更新/);
assert.deepEqual(calls.map(call => call[0]), ['meeting']);
current = record;
authorized = false;
calls = [];
assert.equal(await flow.generate({}, api, record, { ...cloud, source: 'local' }), 'queued');
assert.deepEqual(calls.map(call => call[0]), ['meeting', 'summary']);
console.log('PASS recording summary gates Planner on current consent, bounds transcript chunks, and keeps local requests on device');
