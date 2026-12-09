import { AppTheme } from '../../utils/AppTheme';
import { currentLocalDateKey } from '../../utils/DateUtils';
import { recordingCalendarTitle, recordingCalendarWeeks, RecordingDay, RecordingWeek } from './RecordingCalendar';

const WEEKDAYS: string[] = ['一', '二', '三', '四', '五', '六', '日'];

@Component
export struct RecordingCalendarBar {
  @Prop anchor: number = Date.now();
  @Prop fullMonth: boolean = false;
  @Prop selected: string = '';
  @Prop markedDays: string[] = [];
  onMove: (direction: number) => void = (_direction: number): void => {};
  onExpand: () => void = (): void => {};
  onSelect: (key: string) => void = (_key: string): void => {};

  @Builder private Day(day: RecordingDay) {
    Button({ type: ButtonType.Normal }) {
      Column({ space: 3 }) {
        Text(day.number.toString())
          .fontSize(14).fontWeight(day.key === this.selected || day.key === currentLocalDateKey() ?
            FontWeight.Bold : FontWeight.Normal)
          .fontColor(day.key === this.selected ? Color.White : AppTheme.text(day.inMonth ? '#172033' : '#7C879A'))
        Circle({ width: 4, height: 4 }).fill(this.markedDays.includes(day.key) ?
          (day.key === this.selected ? Color.White : AppTheme.text('#3978E8')) : Color.Transparent)
      }.justifyContent(FlexAlign.Center).width('100%').height('100%')
    }.accessibilityText(day.key + (this.markedDays.includes(day.key) ? '，有录音' : ''))
    .layoutWeight(1).height(40).padding(0).borderRadius(9)
    .backgroundColor(day.key === this.selected ? '#3978E8' : Color.Transparent)
    .onClick((): void => { this.onSelect(day.key); })
  }

  build() {
    Column({ space: 5 }) {
      Row({ space: 6 }) {
        Button('‹', { type: ButtonType.Normal }).width(40).height(38).fontSize(22).backgroundColor(Color.Transparent)
          .fontColor(AppTheme.text('#3978E8')).accessibilityText(this.fullMonth ? '上个月' : '上一周')
          .onClick((): void => { this.onMove(-1); })
        Button(recordingCalendarTitle(this.anchor) + (this.fullMonth ? ' ▴' : ' ▾'), { type: ButtonType.Normal })
          .layoutWeight(1).height(38).fontSize(14).fontColor(AppTheme.text('#172033')).backgroundColor(Color.Transparent)
          .accessibilityText(this.fullMonth ? '收起整月日历' : '展开整月日历').onClick((): void => { this.onExpand(); })
        Button('›', { type: ButtonType.Normal }).width(40).height(38).fontSize(22).backgroundColor(Color.Transparent)
          .fontColor(AppTheme.text('#3978E8')).accessibilityText(this.fullMonth ? '下个月' : '下一周')
          .onClick((): void => { this.onMove(1); })
      }.width('100%')
      Row({ space: 2 }) {
        ForEach(WEEKDAYS, (weekday: string): void => {
          Text(weekday).height(20).textAlign(TextAlign.Center).layoutWeight(1).fontSize(11).fontColor(AppTheme.text('#7C879A'))
        }, (weekday: string): string => weekday)
      }.width('100%')
      ForEach(recordingCalendarWeeks(this.anchor, this.fullMonth), (week: RecordingWeek) => {
        Row({ space: 2 }) {
          ForEach(week.days, (day: RecordingDay): void => { this.Day(day) }, (day: RecordingDay): string => day.key)
        }.width('100%')
      }, (week: RecordingWeek): string => week.key)
    }.padding({ left: 10, right: 10, bottom: 8 }).width('100%')
  }
}
