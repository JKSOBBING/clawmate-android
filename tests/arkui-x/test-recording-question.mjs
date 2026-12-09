import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const root = new URL('../../entry/src/main/ets/', import.meta.url);
function load(path, names, ports = {}) {
  const text = readFileSync(new URL(path, root), 'utf8')
    .replace(/^import[\s\S]*?from ['"][^'"]+['"];?\s*/gm, '')
    .replace(/^export /gm, '');
  return runInNewContext(stripTypeScriptTypes(text) + '\n({' + names.join(',') + '})', ports);
}

const dates = load('utils/DateUtils.ets', ['formatLocalDateKey', 'offsetLocalDate', 'padDatePart']);
const calendar = load('pages/recording/RecordingCalendar.ets',
  ['recordingDateRange', 'recordingCalendarWeeks', 'recordingDayKey', 'shiftRecordingCalendar'], dates);
const range = calendar.recordingDateRange('2026-12-08', '2026-12-08');
assert.equal(range.since, new Date(2026, 11, 8).toISOString());
assert.equal(range.until, new Date(2026, 11, 9).toISOString());
assert.equal(calendar.recordingDayKey('2026-12-08T23:45:00'), '2026-12-08');
assert.equal(calendar.recordingDateRange('2026-02-30', '2026-03-01'), null);
assert.equal(calendar.recordingDateRange('2026-12-09', '2026-12-08'), null);
const anchor = new Date(2026, 11, 8).getTime();
const weeks = calendar.recordingCalendarWeeks(anchor, true);
assert.equal(weeks[0].days[0].key, '2026-11-30');
assert.equal(weeks.at(-1).days[6].key, '2027-01-03');
assert.equal(dates.formatLocalDateKey(new Date(calendar.shiftRecordingCalendar(anchor, true, 1))), '2027-01-01');
console.log('PASS recording calendar local day bounds, leading and trailing dates, and year rollover');

function harness(answer = { answer: '交付日期待定 [R1]。', sources: ['R1'] }) {
  const requests = [], localReads = [];
  let consent = true, endpoint = 'https://planner.example.test';
  const { RecordingQuestion, recordingPlannerOptions } = load('pages/recording/RecordingQuestion.ets',
    ['RecordingQuestion', 'recordingPlannerOptions'], {
      ...dates, recordingDateRange: calendar.recordingDateRange, parseModelJsonObject: JSON.parse,
      AppStorage: { get: key => key === 'cloudPlannerBaseUrl' ? endpoint : 'fixture' },
      InstalledModels: { key: () => 'test-key' }, validatePlanner() {},
      AiServiceAccess: { requireAllowed() {} },
      PrivacyConsent: { requireAccepted() { if (!consent) throw Error('已撤回授权'); } },
      CloudModelClient: class {
        cancelActiveRequests() {}
        async chatCompletion(options) {
          const value = JSON.parse(options.messages[1].content);
          requests.push(value);
          return { content: JSON.stringify(value.recordings ? answer :
            { keywords: ['课程', '项目', '课程'], start: '2026-09-01', end: '2026-09-30' }) };
        }
      }
    });
  const fixtureId = '0123456789abcdef0123456789abcdef';
  const api = {
    async request(name, { query }) {
      assert.equal(name, 'history');
      localReads.push({ ...query });
      return { items: [{ id: fixtureId, title: '项目课程', created: '2026-12-08' }], total: 1 };
    },
    async recordingContext(ids) {
      assert.deepEqual([...ids], [fixtureId]);
      return { items: [
        { id: 'foreign-private-id', title: '其他私密来源', text: '不可读文字' },
        { id: fixtureId, title: '项目课程', created: '2026-12-08', text: '交付日期待定。' }
      ] };
    }
  };
  return { requests, localReads, api, fixtureId, service: new RecordingQuestion(), recordingPlannerOptions,
    revoke: () => { consent = false; }, changeEndpoint: () => { endpoint = 'https://changed.example.test'; } };
}

function ask(fixture) {
  return fixture.service.ask(fixture.api, '这门课程提到了哪些交付？',
    { view: 'all', day: '2026-12-08', label: '全部录音' }, fixture.recordingPlannerOptions(), () => {});
}

const fixture = harness();
const result = await ask(fixture);
assert.equal(result.sources[0].id, fixture.fixtureId);
assert.equal(fixture.localReads.length, 2);
assert.ok(fixture.localReads.every(read => read.since === range.since && read.until === range.until));
assert.deepEqual(fixture.requests[1].recordings, [{ ref: 'R1', title: '项目课程', date: '2026-12-08', excerpt: '交付日期待定。' }]);
assert.equal(JSON.stringify(fixture.requests).includes(fixture.fixtureId), false);
const invalid = harness({ answer: '未经提供的出处 [R9]', sources: ['R9'] });
await assert.rejects(ask(invalid), /引用无效/);
console.log('PASS explicitly chosen dates win over model dates and only verified local sources are linked');

for (const interrupt of [value => value.service.cancel(), value => value.revoke(), value => value.changeEndpoint()]) {
  const pending = harness();
  const context = pending.api.recordingContext;
  pending.api.recordingContext = async ids => {
    const prepared = await context(ids);
    interrupt(pending);
    return prepared;
  };
  await assert.rejects(ask(pending), /停止|撤回|配置已变化/);
  assert.equal(pending.requests.length, 1);
}
console.log('PASS a stopped, revoked, or reconfigured query never sends prepared recording text');
