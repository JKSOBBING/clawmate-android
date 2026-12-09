import { formatLocalDateKey, offsetLocalDate, padDatePart } from '../../utils/DateUtils';

export interface RecordingDay {
  key: string;
  number: number;
  inMonth: boolean;
}

export interface RecordingWeek { key: string; days: RecordingDay[]; }
export interface RecordingDateRange { since: string; until: string; }

function localDate(key: string): Date | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(key)) { return null; }
  const date = new Date(Number(key.slice(0, 4)), Number(key.slice(5, 7)) - 1, Number(key.slice(8, 10)));
  return formatLocalDateKey(date) === key ? date : null;
}

export function recordingDayKey(value: string): string {
  if (value.length === 10) { return localDate(value) === null ? '' : value; }
  const date = new Date(value);
  return Number.isFinite(date.getTime()) ? formatLocalDateKey(date) : '';
}

export function recordingDateRange(first: string, last: string): RecordingDateRange | null {
  const start = localDate(first);
  const end = localDate(last);
  if (start === null || end === null || start.getTime() > end.getTime()) { return null; }
  return { since: start.toISOString(), until: offsetLocalDate(end, 1).toISOString() };
}

export function recordingDateCaption(value: string, dateSelected: boolean): string {
  const day = recordingDayKey(value);
  if (!day) { return '日期未知'; }
  if (value === day) { return day; }
  const date = new Date(value);
  const time = padDatePart(date.getHours()) + ':' + padDatePart(date.getMinutes());
  return dateSelected ? time : day + ' ' + time;
}

function weekStart(day: Date): Date { return offsetLocalDate(day, -((day.getDay() + 6) % 7)); }

export function recordingCalendarWeeks(anchor: number, fullMonth: boolean): RecordingWeek[] {
  const reference = new Date(anchor);
  const year = reference.getFullYear(), month = reference.getMonth();
  const start = weekStart(fullMonth ? new Date(year, month, 1) : reference);
  const end = fullMonth ? offsetLocalDate(weekStart(new Date(year, month + 1, 0)), 6) : offsetLocalDate(start, 6);
  const weeks: RecordingWeek[] = [];
  for (let cursor = start; cursor.getTime() <= end.getTime();) {
    const days: RecordingDay[] = [];
    for (let column = 0; column < 7; column++) {
      days.push({ key: formatLocalDateKey(cursor), number: cursor.getDate(), inMonth: cursor.getMonth() === month });
      cursor = offsetLocalDate(cursor, 1);
    }
    weeks.push({ key: days[0].key, days: days });
  }
  return weeks;
}

export function shiftRecordingCalendar(anchor: number, fullMonth: boolean, direction: number): number {
  const date = new Date(anchor);
  return fullMonth ? new Date(date.getFullYear(), date.getMonth() + direction, 1).getTime() :
    offsetLocalDate(date, direction * 7).getTime();
}

export function recordingCalendarTitle(anchor: number): string {
  const date = new Date(anchor);
  return date.getFullYear().toString() + '年' + (date.getMonth() + 1).toString() + '月';
}
