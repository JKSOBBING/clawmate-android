import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';
import { workflowFormIndex } from '../../tools/arkui-x/workflow-form-index.mjs';

const service = readFileSync(new URL('../../entry/src/main/ets/utils/WorkflowFormCatalog.ets', import.meta.url), 'utf8')
  .replace(/^import .*;\r?\n/gm, '').replace(/^export /gm, '');
const script = stripTypeScriptTypes(service) + '\nWorkflowFormCatalog';
const field = (key, label) => ({ key, label, kind: 'text' });
const source = {
  format: 1, common: [field('name', '名称')],
  fragments: { coordinates: [field('x', 'X 坐标')], target: [{ ref: 'coordinates' }] },
  nodes: [
    { type: 'wait', label: '等待', fields: [field('seconds', '时间')] },
    { type: 'tap', label: '点击', fields: [{ key: 'target', label: '位置', kind: 'object', fields: [{ ref: 'target' }] }] }
  ]
};
const sharedDisk = new Map();
const dataFile = '/cache/workflow-node-forms.json';
function processFor(definition, disk = sharedDisk, failWrite = false) {
  const index = workflowFormIndex(definition);
  const reads = [], writes = [], decoded = [];
  let failAsset = false;
  function resource(path) {
    reads.push(path.substring('workflows/'.length));
    if (failAsset) throw new Error('simulated unavailable resource');
    return new TextEncoder().encode(JSON.stringify(path.endsWith('.index.json') ? index : definition));
  }
  const ctx = { cacheDir: '/cache', resourceManager: { async getRawFileContent(path) { return resource(path); }, getRawFileContentSync: resource } };
  const Catalog = runInNewContext(script, {
    DataManagerStorage: class {
      exists(path) { return disk.has(path); }
      readText(path) { return disk.get(path) ?? ''; }
      readJson(path, fallback) {
        let value = fallback;
        try { value = JSON.parse(disk.get(path)); } catch { /* missing or truncated */ }
        decoded.push(value);
        return value;
      }
      writeTextAtomic(path, content) {
        if (failWrite) throw new Error('simulated full disk');
        writes.push(path);
        disk.set(path, content);
      }
    },
    parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify,
    decodeUtf8Compat: bytes => new TextDecoder().decode(bytes),
    AppLogger: { warnCause() {} }
  });
  return { init: () => Catalog.initialize(ctx), load: () => Catalog.load(ctx), fields: type => Catalog.fieldsFor(type), reads, decoded, writes,
    failResources: value => { failAsset = value; } };
}

const first = processFor(source);
const [, a, b] = await Promise.all([first.init(), first.load(), first.load()]);
assert.equal(a, b);
assert.deepEqual(first.reads, ['node_forms.index.json', 'node_forms.json']);
assert.deepEqual(a[1].fields.map(f => f.key).join(','), 'name,target');
assert.equal(a[1].fields[1].fields[0].key, 'x');
assert.equal(first.fields('tap'), a[1].fields, 'the renderer can bind the shared field tree by type');
assert.deepEqual(first.writes, [dataFile, dataFile + '.ready']);

const again = processFor(structuredClone(source));
await again.init();
assert.equal(again.decoded.length, 0, 'a normal home startup must not load all node forms');
const [fromDisk, same] = await Promise.all([again.load(), again.load()]);
assert.equal(fromDisk, same);
assert.equal(again.decoded.length, 1);
assert.deepEqual(again.reads, ['node_forms.index.json']);
assert.equal(again.writes.length, 0);

const changed = structuredClone(source);
changed.fragments.coordinates.push(field('y', 'Y 坐标'));
const upgraded = processFor(changed);
const updated = await upgraded.load();
assert.equal(updated[0], upgraded.decoded[0].entries[0].form, 'unchanged nodes reuse their compiled plan on upgrade');
assert.notEqual(updated[1], upgraded.decoded[0].entries[1].form);
assert.equal(updated[1].fields[1].fields[1].key, 'y', 'a change in a transitive fragment must reach existing nodes');
assert.equal(upgraded.writes.length, 2);

const beforeDamage = sharedDisk.get(dataFile);
sharedDisk.set(dataFile, '{');
const repaired = processFor(changed);
await repaired.init();
assert.equal((await repaired.load())[1].fields[1].fields[1].key, 'y');
assert.equal(sharedDisk.get(dataFile), beforeDamage);
assert.deepEqual(repaired.reads, ['node_forms.index.json', 'node_forms.json']);

const brokenEntry = JSON.parse(beforeDamage);
brokenEntry.entries[0].form.fields = [null];
sharedDisk.set(dataFile, JSON.stringify(brokenEntry));
const repairedEntry = processFor(changed);
const repairedForms = await repairedEntry.load();
assert.equal(repairedForms[1], repairedEntry.decoded[0].entries[1].form);
assert.equal(repairedForms[0].fields[0].key, 'name');

const fullDisk = processFor(changed, new Map(), true);
assert.equal((await fullDisk.load()).length, 2, 'cache persistence failures still allow editing in memory');
await fullDisk.init();
assert.deepEqual(fullDisk.reads, ['node_forms.index.json', 'node_forms.json']);

const retry = processFor(changed, new Map());
retry.failResources(true);
await assert.rejects(retry.init());
retry.failResources(false);
assert.equal((await retry.load()).length, 2);

const cyclic = structuredClone(changed);
cyclic.fragments.coordinates = [{ ref: 'target' }];
assert.throws(() => workflowFormIndex(cyclic), /recursive/);
const duplicate = structuredClone(changed);
duplicate.common.push(field('name', '重复'));
assert.throws(() => workflowFormIndex(duplicate), /Overlapping/);
console.log('PASS workflow form cache startup, concurrent readers, upgrades, nested fragments, repair and retry');

const currentCatalog = JSON.parse(readFileSync(new URL(
  '../../android-capabilities/src/main/resources/workflows/node_forms.json', import.meta.url), 'utf8'));
const oldCatalog = structuredClone(currentCatalog);
oldCatalog.common.push({ key: 'id', label: '步骤 ID', kind: 'json', advanced: true, readOnly: true,
  hint: '供其他节点引用。' },
  { ...field('type', '节点类型'), readOnly: true, advanced: true });
const upgradeDisk = new Map();
await processFor(oldCatalog, upgradeDisk).load();
const newCatalog = processFor(currentCatalog, upgradeDisk);
for (const form of await newCatalog.load()) {
  assert.ok(form.fields.some(entry => entry.key === 'name'), form.type);
  assert.ok(form.fields.every(entry => entry.key !== 'id' && entry.key !== 'type'), form.type);
}
assert.deepEqual(newCatalog.reads, ['node_forms.index.json', 'node_forms.json']);
console.log('PASS upgrading a cached catalog removes internal fields from node forms');
