import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const root = new URL('../../entry/src/main/ets/', import.meta.url);
const load = (path, name, bindings) => {
  const source = readFileSync(new URL(path, root), 'utf8')
    .replace(/^import\b[\s\S]*?;\r?\n/gm, '').replace(/^export /gm, '');
  return runInNewContext(stripTypeScriptTypes(source) + '\n' + name, bindings);
};
const contact = '设计/讨论组';
const day = '2026-11-29';
const next = '2026-11-30';
const supplementDay = '2026-12-01';
const gallery = (id, date) => ({ id, title: id, category: '餐饮', summary: id, uri: '', date });
const syncedGallery = gallery('synced-gallery', next);
const unsyncedGallery = gallery('new-gallery', next);
const matchedGallery = [syncedGallery, unsyncedGallery];
const event = (eventId, source, days, lastSeen = '', galleryDetails = []) => ({
  event_id: eventId, source_state_file: source, sources: [source], source_refs: days,
  event_date: '2026-11-20', last_seen_date: lastSeen, galleryDetails,
});
const takeout = [
  event('cross-day', '外卖', [day + '/ele.md#1', day + '/ele.md#2', next + '/ele.md#3']),
  event('legacy', '外卖', [], supplementDay),
  event('undated', '外卖', []),
  event('indexed-gallery', '图库', [next + '/gallery.md#1'], next, [syncedGallery]),
];
const chat = [{ ...event('wechat', '微信', [day + '/wechat.md#1']), wechat_card: { contact } }];
const captureDayGroups = load('datamanager/CaptureDayGroups.ets', 'captureDayGroups', {
  wechatCaptureContact: item => item.wechat_card?.contact || '',
  sourceAppDisplayName: path => path,
});
const addGalleryDomainRecords = load('platform/GalleryDomainRecords.ets', 'addGalleryDomainRecords', {
  galleryMemorySceneIdForCategory: value => value === '餐饮' ? 1 : 11,
  isIsoDate: value => /^\d{4}-\d{2}-\d{2}$/.test(value),
});

const specs = new Map([
  [1, { tabIndex: 1, tabId: 'takeout', title: '外卖记录', query: 1 }],
  [3, { tabIndex: 3, tabId: 'chat', title: '聊天记录', query: 3 }],
  [12, { tabIndex: 12, tabId: 'personal-info', title: '个人资料', query: 12 }],
]);
const Facade = load('datamanager/DataManagerFacade.ets', 'DataManagerFacade', {
  PERSONAL_INFO_MEMORY_SCENE_ID: 12,
  collectionTabSpecByIndex: scene => specs.get(scene),
  normalizeFreeText: value => value.trim(),
  heuristicCollectionGroups: (_tab, _title, events) => events.map(item => ({
    group_id: 'topic:' + item.event_id, event_ids: [item.event_id],
  })),
  GalleryMemorySync: { analysedDetails: () => matchedGallery },
  captureDayGroups, addGalleryDomainRecords,
});
const facade = Object.create(Facade.prototype);
facade.paths = { filesDir: '/files' };
facade.indexService = {
  query(scene) {
    const events = scene === 1 ? takeout : scene === 3 ? chat : [];
    return { events, total_events: events.length };
  },
};
facade.collectionGroupingService = { loadGroupsDocument: () => ({ groups: [] }) };
facade.collectionEventView = item => ({ id: item.event_id, time: item.event_date, thumbnailUri: '',
  galleryDetails: item.galleryDetails });
facade.collectionGroupView = (group, events) => ({
  id: group.group_id, events: group.event_ids.map(id => facade.collectionEventView(events[id])),
});
facade.lastSyncLabel = () => supplementDay;
facade.collectionInsights = () => [];
facade.collectionInsightSummary = () => '';

const view = facade.loadCollectionViewModel(1);
const groups = view.dateGroups;
const ids = group => Array.from(group.events, row => row.id);
assert.deepEqual(ids(groups.find(group => group.time === day)), ['cross-day']);
assert.deepEqual(ids(groups.find(group => group.time === next)), ['cross-day', 'indexed-gallery', 'gallery-result:new-gallery']);
assert.equal(groups.find(group => group.time === next).eventCount, 3);
assert.deepEqual(ids(groups.find(group => group.time === supplementDay)), ['legacy']);
assert.deepEqual(ids(groups.find(group => group.time === '日期未知')), ['undated']);
assert.equal(new Set(groups.flatMap(group => ids(group))).size, 5);
assert.equal(view.groups.filter(group => group.id === 'gallery-result:new-gallery').length, 1);
assert(!groups.some(group => group.time === '2026-11-20'), 'event date is never substituted for known capture days');
const target = 'capture-day/' + next + '/other';
const reopened = facade.loadCollectionGroupViewModel(1, target);
assert.deepEqual(ids(reopened), ids(groups.find(group => group.id === target)));
assert.equal(facade.loadCollectionGroupViewModel(1, 'capture-day/2026-01-01/other'), null);

const chatId = 'capture-day/' + day + '/wechat/' + encodeURIComponent(contact);
assert.equal(facade.loadCollectionViewModel(3).dateGroups[0].id, chatId);
assert.deepEqual(ids(facade.loadCollectionGroupViewModel(3, chatId)), ['wechat']);
assert.deepEqual(ids(facade.loadCollectionGroupViewModel(3, 'capture-day/' + day)), ['wechat']);
assert.equal(facade.loadCollectionViewModel(12).dateGroups, undefined);

console.log('PASS capture days reopen across collection scenes, preserve WeChat and keep gallery rows');
