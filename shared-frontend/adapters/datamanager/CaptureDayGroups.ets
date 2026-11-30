import { CollectionEventViewModel, CollectionGroupViewModel, IndexedEvent } from './DataManagerTypes';
import { wechatCaptureContact } from './CollectionChatIdentity';
import { sourceAppDisplayName } from './DataManagerUtils';

// A read-only projection. Source references are dated at capture; event_date can describe a different day.
export function captureDayGroups(events: IndexedEvent[], topics: CollectionGroupViewModel[],
  makeRow: (event: IndexedEvent) => CollectionEventViewModel, targetId: string = ''): CollectionGroupViewModel[] {
  const rows = new Map<string, CollectionEventViewModel>();
  topics.forEach(group => group.events.forEach(row => { rows.set(row.id, row); }));
  const groups = new Map<string, CollectionGroupViewModel>();
  const sources = new Map<string, Set<string>>();
  const targetDay = targetId.split('/')[1];
  for (const event of events) {
    const dates = new Set<string>();
    for (const ref of event.source_refs || []) {
      const match = /^(\d{4}-\d{2}-\d{2})\//.exec(ref);
      if (match) { dates.add(match[1]); }
    }
    if (!dates.size) { dates.add(event.last_seen_date || '日期未知'); }
    if (targetId && !dates.has(targetDay)) { continue; }

    const source = sourceAppDisplayName(event.source_state_file);
    const wechat = !!event.wechat_card || source === '微信' || event.sources[0] === '微信' ||
      (event.source_refs || []).some(ref => /(?:^|\/)com\.tencent\.(?:wechat|mm)__/.test(ref));
    const contact = wechat ? wechatCaptureContact(event) : '';
    for (const day of dates) {
      const dayId = 'capture-day/' + day;
      // Restored routes from older versions identify the whole day.
      const wholeDay = targetId === dayId;
      const id = wholeDay ? dayId : dayId + (wechat ?
        (contact ? '/wechat/' + encodeURIComponent(contact) : '/wechat') : '/other');
      if (targetId && targetId !== id) { continue; }
      let group = groups.get(id);
      if (!group) {
        const title = wechat && !wholeDay ? day + ' - 微信 · ' + (contact || '会话未识别') : day;
        group = { id: id, title: title, source: '', time: day, meta: '', status: '已整理',
          domain: '', eventCount: 0, thumbnailUri: '', events: [] };
        groups.set(id, group);
        sources.set(id, new Set<string>());
      }
      sources.get(id)!.add(wechat ? '微信' : source);
      let row = rows.get(event.event_id);
      if (!row) {
        row = makeRow(event);
        rows.set(event.event_id, row);
      }
      group.events.push(row);
      group.eventCount++;
      if (!group.thumbnailUri) { group.thumbnailUri = row.thumbnailUri; }
    }
  }
  const result = Array.from(groups.values());
  result.forEach(group => {
    const names = Array.from(sources.get(group.id)!.values());
    if (group.title === group.time && names.length === 1 && names[0] && names[0] !== '未知来源') {
      group.title += ' - ' + names[0];
    }
    group.meta = group.eventCount + ' 条';
  });
  return result.sort((a, b) => b.time.localeCompare(a.time) || a.title.localeCompare(b.title));
}
