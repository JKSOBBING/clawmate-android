import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { checkedPaths, lockedInputs, toolchainPaths } from './bootstrap.mjs';
import { filesUnder, recordPrepared } from './build-state.mjs';
import { workflowFormIndex } from './workflow-form-index.mjs';

const projectPath = '.arkui-x-validation/application/project';
const etsRoot = 'entry/src/main/ets/';
const templates = ['build-profile.json5', '.arkui-x/arkui-x-config.json5', 'hvigorfile.ts', 'oh-package.json5'];
const entryFiles = ['entry/build-profile.json5', 'entry/hvigorfile.ts', 'entry/oh-package.json5', 'entry/src/main/module.json5'];
const ownedTrees = ['AppScope', 'hvigor', 'entry/src/main'];
const json = file => JSON.parse(fs.readFileSync(file, 'utf8'));
const relative = (root, file) => path.relative(root, file).split(path.sep).join('/');

function reachableSources(repo) {
  const main = path.join(repo, 'entry/src/main');
  const source = path.join(main, 'ets');
  const available = new Set(filesUnder(source).map(file => relative(source, file)));
  const picked = new Set();
  function visit(name) {
    if (picked.has(name)) return;
    if (!available.has(name)) throw new Error('Missing ArkTS source: ' + name);
    picked.add(name);
    const code = fs.readFileSync(path.join(source, name), 'utf8');
    const imports = /^[ \t]*(?:import\s+(?:[^;'"]*?\s+from\s*)?|export\s+(?:\*|\{[^}]*\})\s+from\s*)['"](\.[^'"]+)['"]/gm;
    for (const [, specifier] of code.matchAll(imports)) {
      const base = path.posix.join(path.posix.dirname(name), specifier);
      const target = [base, base + '.ets', base + '.ts', base + '/index.ets', base + '/index.ts'].find(file => available.has(file));
      if (!target) throw new Error('Unresolved relative import in ' + name + ': ' + specifier);
      visit(target);
    }
  }
  const { module } = json(path.join(main, 'module.json5'));
  const profile = /^\$profile:([\w-]+)$/.exec(module.pages);
  if (!profile) throw new Error('Invalid pages profile: ' + module.pages);
  for (const route of json(path.join(main, 'resources/base/profile', profile[1] + '.json')).src) visit(route + '.ets');
  for (const ability of [...module.abilities ?? [], ...module.extensionAbilities ?? []]) {
    if (ability.srcEntry) visit(ability.srcEntry.replace(/^\.\/ets\//, ''));
  }
  return [...picked];
}

export function prepareProject(repo) {
  const template = path.join(repo, 'tools/arkui-x/template');
  const tools = toolchainPaths(repo);
  const dependencies = fs.realpathSync(path.join(tools.buildTools, 'node_modules'));
  const [project] = checkedPaths(repo, [projectPath]);
  fs.mkdirSync(project, { recursive: true });
  const modules = path.join(project, 'node_modules');
  const previous = fs.lstatSync(modules, { throwIfNoEntry: false });
  if (previous && !previous.isSymbolicLink()) throw new Error('Generated node_modules must be a toolchain link');

  const lock = lockedInputs(repo);
  const pins = new Map(lock.files.map(file => [file.target || file.path, file.gitBlob]));
  const sources = reachableSources(repo);
  const copies = [];
  copies.push([path.join(repo, 'android-capabilities/src/main/resources/workflows/node_forms.json'),
    'entry/src/main/resources/rawfile/workflows/node_forms.json']);
  for (const [root, name] of [[repo, 'AppScope'], [repo, 'entry/src/main/resources'], [template, 'hvigor']]) {
    for (const file of filesUnder(path.join(root, name))) copies.push([file, relative(root, file)]);
  }
  for (const name of templates) copies.push([path.join(template, name), name]);
  for (const name of [...entryFiles, ...sources.map(file => etsRoot + file)]) copies.push([path.join(repo, name), name]);

  // Validate all destinations before clearing only the trees owned by the build.
  const generated = ['staged-sources.json', 'local.properties', 'prepared-state.json'];
  const targets = checkedPaths(project, [...ownedTrees, ...copies.map(([, name]) => name), ...generated]);
  for (const dir of targets.slice(0, ownedTrees.length)) if (fs.existsSync(dir)) filesUnder(dir);
  for (const dir of targets.slice(0, ownedTrees.length)) if (fs.existsSync(dir)) fs.rmSync(dir, { recursive: true });
  for (const [i, [file]] of copies.entries()) {
    const target = targets[ownedTrees.length + i];
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.copyFileSync(file, target);
  }
  const workflows = path.join(project, 'entry/src/main/resources/rawfile/workflows');
  const formIndex = workflowFormIndex(json(path.join(workflows, 'node_forms.json')));
  fs.writeFileSync(path.join(workflows, 'node_forms.index.json'), JSON.stringify(formIndex));
  const files = sources.map(name => {
    const bytes = fs.readFileSync(path.join(project, etsRoot, name));
    const pin = pins.get(etsRoot + name);
    const hash = createHash('sha1').update('blob ' + bytes.length + '\0').update(bytes).digest('hex');
    return { path: name, unchanged: hash === pin, adapter: !!pin && hash !== pin };
  });
  fs.writeFileSync(path.join(project, 'staged-sources.json'), JSON.stringify({ upstream: lock.revision, files }, null, 2));
  fs.writeFileSync(path.join(project, 'local.properties'), 'sdk.dir=' + tools.openHarmonySdk.split(path.sep).join('/') +
    '\narkui-x.sdk.dir=' + tools.arkuiXSdk.split(path.sep).join('/') + '\n');
  if (previous && (!fs.existsSync(modules) || fs.realpathSync(modules) !== dependencies)) fs.unlinkSync(modules);
  if (!fs.existsSync(modules)) fs.symlinkSync(dependencies, modules, 'junction');
  return recordPrepared(repo);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const repo = fileURLToPath(new URL('../../', import.meta.url));
  const state = prepareProject(repo);
  console.log(JSON.stringify({ project: path.join(repo, projectPath), files: state.outputs.length, digest: state.digest }));
}
