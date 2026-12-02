import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { lockedInputs } from './bootstrap.mjs';

const repo = fileURLToPath(new URL('../../', import.meta.url));
const [checkout, revision, option, selected, ...extra] = process.argv.slice(2);
if (!checkout || !revision || extra.length || (option === '--diff' ? !selected : selected || (option && option !== '--json'))) {
  throw new Error('Usage: node tools/arkui-x/upstream.mjs <Harmony checkout> <revision> [--json | --diff <locked path>]');
}
const git = (...args) => execFileSync('git', ['-C', checkout, ...args], { windowsHide: true, maxBuffer: 64 * 1024 * 1024 });
const commit = git('rev-parse', '--verify', '--end-of-options', revision + '^{commit}').toString().trim();
const product = ['entry/src/main', 'AppScope'];
function tree(ref) {
  const entries = git('ls-tree', '-r', '-z', ref, '--', ...product).toString('utf8').split('\0').filter(Boolean);
  return new Map(entries.map(line => {
    const tab = line.indexOf('\t');
    return [line.slice(tab + 1), line.slice(0, tab).split(' ')[2]];
  }));
}
function blob(bytes) {
  return createHash('sha1').update('blob ' + bytes.length + '\0').update(bytes).digest('hex');
}
const locks = lockedInputs(repo);
const trees = new Map([...new Set([...locks.revisions, commit])].map(ref => [ref, tree(ref)]));
const rows = locks.files.map(input => {
  if (trees.get(input.ref).get(input.path) !== input.gitBlob) throw new Error('Invalid lock baseline for ' + input.path);
  const androidPath = input.target || input.path;
  const local = path.join(repo, androidPath);
  const androidBlob = fs.existsSync(local) ? blob(fs.readFileSync(local)) : null;
  const nextBlob = trees.get(commit).get(input.path) || null;
  return { path: input.path, androidPath, baseRef: input.ref, baseBlob: input.gitBlob, nextBlob, androidBlob,
    upstream: !nextBlob ? 'removed' : input.gitBlob === nextBlob ? 'unchanged' : 'changed',
    android: !androidBlob ? 'reference-only' : androidBlob === input.gitBlob ? 'matches-pin' : 'adapted' };
});
if (option === '--diff') {
  const row = rows.find(item => item.path === selected || item.androidPath === selected);
  if (!row) throw new Error('Select a path from the lock report.');
  console.log('PIN → HARMONY  ' + row.baseRef + ' → ' + commit);
  process.stdout.write(git('diff', '--no-ext-diff', '--no-textconv', row.baseRef, commit, '--', row.path));
  console.log('PIN → ANDROID  ' + row.androidPath + ' (' + row.android + ')');
  if (row.android === 'adapted') {
    const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'clawmate-upstream-'));
    try {
      const base = path.join(temp, 'pinned-' + path.basename(row.path));
      fs.writeFileSync(base, git('cat-file', 'blob', row.baseBlob));
      const diff = spawnSync('git', ['diff', '--no-index', '--no-ext-diff', '--no-textconv', '--', base, path.join(repo, row.androidPath)], { stdio: 'inherit', windowsHide: true });
      if (diff.error || ![0, 1].includes(diff.status)) throw diff.error || new Error('Unable to compare Android source');
    } finally { fs.rmSync(temp, { recursive: true }); }
  }
} else if (option === '--json') {
  console.log(JSON.stringify({ commit, files: rows }, null, 2));
} else {
  for (const row of rows.filter(item => item.upstream !== 'unchanged')) console.log([row.upstream, row.android, row.path].join('\t'));
  const count = status => rows.filter(row => row.upstream === status).length;
  console.log(`${rows.length} locked inputs at ${commit}: ${count('unchanged')} unchanged, ${count('changed')} changed, ${count('removed')} removed.`);
}
