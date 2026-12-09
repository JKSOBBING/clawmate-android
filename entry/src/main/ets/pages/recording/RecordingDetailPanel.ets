import { MarkdownView } from '../../components/MarkdownView';
import { MeetingApi } from '../../platform/MeetingApi';
import { MeetingCapture, MeetingPlayback, MeetingRecord, MeetingSegment, emptyMeeting } from '../../platform/MeetingTypes';
import { AppTheme } from '../../utils/AppTheme';
import { uniqueRecordingSummaryItems } from '../../utils/recording/RecordingSummaryLists';
import { parseRecordingSummary } from '../../utils/recording/RecordingSummaryText';
import { RecordingSummary, recordingTime } from '../../utils/recording/RecordingTypes';
import { recordingDateCaption } from './RecordingCalendar';

const PAGE_LENGTH: number = 60;
const ALL_SPEAKERS: string = '*';

interface DetailTurn {
  key: string;
  segment: MeetingSegment;
}

function emptyPlayback(): MeetingPlayback {
  return { v: 1, state: 'idle', id: '', audioId: '', position: 0, duration: 0, error: '' };
}

@Component
export struct RecordingDetailPanel {
  @Prop @Watch('updateMeeting') meeting: MeetingRecord = emptyMeeting();
  @Prop capture: MeetingCapture = { streaming: false, recording: false, paused: false, audio_seconds: 0, phase: 'idle', finals: [] };
  @Prop partial: string = '';
  @Prop busy: boolean = false;
  @Prop @Watch('applyPreferredSpeaker') preferredSpeaker: string = '';
  @Prop canTranscribe: boolean = false;
  @Prop canSummarize: boolean = false;
  api: MeetingApi = new MeetingApi();
  onOpenSpeakers?: () => void;
  onSpeakerChange: (id: string) => void = (_id: string): void => {};
  onTranscribe: () => void = () => {};
  onSummarize: () => void = () => {};
  @State private tab: string = 'transcript';
  @State private showSpeakers: boolean = false;
  @State private speaker: string = ALL_SPEAKERS;
  @State private visible: number = PAGE_LENGTH;
  @State private summary: RecordingSummary | null = null;
  @State private playback: MeetingPlayback = emptyPlayback();
  @State private segmentKey: string = '';
  @State private segmentStart: number = 0;
  @State private segmentEnd: number = 0;
  @State private previewPosition: number = -1;
  @State private idlePosition: number = -1;
  @State private playerBusy: boolean = false;
  @State private playerError: string = '';
  private mounted: boolean = false;
  private epoch: number = 0;
  private timer: number = -1;
  private track: string = '';
  private lastSummary: string = '';

  aboutToAppear(): void {
    this.mounted = true;
    this.updateMeeting();
    if (this.audioAvailable() && !this.capture.streaming) { this.readPlayback(this.epoch); }
  }
  aboutToDisappear(): void { this.mounted = false; this.epoch++; this.clearPoll(); }

  private updateMeeting(): void {
    const track = this.meeting.id + '/' + (this.meeting.document.audio_id || '');
    if (track !== this.track || this.meeting.audio_deleted || this.meeting.document_audio?.available === false) {
      if (track !== this.track) {
        this.track = track; this.tab = this.meeting.summary?.text.trim() ? 'summary' : 'transcript';
        this.showSpeakers = false; this.speaker = ALL_SPEAKERS; this.visible = PAGE_LENGTH;
        this.applyPreferredSpeaker();
      }
      this.epoch++; this.clearPoll();
      this.playback = emptyPlayback(); this.segmentKey = ''; this.segmentStart = 0; this.segmentEnd = 0;
      this.previewPosition = -1; this.idlePosition = -1; this.playerBusy = false; this.playerError = '';
    }
    const raw = this.meeting.summary?.text || '';
    if (raw === this.lastSummary) { return; }
    this.lastSummary = raw;
    this.summary = null;
    if (raw.trim().startsWith('{') || raw.trim().startsWith('```')) {
      try { this.summary = parseRecordingSummary(raw, '本地纪要'); }
      catch (_) { /* Earlier summaries may be stored as unstructured text. */ }
    }
  }

  private applyPreferredSpeaker(): void {
    if (this.preferredSpeaker && this.preferredSpeaker !== this.speaker) {
      this.tab = 'transcript'; this.speaker = this.preferredSpeaker;
      this.visible = PAGE_LENGTH; this.showSpeakers = false;
    }
  }

  private clearPoll(): void {
    if (this.timer >= 0) { clearTimeout(this.timer); this.timer = -1; }
  }

  private isCurrent(epoch: number): boolean { return this.mounted && epoch === this.epoch; }
  private isLive(): boolean { return this.capture.streaming && this.capture.mid === this.meeting.id; }
  private audioId(): string { return this.meeting.document.audio_id || ''; }

  private audioAvailable(): boolean {
    return !!this.audioId() && this.meeting.audio_deleted !== true && this.meeting.document_audio?.available !== false;
  }

  private playerAvailable(): boolean { return this.audioAvailable() && !this.capture.streaming && !this.busy; }
  private active(): boolean {
    return this.playback.state === 'loading' || this.playback.state === 'playing' || this.playback.state === 'paused';
  }

  private totalDuration(): number {
    const duration = this.playback.duration || this.meeting.document_audio?.duration || 0;
    return Number.isFinite(duration) && duration > 0 ? duration : 0;
  }

  private displayedPosition(): number {
    if (this.previewPosition >= 0) { return this.previewPosition; }
    return this.idlePosition >= 0 ? this.idlePosition : this.playback.position;
  }

  private seekMinimum(): number { return this.active() && this.segmentKey ? this.segmentStart : 0; }
  private seekMaximum(): number {
    const max = this.active() && this.segmentKey ? Math.min(this.segmentEnd, this.totalDuration()) : this.totalDuration();
    return Math.max(this.seekMinimum() + 0.1, max);
  }

  private canSeek(): boolean {
    return this.playerAvailable() && !this.playerBusy && this.playback.state !== 'loading' && this.totalDuration() > 0;
  }

  private playerLabel(): string {
    if (this.meeting.audio_deleted) { return '音频已删除'; }
    if (!this.audioAvailable()) { return '暂无可播放音频'; }
    if (this.playback.state === 'loading' || this.playerBusy && !this.active()) { return '正在准备播放'; }
    if (this.playback.state === 'paused') { return this.segmentKey ? '片段已暂停' : '已暂停'; }
    if (this.playback.state === 'playing') { return this.segmentKey ? '正在播放片段' : '正在播放'; }
    return '原始录音';
  }

  private async readPlayback(epoch: number): Promise<void> {
    try {
      const current = await this.api.playbackState();
      if (!this.isCurrent(epoch)) { return; }
      const matches = current.id === this.meeting.id && current.audioId === this.audioId();
      this.playback = matches ? current : emptyPlayback();
      if (!this.active()) { this.segmentKey = ''; this.segmentStart = 0; this.segmentEnd = 0; }
      if (matches && current.state === 'error') { this.playerError = current.error || '无法播放本机音频'; }
      if (matches && (current.state === 'playing' || current.state === 'loading')) {
        this.timer = setTimeout((): void => { this.timer = -1; this.readPlayback(epoch); }, 400);
      }
    } catch (_) {
      if (this.isCurrent(epoch)) { this.playerError = '读取播放状态失败，可以停止后重试'; }
    }
  }

  private async runPlayer(operation: () => Promise<void>): Promise<void> {
    if (!this.playerAvailable() || this.playerBusy) { return; }
    const epoch = ++this.epoch;
    this.clearPoll();
    this.playerBusy = true; this.playerError = '';
    try { await operation(); }
    catch (error) { if (this.isCurrent(epoch)) { this.playerError = (error as Error).message || '播放操作失败'; } }
    finally {
      if (this.isCurrent(epoch)) {
        await this.readPlayback(epoch);
        if (this.isCurrent(epoch)) { this.playerBusy = false; }
      }
    }
  }

  private startPlayback(start: number, end: number, segmentKey: string): Promise<void> {
    return this.runPlayer(async (): Promise<void> => {
      this.segmentKey = segmentKey; this.segmentStart = start; this.segmentEnd = end;
      this.idlePosition = -1;
      await this.api.play(this.meeting.id, this.audioId(), start, end);
    });
  }

  private togglePlayback(): void {
    if (!this.active()) {
      this.startPlayback(this.idlePosition >= 0 ? this.idlePosition : 0, 0, '');
      return;
    }
    this.runPlayer(async (): Promise<void> => {
      if (!await this.api.setPlaybackPaused(this.meeting.id, this.audioId(), this.playback.state === 'playing')) {
        throw new Error('未能切换播放状态，请重试');
      }
    });
  }

  private stopPlayback(): void {
    this.runPlayer(async (): Promise<void> => {
      this.idlePosition = -1;
      this.previewPosition = -1;
      await this.api.stopPlayback();
    });
  }

  private changePosition(value: number, mode: SliderChangeMode): void {
    if (!this.canSeek()) { this.previewPosition = -1; return; }
    if (mode === SliderChangeMode.Begin || mode === SliderChangeMode.Moving) {
      this.previewPosition = value; return;
    }
    this.previewPosition = -1;
    if (!this.active()) {
      this.idlePosition = value >= this.totalDuration() ? 0 : value;
      return;
    }
    this.runPlayer(async (): Promise<void> => {
      if (!await this.api.seekPlayback(this.meeting.id, this.audioId(), value)) {
        throw new Error('未能跳转到所选位置，请重试');
      }
    });
  }

  private segments(): MeetingSegment[] { return this.isLive() ? this.capture.finals : this.meeting.document.segments; }
  private speakers(): string[] { return Array.from(new Set<string>(this.segments().map((row: MeetingSegment): string => row.speaker))); }
  private speakerName(id: string): string { return this.meeting.document.speaker_names[id] || id || '未确认说话人'; }

  private visibleTurns(): DetailTurn[] {
    const turns: DetailTurn[] = [];
    const segments = this.segments();
    for (let index = 0; index < segments.length && turns.length < this.visible; index++) {
      const segment = segments[index];
      if (this.speaker === ALL_SPEAKERS || this.speaker === segment.speaker) {
        turns.push({ key: index.toString() + '/' + (segment.start || 0).toString(), segment: segment });
      }
    }
    return turns;
  }

  private hasMoreTurns(): boolean {
    if (this.speaker === ALL_SPEAKERS) { return this.segments().length > this.visible; }
    let count = 0;
    for (const segment of this.segments()) {
      if (this.speaker === segment.speaker && ++count > this.visible) { return true; }
    }
    return false;
  }

  private playableTurn(segment: MeetingSegment): boolean {
    const start = segment.start;
    const end = segment.end;
    return start !== undefined && end !== undefined && Number.isFinite(start) && Number.isFinite(end) &&
      start >= 0 && end > start;
  }

  private toggleTurn(turn: DetailTurn): void {
    if (this.segmentKey === turn.key && this.active()) { this.stopPlayback(); return; }
    if (this.playableTurn(turn.segment)) { this.startPlayback(turn.segment.start || 0, turn.segment.end || 0, turn.key); }
  }

  private chooseSpeaker(id: string): void {
    this.speaker = id; this.visible = PAGE_LENGTH; this.showSpeakers = false;
    this.onSpeakerChange(id === ALL_SPEAKERS ? '' : id);
  }

  @Builder private Player() {
    Column({ space: 6 }) {
      Row({ space: 12 }) {
        Button({ type: ButtonType.Circle }) {
          Image(this.playback.state === 'playing' ? $r('app.media.recording_pause') : $r('app.media.recording_play'))
            .width(21).height(21)
        }.width(42).height(42).backgroundColor(AppTheme.background('#EDEFFC'))
          .enabled(this.playerAvailable() && !this.playerBusy && this.playback.state !== 'loading')
          .accessibilityText(this.playback.state === 'playing' ? '暂停播放' :
            this.playback.state === 'paused' ? '继续播放' : '播放录音')
          .onClick((): void => { this.togglePlayback(); })
        Column({ space: 0 }) {
          Row() {
            Text(this.playerLabel()).fontSize(13).fontColor(AppTheme.text('#737D90')).layoutWeight(1)
            Text(this.totalDuration() > 0 ? recordingTime(this.displayedPosition()) + ' / ' + recordingTime(this.totalDuration()) : '—')
              .fontSize(12).fontColor(AppTheme.text('#737D90'))
          }.width('100%')
          Slider({ value: Math.min(this.seekMaximum(), Math.max(this.seekMinimum(), this.displayedPosition())),
            min: this.seekMinimum(), max: this.seekMaximum(), step: 0.1, style: SliderStyle.InSet })
            .width('100%').height(24).trackThickness(6)
            .trackColor(AppTheme.background('#E8EBF3')).selectedColor(AppTheme.filledBackground('#5260ED'))
            .blockColor(AppTheme.filledBackground('#5260ED')).enabled(this.canSeek()).accessibilityText('录音播放进度')
            .onChange((value: number, mode: SliderChangeMode): void => { this.changePosition(value, mode); })
        }.layoutWeight(1)
        if (this.active()) {
          Button({ type: ButtonType.Circle }) {
            Image($r('app.media.recording_stop')).width(16).height(16)
          }.width(34).height(34).backgroundColor(Color.Transparent)
            .enabled(!this.playerBusy && this.playerAvailable()).accessibilityText('停止播放')
            .onClick((): void => { this.stopPlayback(); })
        }
      }.width('100%')
      if (this.playerError) { Text(this.playerError).fontSize(12).fontColor(AppTheme.text('#A43C35')).width('100%') }
    }.width('100%').padding(12).borderRadius(18).backgroundColor(AppTheme.background('#FFFFFF'))
  }

  @Builder private Tab(label: string, value: string) {
    Button(label).fontSize(15).fontWeight(FontWeight.Medium).height(36).padding({ left: 16, right: 16 })
      .backgroundColor(this.tab === value ? AppTheme.filledBackground('#172033') : AppTheme.background('#EDEFF5'))
      .fontColor(this.tab === value ? Color.White : AppTheme.text('#737D90'))
      .onClick((): void => { this.tab = value; this.showSpeakers = false; })
  }

  @Builder private SpeakerFilter() {
    if (this.showSpeakers) {
      Scroll() {
        Row({ space: 8 }) {
          this.SpeakerChoice('全部', ALL_SPEAKERS)
          ForEach(this.speakers(), (id: string): void => { this.SpeakerChoice(this.speakerName(id), id) }, (id: string): string => id)
        }
      }.width('100%').scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off)
      if (this.onOpenSpeakers !== undefined) {
        Button('编辑说话人').fontSize(13).height(36).backgroundColor(Color.Transparent)
          .fontColor(AppTheme.text('#5260ED')).enabled(!this.busy)
          .onClick((): void => { this.onOpenSpeakers?.(); })
      }
    }
  }

  @Builder private SpeakerChoice(label: string, id: string) {
    Button(label).fontSize(13).height(36).constraintSize({ maxWidth: 158 })
      .backgroundColor(AppTheme.background(this.speaker === id ? '#E6EBFF' : '#FFFFFF'))
      .fontColor(AppTheme.text(this.speaker === id ? '#5260ED' : '#737D90'))
      .onClick((): void => { this.chooseSpeaker(id); })
  }

  @Builder private Segment(turn: DetailTurn) {
    Column({ space: 6 }) {
      Row({ space: 9 }) {
        Text(this.speakerName(turn.segment.speaker)).fontSize(13).fontWeight(FontWeight.Medium)
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).constraintSize({ maxWidth: 146 })
          .padding({ left: 8, right: 8, top: 4, bottom: 4 }).borderRadius(6)
          .backgroundColor(AppTheme.background('#EAF0FB')).fontColor(AppTheme.text('#326ADB'))
          .onClick((): void => { this.chooseSpeaker(turn.segment.speaker); })
        if (turn.segment.start !== undefined) {
          Text(recordingTime(turn.segment.start)).fontSize(12).fontColor(AppTheme.text('#737D90'))
        }
        Blank()
        if (this.audioAvailable() && this.playableTurn(turn.segment) && !this.capture.streaming) {
          Button({ type: ButtonType.Circle }) {
            Image(this.active() && this.segmentKey === turn.key ? $r('app.media.recording_stop') : $r('app.media.recording_play'))
              .width(15).height(15)
          }.width(34).height(34)
            .backgroundColor(this.active() && this.segmentKey === turn.key ? AppTheme.background('#E6EBFF') : Color.Transparent)
            .enabled(this.playerAvailable() && !this.playerBusy)
            .accessibilityText(this.active() && this.segmentKey === turn.key ? '停止播放这段对话' : '播放这段对话')
            .onClick((): void => { this.toggleTurn(turn); })
        }
      }.width('100%').height(34)
      Text(turn.segment.text || '未识别到文字').fontSize(17).lineHeight(27).fontColor(AppTheme.text('#172033'))
        .width('100%').copyOption(CopyOptions.InApp)
    }.width('100%').alignItems(HorizontalAlign.Start).padding({ top: 4, bottom: 16 })
  }

  @Builder private Transcript() {
    Column({ space: 0 }) {
      this.SpeakerFilter()
      if (this.speaker !== ALL_SPEAKERS) {
        Button('仅看 ' + this.speakerName(this.speaker) + ' · 显示全部').fontSize(13).height(34).padding({ left: 0, right: 0 })
          .backgroundColor(Color.Transparent).fontColor(AppTheme.text('#5260ED'))
          .onClick((): void => { this.chooseSpeaker(ALL_SPEAKERS); })
      }
      ForEach(this.visibleTurns(), (turn: DetailTurn): void => { this.Segment(turn) }, (turn: DetailTurn): string => turn.key)
      if (this.hasMoreTurns()) {
        Button('继续阅读').fontSize(15).height(42).backgroundColor(Color.Transparent)
          .fontColor(AppTheme.text('#5260ED')).onClick((): void => { this.visible += PAGE_LENGTH; })
      }
      if (this.isLive() && this.partial) {
        Text(this.partial).fontSize(16).lineHeight(25).fontColor(AppTheme.text('#737D90')).width('100%')
      }
      if (this.segments().length === 0 && !this.isLive()) {
        if (this.meeting.document.transcript.trim()) {
          Text(this.meeting.document.transcript).fontSize(17).lineHeight(27).width('100%')
            .fontColor(AppTheme.text('#172033')).copyOption(CopyOptions.InApp)
        } else {
          Text('暂无转写文字').fontSize(16).fontColor(AppTheme.text('#737D90')).padding({ top: 10, bottom: 10 })
          if (this.canTranscribe) {
            Button('开始转写').height(44).width('100%').backgroundColor(AppTheme.filledBackground('#5260ED'))
              .enabled(!this.busy && !this.capture.streaming).onClick((): void => { this.onTranscribe(); })
          }
        }
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder private SummarySection(title: string, lines: string[]) {
    if (lines.length > 0) {
      Column({ space: 8 }) {
        Text(title).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033')).width('100%')
        ForEach(uniqueRecordingSummaryItems(lines), (line: string, index: number): void => {
          Row({ space: 8 }) {
            Text('•').fontSize(16).fontColor(AppTheme.text('#5260ED')).width(10)
            Text(line).fontSize(16).lineHeight(26).fontColor(AppTheme.text('#394154'))
              .layoutWeight(1).copyOption(CopyOptions.InApp)
          }.width('100%').alignItems(VerticalAlign.Top)
        }, (line: string, index: number): string => index.toString() + line)
      }.width('100%').margin({ top: 8 })
    }
  }

  @Builder private Summary() {
    Column({ space: 10 }) {
      if (this.summary !== null) {
        Text(this.summary.title).fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033')).width('100%')
        Text(this.summary.overview).fontSize(17).lineHeight(27).fontColor(AppTheme.text('#394154'))
          .width('100%').copyOption(CopyOptions.InApp)
        this.SummarySection('值得记下', this.summary.keyPoints)
        this.SummarySection('已达成的结论', this.summary.decisions)
        this.SummarySection('接下来要做', this.summary.actionItems)
        this.SummarySection('有待确认', this.summary.openQuestions)
      } else if (this.meeting.summary?.text) {
        MarkdownView({ text: this.meeting.summary?.text || '', variant: 'chat_assistant' })
      } else {
        Text('还没有摘要').fontSize(16).fontColor(AppTheme.text('#737D90')).width('100%')
        if (this.canSummarize) {
          Button('生成摘要').fontSize(15).height(44).fontColor(AppTheme.text('#5260ED'))
            .backgroundColor(AppTheme.background('#EDEFFC')).enabled(!this.busy && !this.capture.streaming)
            .onClick((): void => { this.onSummarize(); })
        }
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  build() {
    if (this.meeting.id) {
      Column({ space: 14 }) {
        Text(recordingDateCaption(this.meeting.created || '', false)).fontSize(13)
          .fontColor(AppTheme.text('#737D90')).width('100%')
        if (!this.isLive()) { this.Player() }
        Row({ space: 8 }) {
          this.Tab('转写文本', 'transcript')
          this.Tab('AI 摘要', 'summary')
          Blank()
          if (this.tab === 'transcript' && this.speakers().length > 0) {
            Button('说话人').fontSize(13).height(36).padding({ left: 6, right: 6 })
              .backgroundColor(Color.Transparent).fontColor(AppTheme.text('#5260ED'))
              .onClick((): void => { this.showSpeakers = !this.showSpeakers; })
          }
        }.width('100%').padding({ top: 2, bottom: 2 })
        if (this.tab === 'summary') { this.Summary() } else { this.Transcript() }
      }.width('100%').alignItems(HorizontalAlign.Start)
    }
  }
}
