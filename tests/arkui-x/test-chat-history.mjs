import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const read = file => fs.readFileSync(new URL('../../entry/src/main/ets/' + file, import.meta.url), 'utf8');
const sessionId = 'chat-1';
const pinnedId = 'chat-2';
const legacyId = 'old_compose_ID-19';
const makeSummary = (id, updatedAt, pinned) => ({
  id, title: id, mode: 'cloud-agent', fileName: id + '.json', updatedAt, pinned, pinnedAt: pinned ? updatedAt : 0,
  createdAt: updatedAt, messageCount: 1, lastMessagePreview: '历史'
});
const summaries = [makeSummary(sessionId, 30, false), makeSummary(pinnedId, 20, true), makeSummary(legacyId, 10, true)];

const storageLogic = read('utils/ChatSessionStorage.ets').replace(/^import [\s\S]*?;\r?\n/gm, '').replace(/^export /gm, '');
const journal = [];
const failures = {};
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'clawmate-chat-history-'));
try {
  const storage = runInNewContext(stripTypeScriptTypes(storageLogic) + '\nChatSessionStorage;', {
    parseJsonCompat: JSON.parse, stringifyJsonCompat: JSON.stringify,
    normalizeChatMode: mode => mode,
    encodeUtf8Compat: text => new TextEncoder().encode(text),
    decodeUtf8Compat: bytes => new TextDecoder().decode(bytes),
    AppLogger: { warnCause() {} },
    DataManagerStorage: class {},
    MemoryChangeJournal: class { mark(kind, id) { journal.push([kind, id]); } },
    fs: {
      OpenMode: { READ_ONLY: fs.constants.O_RDONLY, CREATE: fs.constants.O_CREAT,
        WRITE_ONLY: fs.constants.O_WRONLY, TRUNC: fs.constants.O_TRUNC },
      accessSync: fs.existsSync,
      mkdirSync: fs.mkdirSync,
      rmdirSync: fs.rmdirSync,
      statSync: fs.statSync,
      listFileSync: fs.readdirSync,
      openSync: (name, flags) => ({ fd: fs.openSync(name, flags) }),
      closeSync: file => fs.closeSync(file.fd),
      readSync: (fd, buffer) => fs.readSync(fd, new Uint8Array(buffer)),
      writeSync: (fd, buffer) => fs.writeSync(fd, new Uint8Array(buffer)),
      unlinkSync: name => {
        if (path.basename(name) === failures.unlink) { throw new Error('fixture unlink failure'); }
        fs.unlinkSync(name);
      },
      renameSync: (from, to) => {
        if (failures.rename) { throw new Error('fixture rename failure'); }
        fs.renameSync(from, to);
      }
    }
  });
  storage.ensureWorkspace(root);
  for (const summary of summaries) {
    fs.writeFileSync(storage.sessionPath(root, summary.id), '{}');
    fs.mkdirSync(storage.sessionAssetsDir(root, summary.id));
    fs.writeFileSync(storage.sessionAssetPath(root, summary.id, 'picture.png'), 'private fixture');
  }
  storage.saveIndex(root, summaries);
  assert.deepEqual(Array.from(storage.loadIndex(root), row => row.id), [pinnedId, legacyId, sessionId]);

  failures.unlink = pinnedId + '.json';
  assert.deepEqual(Array.from(storage.deleteSessions(root, [sessionId, sessionId, '../outside', pinnedId])), [sessionId]);
  assert.deepEqual(journal, [['chat', sessionId], ['chat', pinnedId]]);
  assert.equal(fs.existsSync(storage.sessionPath(root, sessionId)), false);
  assert.equal(fs.existsSync(storage.sessionAssetsDir(root, sessionId)), false);
  assert.equal(fs.existsSync(storage.sessionAssetsDir(root, pinnedId)), true);
  assert.deepEqual(Array.from(storage.loadIndex(root), row => row.id), [pinnedId, legacyId]);
  console.log('PASS bulk deletion removes only successful sessions and assets and preserves legacy IDs and pinned order');

  const previousIndex = fs.readFileSync(storage.indexPath(root), 'utf8');
  failures.rename = true;
  assert.deepEqual(Array.from(storage.deleteSessions(root, [legacyId])), [legacyId]);
  assert.equal(fs.readFileSync(storage.indexPath(root), 'utf8'), previousIndex, 'failed rename preserves previous index');
  assert.equal(fs.existsSync(storage.indexPath(root) + '.tmp'), false);
  assert.deepEqual(Array.from(storage.loadIndex(root), row => row.id), [pinnedId], 'stale summary does not reappear');
  console.log('PASS a failed index update still reports the actual deletion without truncating the previous index');
} finally {
  fs.rmSync(root, { recursive: true, force: true });
}

const drawerSource = read('pages/chat/ChatSessionDrawer.ets');
const drawerLogic = drawerSource.slice(drawerSource.indexOf('struct ChatSessionDrawer'), drawerSource.indexOf('  private renameMaxLength'))
  .replace('struct ChatSessionDrawer', 'class ChatSessionDrawer').replace(/@(?:Prop|State|Watch\('[^']+'\)) /g, '');
const Drawer = runInNewContext(stripTypeScriptTypes(drawerLogic + '}\nChatSessionDrawer;'), {
  ListScroller: class { closeAllSwipeActions() {} }, showToastSafely() {}
});
const drawer = new Drawer();
drawer.sessions = summaries;
drawer.toggleMultiSelect();
drawer.toggleSelectAll();
assert.deepEqual(Array.from(drawer.selectedSessionIds), [sessionId, pinnedId, legacyId]);
drawer.toggleSelectAll();
assert.equal(drawer.selectedSessionIds.length, 0);
drawer.setSessionSelected('missing', true);
assert.equal(drawer.selectedSessionIds.length, 0);
drawer.toggleSelectAll();
drawer.onDeleteSessions = async () => [];
await drawer.deleteSessions(drawer.selectedSessionIds.slice());
assert.equal(drawer.selectedSessionIds.length, 3);

let complete;
drawer.onDeleteSessions = () => new Promise(resolve => { complete = resolve; });
const deleting = drawer.deleteSessions(drawer.selectedSessionIds.slice());
drawer.toggleSelectAll();
drawer.setSessionSelected(pinnedId, false);
assert.equal(drawer.selectedSessionIds.length, 3, 'pending confirmation locks selection');
complete([sessionId, legacyId]);
await deleting;
assert.deepEqual(Array.from(drawer.selectedSessionIds), [pinnedId]);
assert.equal(drawer.multiSelect, true);
drawer.onDeleteSessions = async () => [pinnedId];
await drawer.deleteSessions(drawer.selectedSessionIds.slice());
assert.equal(drawer.selectedSessionIds.length, 0);
assert.equal(drawer.multiSelect, false);
console.log('PASS selection across sections, cancelled deletion, pending lock, partial retry and exit after all selected deletions');
