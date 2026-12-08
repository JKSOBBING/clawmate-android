import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { stripTypeScriptTypes } from 'node:module';
import { fileURLToPath } from 'node:url';
import { runInNewContext } from 'node:vm';

const ets = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../entry/src/main/ets');
function load(file, names, scope = {}) {
  const code = stripTypeScriptTypes(fs.readFileSync(path.join(ets, file), 'utf8'), { mode: 'strip' })
    .replace(/^import [\s\S]*? from '[^']+';$/gm, '').replace(/^export /gm, '');
  return runInNewContext(`${code}\n({ ${names.join(', ')} })`, scope, { filename: file });
}

const budget = load('utils/CodexRequestBudget.ets', ['codexUtf8Bytes', 'codexUtf8Excerpt']);
const dates = load('utils/DateUtils.ets', ['currentLocalDateKey']);
const parse = load('datamanager/ModelJsonResponse.ets', ['parseModelJsonObject'], { ArkJSON: JSON });
const searchModule = load('datamanager/MemorySemanticSearch.ets', ['MemorySemanticSearch', 'memoryEventText'], {
  ...budget, ...dates, ...parse, DOMAIN_KEYS: ['eat', 'wear', 'live', 'travel', 'work', 'other']
});
const { MemoryQuery } = load('platform/MemoryQuery.ets', ['MemoryQuery']);
const { MEMORY_SEARCH_TOOL, MemorySearchTool, parseMemorySearchArguments } = load('datamanager/MemorySearchTool.ets',
  ['MEMORY_SEARCH_TOOL', 'MemorySearchTool', 'parseMemorySearchArguments'], { ...budget, ...searchModule, MemoryQuery });

const options = { baseUrl: 'https://authorized.example/v1', apiKey: 'test-key', model: 'authorized-model', messages: [] };
const plan = (queries, broad = []) => ({ queries, broad_domains: broad });
const event = (id, fact, extra = {}) => ({
  event_id: id, event_date: '2026-11-30', summary: fact, normalized_fact: fact,
  sources: ['微信'], source_state_file: '/raw/private.md', source_refs: ['file://private/source#1'],
  image_paths: ['/secret/photo.jpg'], todo: { type: '', deadline: '', text: '' }, ...extra
});

function scenario(replies, eventsForQuery, opts = {}) {
  const queries = [];
  const calls = [];
  const facade = {
    hasBuiltIndexes: () => opts.indexed !== false,
    queryIndexedEvents(filter) {
      queries.push(JSON.parse(JSON.stringify(filter)));
      const events = eventsForQuery(filter);
      return { events, total_events: events.length, events_truncated: false };
    },
  };
  const client = { async chatCompletion(request) {
    calls.push(request);
    const next = replies.shift();
    if (next instanceof Error) throw next;
    if (typeof next === 'function') return next();
    assert.notEqual(next, undefined, 'unexpected external call');
    return { content: JSON.stringify(next), finishReason: 'stop' };
  } };
  return { queries, calls, search: new searchModule.MemorySemanticSearch(facade, client, options, opts.ensure || (() => {})) };
}

const first = event('stable-1', '和父亲讨论咖啡', { subjects: [{ id: 'person:father', name: '王爸爸', relation: '父亲' }] });
const second = event('stable-2', '拿铁是之前点过的饮品');
const third = event('stable-3', '曾计划周四去咖啡店', { calendar: {}, todo: { type: 'plan', deadline: '2026-12-03', text: '去咖啡店' } });

const semantic = scenario([plan([{ keywords: ['咖啡', '  饮品  '], domains: ['eat'] }, { keywords: ['拿铁'] }], ['eat']),
  { selected_ids: ['candidate-3', 'candidate-1', 'candidate-1'] }], (filter) => filter.keywords.length ? [first, second] : [third]);
const evidence = new Map();
MemoryQuery.response({ events: [first], events_truncated: false, total_events: 1 }, evidence);
const reply = await MemorySearchTool.execute(semantic.search, JSON.stringify({ query: '以前聊过什么喝的', start_date: '2026-11-01',
  end_date: '2026-12-07' }), evidence);
const result = JSON.parse(reply);
assert.equal(result.mode, 'semantic');
assert.deepEqual(semantic.queries.map((filter) => filter.keywords), [['咖啡', '饮品'], ['拿铁'], []]);
assert.ok(semantic.queries.every((filter) => filter.startDate === '2026-11-01' && filter.endDate === '2026-12-07'));
assert.equal(result.events[0].evidence_ref, 'E2');
assert.match(result.events[0].summary, /日历计划.*2026-12-03/);
assert.equal(result.events[1].evidence_ref, 'E1');
assert.match(result.events[1].summary, /王爸爸.*父亲/);
assert.equal(result.events.length, 2);
assert.equal(MemoryQuery.citedSources('提到了咖啡 [E1] 和计划 [E2]。', [reply]).length, 2);
assert.ok(semantic.calls.every((call) => call.baseUrl === options.baseUrl && call.model === options.model &&
  !call.logResponseContent && call.readTimeout === 20000 && !call.tools));
const rankInput = semantic.calls[1].messages[1].content;
assert.deepEqual(JSON.parse(rankInput).candidates.map((item) => item.id), ['candidate-1', 'candidate-2', 'candidate-3']);
for (const forbidden of ['/raw/private.md', 'file://private', 'image_paths', 'stable-1', '/secret/photo.jpg', 'person:father']) {
  assert.ok(!reply.includes(forbidden) && !rankInput.includes(forbidden), forbidden);
}

const filtered = scenario([new Error('planner offline')], () => [first]);
const fixed = JSON.parse(await MemorySearchTool.execute(filtered.search,
  JSON.stringify({ query: '看父亲说过的咖啡', keywords: ['咖啡'], subject_ids: ['person:father'], month: '2026-11', limit: 1 }), new Map()));
assert.equal(fixed.mode, 'index_fallback');
assert.equal(filtered.queries.length, 1);
assert.equal(filtered.queries[0].month, '2026-11');
assert.deepEqual(filtered.queries[0].keywords, ['咖啡']);
assert.deepEqual(filtered.queries[0].subjectIds, ['person:father']);
assert.equal(filtered.calls.length, 1);
assert.throws(() => parseMemorySearchArguments('{"query":"x","subject_ids":["../secret"]}'), /subject_ids/);
assert.throws(() => parseMemorySearchArguments('{"query":"x","date":"2026-11-30","month":"2026-11"}'), /日期条件冲突/);

const fabricated = scenario([plan([{ keywords: ['咖啡'] }]), { selected_ids: ['elsewhere'] }], () => [first]);
const fallback = JSON.parse(await MemorySearchTool.execute(fabricated.search, '{"query":"咖啡"}', new Map()));
assert.equal(fallback.mode, 'index_fallback');
assert.equal(fallback.events[0].event_id, 0);
assert.match(fallback.events[0].summary, /和父亲讨论咖啡/);

let authorized = true;
const searching = scenario([plan([{ keywords: ['咖啡'] }]), () => {
  authorized = false;
  return { content: '{"selected_ids":["candidate-1"]}', finishReason: 'stop' };
}], () => [first], { ensure: () => { if (!authorized) throw new Error('revoked'); } });
const cancelledEvidence = new Map();
await assert.rejects(MemorySearchTool.execute(searching.search, '{"query":"咖啡"}', cancelledEvidence), /revoked/);
assert.equal(cancelledEvidence.size, 0);

const unbuilt = scenario([], () => assert.fail('must never query an unbuilt index'), { indexed: false });
assert.equal(JSON.parse(await MemorySearchTool.execute(unbuilt.search, '{"query":"咖啡"}', new Map())).mode, 'unavailable');
assert.equal(unbuilt.calls.length, 0);

const empty = scenario([], () => assert.fail('chitchat should not read broad local records'));
for (const greeting of ['你好！', '谢谢你', '小C，在吗？', ' 早安 ', 'Hi!']) {
  const companion = await empty.search.searchConversation(greeting, '此前谈过很私密的内容');
  assert.equal(MemorySearchTool.conversationContext(companion), '');
}
assert.equal(empty.calls.length, 0);
const substantive = scenario([plan([])], () => assert.fail('no recall expected when the plan is empty'));
await substantive.search.searchConversation('早安，我之前预约了哪天？', '旧话题'.repeat(2000));
const background = JSON.parse(substantive.calls[0].messages[1].content);
assert.equal(background.current_message, '早安，我之前预约了哪天？');
assert.ok(budget.codexUtf8Bytes(background.conversation_background) <= 3600);
assert.equal(MemorySearchTool.conversationContext({ events: [first], mode: 'index_fallback', truncated: false, notice: '' }), '');

const broad = Array.from({ length: 80 }, (_, i) => event('long-' + i, '大段旧记录'.repeat(180)));
const bounded = scenario([plan([{ keywords: ['咖啡'] }, { keywords: ['饮品'] }], ['eat']), { selected_ids: [] }],
  (filter) => filter.keywords[0] === '咖啡' ? broad.slice(0, 22) : filter.keywords[0] === '饮品' ? broad.slice(22, 44) : broad.slice(44));
await MemorySearchTool.execute(bounded.search, '{"query":"咖啡"}', new Map());
const boundedInput = bounded.calls[1].messages[1].content;
assert.ok(budget.codexUtf8Bytes(boundedInput) <= 22000 && JSON.parse(boundedInput).candidates.length <= 48);
const many = MemorySearchTool.response({ events: broad, mode: 'semantic', truncated: false, notice: 'normal' }, new Map(), 6);
assert.ok(many.length <= 3500 && budget.codexUtf8Bytes(many) <= 10000);
assert.ok(JSON.parse(many).truncated && JSON.parse(many).events.length >= 1);

const { SharedAgent } = load('platform/SharedAgent.ets', ['SharedAgent'], { MemoryQuery, MemorySearchTool, MEMORY_SEARCH_TOOL,
  PersonalSources: { definition(source) { return { function: { name: `query_${source}` } }; } } });
const call = (name) => ({ id: name, type: 'function', function: { name, arguments: '{}' } });
const modelReplies = [{ content: '', toolCalls: [call('search_memory'), call('query_events')] }, { content: 'ok', toolCalls: [] }];
const toolOptions = { ...options, messages: [] };
const mockClient = { async chatCompletionStream() { return modelReplies.shift(); } };
await SharedAgent.run(mockClient, toolOptions, () => '{"query":true}', () => true, () => {}, () => {}, undefined,
  { maxTurns: 2, maxQueries: 2, maxDelegations: 1 }, undefined, undefined, undefined, async () => '{"semantic":true}');
assert.ok(toolOptions.tools.some((tool) => tool.function.name === 'search_memory'));
assert.ok(toolOptions.messages.some((message) => message.role === 'tool' && message.content === '{"semantic":true}'));
const noSemantic = { ...options, messages: [] };
await SharedAgent.run({ async chatCompletionStream() { return { toolCalls: [] }; } }, noSemantic,
  () => '{}', () => true, () => {}, () => {}, undefined, { maxTurns: 1, maxQueries: 1, maxDelegations: 1 });
assert.ok(!noSemantic.tools.some((tool) => tool.function.name === 'search_memory'));

console.log('PASS semantic recall, bounded ranking, filters, local provenance, cancellation, companion and tool registration');
