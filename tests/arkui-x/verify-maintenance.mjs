import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { prepareProject } from '../../tools/arkui-x/prepare.mjs';
import { fileURLToPath } from 'node:url';
import { replaceChecked, applyPatches } from '../../tools/arkui-x/patches/source-patches.mjs';
import { verifyPrepared, sealRuntime, verifyRuntime } from '../../tools/arkui-x/build-state.mjs';

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
let passed = 0;
function check(name, action) { action(); console.log('PASS ' + name); passed++; }
check('missing and ambiguous single replacements stop upstream adaptation', () => {
  assert.throws(() => replaceChecked('changed', 'anchor', 'new'), /drift/);
  assert.throws(() => replaceChecked('anchor anchor', 'anchor', 'new'), /found 2/);
  assert.throws(() => replaceChecked('changed', /anchor/g, 'new'), /drift/);
});
check('explicit global patches preserve JavaScript replacement semantics', () => {
  assert.equal(replaceChecked('a1 a2', /a(\d)/g, 'b$1'), 'b1 b2');
  assert.equal(replaceChecked('a a', 'a', 'b', { all: true, expected: 2 }), 'b b');
  assert.throws(() => replaceChecked('a a a', 'a', 'b', { all: true, expected: 2 }), /found 3/);
  assert.equal(replaceChecked('first', /(first)/, '$1-last'), 'first-last');
  assert.equal(applyPatches('a', [['a', 'b'], ['b', 'c']]), 'c');
  assert.throws(() => applyPatches('a', [['a', 'b'], ['missing', 'c']]), /drift/);
});
check('checked regular expressions retain native replacement cursor semantics', () => {
  const pattern = /a/g; pattern.lastIndex = 7;
  replaceChecked('a', pattern, 'b');
  assert.equal(pattern.lastIndex, 0); // Same final cursor as String.replace.
  assert.throws(() => replaceChecked('x', '', 'y'), /unsupported/);
  assert.throws(() => replaceChecked('x', /x/y, 'y'), /unsupported/);
});
const fixture = fs.mkdtempSync(path.join(os.tmpdir(), 'clawmate-maintenance-'));
try {
  const put = (name, value = '') => {
    const file = path.join(fixture, name);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, value);
  };
  const app = 'entry/src/main/';
  const ets = app + 'ets/';
  const project = '.arkui-x-validation/application/project/';
  const settings = ets + 'pages/settings/SettingsCenterPage.ets';
  const chat = ets + 'pages/chat/ChatPage.ets';
  put(settings, "import '../../utils/Colors';\nexport const title = 'Settings';");
  put(chat, "export { color } from '../../utils/Colors';");
  put(ets + 'utils/Colors.ets', 'export const color = 1;');
  put(ets + 'entryability/EntryAbility.ets', 'export default class EntryAbility {}');
  put(ets + 'Unused.ets', 'export const unused = true;');
  put(app + 'module.json5', JSON.stringify({ module: { pages: '$profile:main_pages', abilities: [{ srcEntry: './ets/entryability/EntryAbility.ets' }] } }));
  put(app + 'resources/base/profile/main_pages.json', JSON.stringify({ src: ['pages/settings/SettingsCenterPage', 'pages/chat/ChatPage'] }));
  const formSource = 'android-capabilities/src/main/resources/workflows/node_forms.json';
  const formCatalog = { format: 1, common: [], nodes: [{ type: 'fixture', label: 'Fixture', fields: [] }] };
  put(formSource, JSON.stringify(formCatalog));
  for (const file of ['AppScope/app.json5', 'entry/build-profile.json5', 'entry/hvigorfile.ts', 'entry/oh-package.json5',
    'tools/arkui-x/template/hvigor/hvigor-config.json5', 'tools/arkui-x/template/build-profile.json5',
    'tools/arkui-x/template/.arkui-x/arkui-x-config.json5', 'tools/arkui-x/template/hvigorfile.ts',
    'tools/arkui-x/template/oh-package.json5', 'tools/arkui-x/bootstrap.mjs', 'tools/arkui-x/prepare.mjs',
    'tools/arkui-x/build-state.mjs', 'tools/arkui-x/workflow-form-index.mjs', 'tools/arkui-x/package-android.py', 'scripts/build-shared.ps1',
    'scripts/build-shared.sh', 'tools/arkui-x/locks/toolchain-lock.json', '.arkui-x-validation/build-tools/node_modules/fixture']) put(file, '{}');
  const lock = JSON.stringify({ repository: 'doulujiyao12/mobiinfra-oh', ref: 'a'.repeat(40), files: [] });
  for (const file of ['tools/arkui-x/locks/upstream-lock.json', 'tools/arkui-x/locks/ui-upstream-lock.json', 'tools/arkui-x/locks/resource-lock.json']) put(file, lock);

  const runtimeFile = '.arkui-x-validation/application/runtime/src/main/assets/arkui-x/entry/ets/modules.abc';
  put(runtimeFile, 'compiled'); put('.arkui-x-validation/application/runtime/libs/arm64-v8a/libfixture.so', 'native');
  const first = prepareProject(fixture);
  check('checkout sources, route-only pages, imports and ability entries stage without an upstream checkout', () => {
    for (const name of [settings, chat, ets + 'utils/Colors.ets', ets + 'entryability/EntryAbility.ets']) {
      assert.deepEqual(fs.readFileSync(path.join(fixture, project + name)), fs.readFileSync(path.join(fixture, name)));
    }
    assert.ok(!fs.existsSync(path.join(fixture, project + ets + 'Unused.ets')));
    sealRuntime(fixture); assert.equal(verifyRuntime(fixture).runtimeFiles, 2);
  });
  check('a second prepare removes stale generated source and wrappers and preserves the inputs', () => {
    put(project + ets + 'Removed.ets', 'stale'); put(project + 'hvigor/old.ts', 'stale');
    const next = prepareProject(fixture);
    assert.deepEqual(next, first);
    assert.ok(!fs.existsSync(path.join(fixture, project + ets + 'Removed.ets')));
    assert.ok(!fs.existsSync(path.join(fixture, project + 'hvigor/old.ts')));
  });
  check('editing a canonical page propagates and invalidates the previous compiled runtime', () => {
    for (const file of [chat, settings]) {
      const edit = 'export const updated = true;';
      put(file, edit);
      assert.throws(() => verifyPrepared(fixture), /stale/);
      prepareProject(fixture);
      assert.equal(fs.readFileSync(path.join(fixture, project + file), 'utf8'), edit);
      assert.throws(() => verifyRuntime(fixture), /stale/);
      sealRuntime(fixture);
    }
    put(runtimeFile, 'changed binary'); assert.throws(() => verifyRuntime(fixture), /stale/);
    put(project + app + 'module.json5', 'stale'); assert.throws(() => verifyPrepared(fixture), /stale/);
  });
  check('an executor form change invalidates the build and publishes a new UI catalog index', () => {
    const indexPath = path.join(fixture, project + app + 'resources/rawfile/workflows/node_forms.index.json');
    const oldDigest = JSON.parse(fs.readFileSync(indexPath)).digest;
    formCatalog.nodes[0].fields.push({ key: 'title', kind: 'text', label: 'Title' });
    put(formSource, JSON.stringify(formCatalog));
    assert.throws(() => verifyPrepared(fixture), /stale/);
    prepareProject(fixture);
    assert.notEqual(JSON.parse(fs.readFileSync(indexPath)).digest, oldDigest);
  });
  check('preparation rejects a link inside generated source before cleanup', () => {
    const target = path.join(fixture, project + ets + 'Redirect');
    fs.symlinkSync(path.join(fixture, 'AppScope'), target, 'junction');
    try { assert.throws(() => prepareProject(fixture), /link/i); }
    finally { fs.unlinkSync(target); }
    assert.equal(fs.readFileSync(path.join(fixture, 'AppScope/app.json5'), 'utf8'), '{}');
  });
} finally {
  assert.ok(path.resolve(fixture).startsWith(path.resolve(os.tmpdir()) + path.sep));
  fs.rmSync(fixture, { recursive: true, force: true });
}
if (process.argv.includes('--prepare-twice')) {
  check('two real preparations produce identical source and output digests', () => {
    assert.deepEqual(prepareProject(repo), prepareProject(repo));
  });
}
console.log(JSON.stringify({ passed }));
