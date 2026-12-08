// Checks for the archived Codex tool: argument validation and result bounding.
//
// The tool shapes what the cloud model may ask for and what it gets back, so the risky
// properties are all negative ones: the model must not be able to smuggle extra fields,
// a foreign run id, or an unbounded answer.
//
// Run: node tests/arkui-x/verify-codex-tool.mjs   (Node 24, uses stripTypeScriptTypes)
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const here = path.dirname(fileURLToPath(import.meta.url));
const source = path.join(here, '../../entry/src/main/ets/platform/CodexTool.ets');
const code = stripTypeScriptTypes(fs.readFileSync(source, 'utf8'), { mode: 'strip' });

// The module only imports the ArkTS JSON alias; map it to the host implementation.
const body = code
  .replace("import { JSON as ArkJSON } from '@kit.ArkTS';", '')
  .replace("import { CloudChatToolDefinition } from '../utils/CloudModelClient';", '')
  .replaceAll('ArkJSON', 'JSON');
const module = await import('data:text/javascript;base64,' + Buffer.from(body).toString('base64'));

let passed = 0;
const check = (name, run) => { run(); console.log('PASS ' + name); passed += 1; };
const throws = (fn, pattern) => assert.throws(fn, pattern);

check('a minimal task is accepted and trimmed', () => {
  const request = module.parseCodexTaskArguments(JSON.stringify({ task: '  做个报告  ' }));
  assert.equal(request.task, '做个报告');
  assert.equal(request.continueRunId, '');
});

check('a valid continuation run id is accepted', () => {
  const id = '123e4567-e89b-42d3-a456-426614174000';
  const request = module.parseCodexTaskArguments(JSON.stringify({ task: '改一下', continue_run_id: id }));
  assert.equal(request.continueRunId, id);
});

check('unknown fields are refused', () => {
  throws(() => module.parseCodexTaskArguments(JSON.stringify({ task: 'x', workspaceId: '/etc' })), /不接受参数/);
});

check('the model cannot choose a connection, path or permission', () => {
  for (const field of ['origin', 'token', 'workspace', 'path', 'mode', 'approvalMode', 'connectionId']) {
    throws(() => module.parseCodexTaskArguments(JSON.stringify({ task: 'x', [field]: 'y' })), /不接受参数/);
  }
});

check('an over-long task is refused', () => {
  throws(() => module.parseCodexTaskArguments(JSON.stringify({ task: 'x'.repeat(20_001) })), /task/);
});

check('a non-run-id continuation is refused', () => {
  throws(() => module.parseCodexTaskArguments(JSON.stringify({ task: 'x', continue_run_id: '../etc' })), /continue_run_id/);
  throws(() => module.parseCodexTaskArguments(JSON.stringify({ task: 'x', continue_run_id: 'short' })), /continue_run_id/);
});

check('malformed arguments do not throw an untyped error', () => {
  throws(() => module.parseCodexTaskArguments('not json'), /JSON/);
  throws(() => module.parseCodexTaskArguments('[]'), /对象/);
  throws(() => module.parseCodexTaskArguments('null'), /对象/);
});

const outcome = (over = {}) => ({
  ok: true, status: 'completed', runId: 'r1', computer: 'pc', answer: 'ok',
  files: [], receivedIds: [], error: '', ...over,
});

check('a small result fits and reports no truncation', () => {
  const payload = JSON.parse(module.codexTaskToolPayload(outcome()));
  assert.equal(payload.ok, true);
  assert.equal(payload.truncated, false);
  assert.equal(payload.summary, 'ok');
});

check('a long answer is truncated under the tool budget', () => {
  const text = module.codexTaskToolPayload(outcome({ answer: '啊'.repeat(120_000) }));
  assert.ok(text.length <= 3900, `payload was ${text.length} characters`);
  assert.equal(JSON.parse(text).truncated, true);
});

check('many files are truncated under the tool budget', () => {
  const files = Array.from({ length: 200 }, (_, i) => ({ id: 'f' + i, name: 'file-' + i + '.txt', mimeType: 'text/plain' }));
  const text = module.codexTaskToolPayload(outcome({ files, receivedIds: files.map(f => f.id) }));
  assert.ok(text.length <= 3900, `payload was ${text.length} characters`);
  const payload = JSON.parse(text);
  assert.equal(payload.file_count, 200);
  assert.equal(payload.received_count, 200);
  assert.equal(payload.truncated, true);
});

check('the payload never carries a token, path or file body', () => {
  const text = module.codexTaskToolPayload(outcome({
    answer: 'ok',
    files: [{ id: 'f1', name: 'report.pdf', mimeType: 'application/pdf' }],
    receivedIds: ['f1'],
  }));
  for (const secret of ['token', 'Bearer', '/home/', 'C:\\', 'BEGIN CERTIFICATE']) {
    assert.ok(!text.includes(secret), `payload leaked ${secret}`);
  }
});

check('saved_on_phone reflects what actually arrived', () => {
  const files = [{ id: 'f1', name: 'a.txt', mimeType: 'text/plain' }, { id: 'f2', name: 'b.txt', mimeType: 'text/plain' }];
  const payload = JSON.parse(module.codexTaskToolPayload(outcome({ files, receivedIds: ['f1'] })));
  assert.equal(payload.files.find(f => f.id === 'f1').saved_on_phone, true);
  assert.equal(payload.files.find(f => f.id === 'f2').saved_on_phone, false);
});

check('the definition exposes exactly two bounded parameters', () => {
  const definition = module.runCodexTaskDefinition();
  assert.equal(definition.type, 'function');
  assert.equal(definition.function.name, 'run_codex_task');
  assert.deepEqual(definition.function.parameters.required, ['task']);
  assert.equal(definition.function.parameters.additionalProperties, false);
  assert.deepEqual(Object.keys(definition.function.parameters.properties).sort(), ['continue_run_id', 'task']);
});

check('a disconnected run is described as unknown, never as failed', () => {
  const message = module.codexTerminalMessage(JSON.stringify({ status: 'disconnected' }));
  assert.match(message, /同步/);
  assert.match(message, /重复下发/);
});

check('a cancelled run is described as cancelled', () => {
  for (const status of ['cancelled', 'rejected', 'invalid_arguments']) {
    assert.match(module.codexTerminalMessage(JSON.stringify({ status })), /取消/);
  }
});

check('a successful run has no terminal override', () => {
  assert.equal(module.codexTerminalMessage(JSON.stringify({ status: 'completed' })), null);
});

check('a delegation budget is separate from the memory-query budget', () => {
  // SharedAgent mixes the model's tools, so a slow delegation must not eat the allowance
  // for memory queries. The budgets are read from source: importing SharedAgent would drag
  // in the cloud client, which this check deliberately does not exercise.
  const agent = fs.readFileSync(path.join(here, '../../entry/src/main/ets/platform/SharedAgent.ets'), 'utf8');
  const budgets = /DEFAULT_SHARED_AGENT_BUDGETS[^=]*=\s*\{([^}]*)\}/.exec(agent);
  assert.ok(budgets, 'DEFAULT_SHARED_AGENT_BUDGETS must be declared');
  const maxDelegations = /maxDelegations:\s*(\d+)/.exec(budgets[1]);
  const maxQueries = /maxQueries:\s*(\d+)/.exec(budgets[1]);
  assert.ok(maxDelegations, 'the delegation budget must be explicit');
  assert.ok(maxQueries, 'the query budget must be explicit');
  assert.ok(Number(maxDelegations[1]) >= 1, 'at least one delegation must be possible');
  // Separate counters are the point; equal values would suggest one shared allowance.
  assert.notEqual(maxDelegations[1], maxQueries[1], 'the budgets must be independent values');
});

check('the over-budget answer tells the model not to retry', () => {
  // What SharedAgent hands the model when the delegation budget is spent.
  const payload = JSON.parse(module.codexTaskToolPayload({
    ok: false, status: 'rejected', runId: '', computer: '', answer: '',
    files: [], receivedIds: [], error: 'BUDGET_SPENT'
  }));
  assert.equal(payload.ok, false);
  // The model must be able to tell "budget spent" from "it failed, try again".
  assert.equal(payload.error, 'BUDGET_SPENT');
  assert.equal(payload.status, 'rejected');
});

const index = fs.readFileSync(path.join(here, '../../entry/src/main/ets/pages/Index.ets'), 'utf8');
const delegation = index.match(/^  private codexDelegation\([^]*?^  \}/m)?.[0];
assert.ok(delegation, 'shared Android delegation entry');
assert.match(index, /this\.codexDelegation\(text, generation, this\.sessionId, \(runId: string\)/);
assert.match(index, /this\.codexDelegation\(task, this\.generation, 'home-'/);
const receiptId = '123e4567-e89b-42d3-a456-426614174000';
function delegationHost(session, pick, validate = async () => {}, policy = {}) {
  const operations = [];
  const host = runInNewContext(stripTypeScriptTypes('class Host { ' + delegation + ' }; new Host()'), {
    Bridge: { createBridge: () => ({ callMethod: async (name, raw) => {
      assert.equal(name, 'codexRunTaskStart');
      operations.push(['legacy-start', JSON.parse(raw)]);
      return '{"id":"","failure":"end of controlled request"}';
    } }) },
    CodexDelegationReceipt: {
      reserve: async request => {
        operations.push(['reserve', JSON.parse(JSON.stringify(request))]);
        policy.onReserve?.();
        return receiptId;
      },
      start: async (id, sessionId) => {
        operations.push(['start', id, sessionId]);
        return false;
      }
    },
    pickCodexChatTarget: pick,
    validateConfiguredCodexTarget: validate,
    AiServiceAccess: { requireAllowed: () => policy.requireAllowed?.() },
    PrivacyConsent: { requireAccepted: () => policy.requireAccepted?.() },
    CodexCredentialStore: { list: async () => [{ id: 'pc', origin: 'https://pc.example' }] },
    CollectedMemory: { attachForCodex: async (_question, task) => task }
  });
  Object.assign(host, { generation: 1, sessionId: session, getUIContext: () => ({}),
    ensureGeneration: () => {}, context: () => ({ filesDir: '' }) });
  const run = async (save = id => operations.push(['save', id])) =>
    host.codexDelegation('测试', 1, session, save).run({ task: '测试', continueRunId: '' });
  return { operations, run };
}

for (const session of ['chat-a', 'home-123']) {
  for (const settings of [{ model: 'alternate', effort: 'high' }, { model: 'alternate', effort: '' }, null]) {
    const { operations, run } = delegationHost(session, async (_ui, _task, _count, secretary) => {
      assert.equal(secretary, session.startsWith('home-'));
      return settings && { connectionId: 'pc', workspaceId: 'dir', settings };
    });
    const result = await run();
    const request = { task: '测试', sessionId: session, expectedOrigin: 'https://pc.example',
      connectionId: 'pc', workspaceId: 'dir', ...settings };
    if (settings === null) {
      assert.equal(result.status, 'rejected');
      assert.deepEqual(operations, []);
    } else if (session.startsWith('home-')) {
      assert.deepEqual(operations, [['legacy-start', { ...request, continueRunId: '' }]]);
    } else {
      assert.deepEqual(operations, [['reserve', request], ['save', receiptId], ['start', receiptId, session]]);
      assert.equal(result.runId, receiptId);
      assert.equal(result.status, 'disconnected');
    }
  }
  passed++;
}

const target = { connectionId: 'pc', workspaceId: 'dir', settings: { model: 'alternate', effort: '' } };
const interruptedSave = delegationHost('chat-a', async () => target);
const saveFailed = await interruptedSave.run(() => { throw new Error('无法保存会话'); });
check('failed chat receipt attachment never dispatches', () => {
  assert.deepEqual(interruptedSave.operations.map(operation => operation[0]), ['reserve']);
  assert.match(saveFailed.error, /无法保存会话/);
});

const attemptedFallbacks = [];
let validations = 0;
const invalidDefault = delegationHost('chat-a', async (_ui, _task, _count, _secretary, _classroom, reason) => {
  attemptedFallbacks.push(reason);
  return reason ? null : { ...target, fromDefault: true };
}, async selected => {
  assert.equal(selected.workspaceId, 'dir');
  validations++;
  throw new Error('默认工作目录已移除');
});
const fallbackResult = await invalidDefault.run();
check('invalid default opens a manual picker and cancellation never starts a task', () => {
  assert.equal(validations, 1);
  assert.deepEqual(attemptedFallbacks, [undefined, '默认工作目录已移除']);
  assert.equal(fallbackResult.status, 'rejected');
  assert.deepEqual(invalidDefault.operations, []);
});

for (const guard of ['requireAllowed', 'requireAccepted']) {
  let revoked = false;
  const configured = { ...target, fromDefault: true };
  const afterRevocation = delegationHost('chat-a', async () => configured, async () => {}, {
    onReserve: () => { revoked = true; },
    [guard]: () => { if (revoked) { throw new Error('授权已撤回'); } }
  });
  const result = await afterRevocation.run();
  check(`revoking ${guard} between receipt reservation and dispatch blocks the task`, () => {
    assert.match(result.error, /授权已撤回/);
    assert.equal(afterRevocation.operations[0][0], 'reserve');
    assert.equal(afterRevocation.operations.some(operation => operation[0].includes('start')), false);
  });
}
console.log(JSON.stringify({ passed, scope: 'Delegation tool and Android bridge contracts with controlled ports' }));
