import { CollectionEventViewModel, CollectionGalleryDetailViewModel, CollectionGroupViewModel,
  CollectionImageViewModel, CollectionViewModel } from '../datamanager/DataManagerTypes';
import { isIsoDate } from '../datamanager/DataManagerUtils';
import { galleryMemorySceneIdForCategory } from '../utils/gallery/GalleryMemorySync';

// A completed gallery result is already structured. Make it available until the full memory sync indexes its source.
export function addGalleryDomainRecords(view: CollectionViewModel, scene: number, items: CollectionGalleryDetailViewModel[]): CollectionViewModel {
  const indexed = new Set<string>();
  view.groups.forEach((group: CollectionGroupViewModel): void => {
    group.events.forEach((event: CollectionEventViewModel): void => {
      event.galleryDetails.forEach((item: CollectionGalleryDetailViewModel): void => { indexed.add(item.id); });
    });
  });
  const additions = items.filter((item: CollectionGalleryDetailViewModel): boolean =>
    galleryMemorySceneIdForCategory(item.category) === scene && !indexed.has(item.id));
  if (additions.length === 0) { return view; }
  additions.sort((a: CollectionGalleryDetailViewModel, b: CollectionGalleryDetailViewModel): number => b.date.localeCompare(a.date));
  const groups: CollectionGroupViewModel[] = [];
  for (const item of additions) {
    const id = 'gallery-result:' + item.id;
    const image: CollectionImageViewModel = { ref: item.id, uri: item.uri, available: !!item.uri, label: item.title };
    const event: CollectionEventViewModel = { id: id, summary: item.summary || item.title, fullText: item.summary,
      normalizedFact: item.summary, source: '图库分析', time: item.date, firstSeenTime: item.date, lastSeenTime: item.date,
      meta: item.category, status: '已入库', domain: item.category, imageRefs: item.uri ? [image] : [],
      galleryDetails: [item], thumbnailUri: item.uri };
    groups.push({ id: id, title: item.title || item.summary, source: event.source, time: item.date, meta: item.category,
      status: event.status, domain: item.category, eventCount: 1, thumbnailUri: item.uri, events: [event] });
    view.rows.push({ id: id, title: event.summary, source: event.source, time: item.date, meta: item.category,
      status: event.status, domain: item.category });
  }
  view.groups = groups.concat(view.groups); view.empty = false;
  if (view.dateGroups !== undefined) { mergeGalleryDateGroups(view.dateGroups, groups); }
  view.countLabel = String(view.rows.length) + ' 条';
  if (!view.lastUpdatedLabel || view.lastUpdatedLabel === '暂无同步') { view.lastUpdatedLabel = additions[0].date; }
  return view;
}

function mergeGalleryDateGroups(dateGroups: CollectionGroupViewModel[], gallery: CollectionGroupViewModel[]): void {
  const byId = new Map<string, CollectionGroupViewModel>();
  const indexed = new Set<string>();
  for (const group of dateGroups) {
    byId.set(group.id, group);
    for (const event of group.events) {
      event.galleryDetails.forEach((detail: CollectionGalleryDetailViewModel): void => { indexed.add(detail.id); });
    }
  }
  for (const item of gallery) {
    const event = item.events[0];
    const detail = event.galleryDetails[0];
    if (indexed.has(detail.id)) { continue; }
    indexed.add(detail.id);
    // GalleryMemorySync uses the result's day when it publishes a capture log.
    const day = isIsoDate(item.time) ? item.time : '日期未知';
    const id = 'capture-day/' + day + '/other';
    let group = byId.get(id);
    if (!group) {
      group = { id: id, title: day + ' - 图库', source: '', time: day, meta: '', status: '已整理',
        domain: '', eventCount: 0, thumbnailUri: '', events: [] };
      byId.set(id, group);
      dateGroups.push(group);
    } else if (group.title !== day + ' - 图库') {
      group.title = day;
    }
    group.events.push(event);
    group.eventCount = group.events.length;
    group.meta = group.eventCount + ' 条';
    if (!group.thumbnailUri) { group.thumbnailUri = item.thumbnailUri; }
  }
  dateGroups.sort((a: CollectionGroupViewModel, b: CollectionGroupViewModel): number =>
    b.time.localeCompare(a.time) || a.title.localeCompare(b.title));
}
