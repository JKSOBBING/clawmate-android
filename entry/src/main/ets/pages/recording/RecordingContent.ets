import { common } from '@kit.AbilityKit';
import { router, promptAction } from '@kit.ArkUI';
import { AppHeader } from '../../components/AppHeader';
import { FrostedPage } from '../../components/FrostedPage';
import { AppTheme } from '../../utils/AppTheme';
import { recordingTime } from '../../utils/recording/RecordingTypes';
import { MeetingApi } from '../../platform/MeetingApi';
import { SettingsStore } from '../../platform/SettingsStore';
import { CodexConfirm } from '../../platform/CodexConfirm';
import { ClassroomContent, ClassroomNavigation } from './classroom/ClassroomContent';
import { ClassroomCatalog } from './classroom/ClassroomCatalog';
import { RecordingCalendarBar } from './RecordingCalendarBar';
import { RecordingQuestionPanel } from './RecordingQuestionPanel';
import { RecordingRenameSheet, RecordingSpeakersSheet, RecordingSpeakerEdit } from './RecordingActionSheets';
import { RecordingDetailPanel } from './RecordingDetailPanel';
import { RecordingSettingsView, RecordingOfflineModelsView } from './RecordingSettingsView';
import { canSummarizeRecording, MeetingSummarySource, RecordingSummaryFlow } from './RecordingSummaryFlow';
import { RecordingDock, RecordingTimelineRow, RECORDING_LIBRARY_DOCK_INSET } from './RecordingLibraryElements';
import { recordingCalendarWeeks, recordingDateCaption, recordingDateRange, recordingDayKey, shiftRecordingCalendar } from './RecordingCalendar';
import { MeetingRecord, MeetingDocument, MeetingHistory, MeetingHistoryItem, MeetingCapture, MeetingModelGroup,
  MeetingModels, RecordingModelSource, RecordingModelStatus, MeetingQuery, MeetingEvent, MeetingRecordingOptions, MeetingVoiceprintSource, MeetingTask,
  MeetingTranscriptionAccepted, emptyMeeting } from '../../platform/MeetingTypes';

interface RecordingVoiceReference { source: MeetingVoiceprintSource; label: string; recordingTitle: string; }
interface PendingRecordingSummary { revision: number; sourceHash: string; }

const RECORDING_LANGUAGES: string[] = ['auto', 'zh', 'en', 'ja', 'ko', 'yue'];

export class RecordingVisibility {
  show: () => void = (): void => {};
  hide: () => void = (): void => {};
  back: () => boolean = (): boolean => false;
}

@Component
export struct RecordingContent {
  pageLifecycle: RecordingVisibility = new RecordingVisibility();
  startInClassroom: boolean = false;
  @State message: string = '';
  @State ready: boolean = false;
  @State busy: boolean = false;
  @State query: string = '';
  @State history: MeetingHistoryItem[] = [];
  @State private surface: string = 'library';
  @State private selectedDay: string = '';
  @State private calendarAnchor: number = Date.now();
  @State private calendarExpanded: boolean = false;
  @State private markedDays: string[] = [];
  @State private historyLoading: boolean = false;
  @State private historyTotal: number = 0;
  @State private historyMore: boolean = false;
  @State private historyError: string = '';
  @State private classroomHistory: MeetingHistoryItem[] = [];
  @State private pageVisible: boolean = true;
  @State private speakersOpen: boolean = false;
  @State private renameOpen: boolean = false;
  @State private voiceReference: RecordingVoiceReference | null = null;
  @State private comparisonStatus: string = '';
  @State private settingsOpen: boolean = false;
  @State private settingsPane: string = 'main';
  @State private systemAvailable: boolean = false;
  @State private systemReason: string = '正在检查系统语音识别…';
  @State private speakerSwitchOn: boolean | undefined = undefined;
  @State private confirmingSpeakers: boolean = false;
  @State private preferredSpeaker: string = '';
  @State private renameText: string = '';
  @State private modelState: string = '';
  @State private modelStatus: string = '';
  @State private recordingModels: RecordingModelStatus = { state: '', message: '', base_url: '', default_base_url: '',
    ready_count: 0, file_count: 0, percent: 0, prepared_bytes: 0, total_bytes: 0 };
  @State private modelDownloadUrl: string = '';
  @State private modelSourceSaved: boolean = false;
  private modelSourceLoaded: boolean = false;
  @State private analysisTaskId: string = '';
  @State private analysisProgress: number = 0;
  @StorageLink('recordingTranscriptionEngine') private engine: string = 'sensevoice';
  @StorageLink('recordingSummarySource') private summarySource: string = 'cloud';
  @StorageLink('recordingLanguageIndex') private languagePreference: string = '0';
  @StorageLink('recordingLiveTranscribe') private liveTranscribe: boolean = true;
  @StorageLink('recordingSpeakerSeparation') private separateSpeakers: boolean = false;
  @StorageLink('recordingAutoSummary') private autoSummary: boolean = true;
  @StorageLink('recordingAiSearch') private aiSearch: boolean = true;
  @State private openRecordingActions: string = '';
  @State meeting: MeetingRecord = emptyMeeting();
  @State capture: MeetingCapture = { streaming: false, recording: false, paused: false, audio_seconds: 0, phase: 'idle', finals: [] };
  @State partial: string = '';
  @State models: MeetingModelGroup[] = [];
  @State private speakers: RecordingSpeakerEdit[] = [];
  private scroller: Scroller = new Scroller();
  private settingsScroller: Scroller = new Scroller();
  private classroomNavigation: ClassroomNavigation = new ClassroomNavigation();
  private detailOrigin: string = 'library';
  private historyPage: number = 0;
  private appliedQuery: string = '';
  private historyEpoch: number = 0;
  private calendarEpoch: number = 0;
  private classroomEpoch: number = 0;
  private editRevision: number = 0;
  private editHash: string = '';
  private renameTargetId: string = '';
  private persistedSpeakerNames: string = '';
  private savingSpeakers: boolean = false;
  private speakerGeneration: number = 0;
  private meetingGeneration: number = 0;
  private summaryFlow: RecordingSummaryFlow = new RecordingSummaryFlow();
  private pendingAutoSummary: Map<string, PendingRecordingSummary> = new Map();
  private api: MeetingApi = new MeetingApi();
  private active: boolean = false;
  private timer: number = -1;
  private sequence: number = 0;
  private loaded: boolean = false;
  private tickCount: number = 0;
  private initialized: boolean = false;
  private polling: boolean = false;

  aboutToAppear(): void {
    if (this.startInClassroom) { this.surface = 'classroom'; }
    this.pageLifecycle.show = (): void => { this.resumePage(); };
    this.pageLifecycle.hide = (): void => { this.pausePage(); };
    this.pageLifecycle.back = (): boolean => { return this.back(); };
    this.active = true;
    this.api.initialize().then((): void => { this.initialized = true; this.api.attach().then((): void => { this.tick(); }); })
      .catch((error: Error): void => {
        this.message = error.message === 'Method not implemented!'
          ? '语音纪要服务暂不可用。请确认当前版本已包含会议组件。' : error.message;
      });
  }
  aboutToDisappear(): void {
    this.pageLifecycle.show = (): void => {};
    this.pageLifecycle.hide = (): void => {};
    this.pageLifecycle.back = (): boolean => false;
    this.pausePage();
    this.api.close();
  }
  private pausePage(): void {
    this.active = false;
    this.pageVisible = false;
    this.summaryFlow.cancel();
    this.pauseAnalysis();
    this.historyEpoch++; this.calendarEpoch++; this.classroomEpoch++;
    this.historyLoading = false;
    if (this.timer >= 0) { clearTimeout(this.timer); this.timer = -1; }
  }
  private resumePage(): void {
    this.active = true; this.pageVisible = true;
    if (this.initialized) {
      this.api.attach().then((): void => {
        this.tick();
        if (this.ready && this.surface === 'library') { this.reloadLibrary(); }
        if (this.ready && this.surface === 'classroom') { this.refreshClassroomHistory(); }
      });
    }
  }
  private async tick(): Promise<void> {
    if (!this.active || this.polling) { return; }
    this.polling = true;
    try {
      let state = await this.api.poll(this.sequence);
      this.sequence = state.sequence; this.capture = state.capture;
      this.ready = state.engine.phase === 'ready';
      if (this.ready && this.capture.streaming && this.capture.mid && this.meeting.id !== this.capture.mid) {
        await this.open(this.capture.mid);
        this.detailOrigin = this.surface;
        this.surface = 'detail';
      }
      if (state.engine.error) { this.message = state.engine.error; }
      state.events.forEach((raw: string): void => {
        let event = JSON.parse(raw) as MeetingEvent;
        if (event.type === 'partial') { this.partial = event.text || ''; }
        if (event.notice && this.surface === 'detail') { this.message = event.notice; }
        if (event.type === 'final' || event.type === 'capture_closed' || event.type === 'done') { this.partial = ''; }
      });
      if (state.overflowed) { this.partial = ''; }
      if (this.ready && (!this.loaded || this.tickCount % 4 === 0)) {
        await this.refreshModels();
        if (!this.loaded) {
          this.refreshTranscriptionAvailability();
          await this.refreshHistory();
          this.refreshCalendar();
          if (this.surface === 'classroom') { this.refreshClassroomHistory(); }
          this.loaded = true;
        }
        if (this.meeting.id.length > 0) { await this.refreshMeeting(); }
      }
      this.tickCount += 1;
    } catch (error) { if (this.active) { this.message = (error as Error).message; } }
    this.polling = false;
    if (this.active) { this.timer = setTimeout((): void => { this.tick(); }, 500); }
  }
  private async run(work: () => Promise<void>): Promise<void> {
    if (this.busy) { return; }
    this.busy = true;
    this.message = '';
    try { await work(); } catch (error) { this.message = (error as Error).message; }
    finally { this.busy = false; }
  }
  private async refreshModels(): Promise<void> {
    let data = await this.api.request<MeetingModels>('models_status'); this.models = data.groups;
    this.modelState = data.state;
    this.modelStatus = data.message;
    if (data.recording !== undefined) {
      this.recordingModels = data.recording;
      if (!this.modelSourceLoaded) {
        this.modelDownloadUrl = data.recording.base_url;
        this.modelSourceLoaded = true;
      }
    }
  }

  private async saveRecordingModelSource(url: string): Promise<void> {
    const saved = await this.api.request<RecordingModelSource>('recording_model_source', { body: { base_url: url } });
    this.modelDownloadUrl = saved.base_url;
    this.modelSourceSaved = true;
  }
  private async refreshHistory(append: boolean = false): Promise<void> {
    if (!this.ready) { return; }
    const generation = ++this.historyEpoch;
    const page = append ? this.historyPage + 1 : 1;
    const range = this.selectedDay ? recordingDateRange(this.selectedDay, this.selectedDay) : null;
    if (!append) { this.appliedQuery = this.aiSearch ? '' : this.query.trim(); }
    const query: MeetingQuery = { view: 'all', q: this.appliedQuery, sort: 'created',
      since: range?.since, until: range?.until, page: page.toString(), page_size: '30' };
    this.historyLoading = true;
    this.historyError = '';
    if (!append) { this.historyMore = false; this.history = []; this.historyPage = 0; this.openRecordingActions = ''; }
    try {
      const data = await this.api.request<MeetingHistory>('history', { query: query });
      if (generation !== this.historyEpoch) { return; }
      const known = new Set<string>(this.history.map((item: MeetingHistoryItem): string => item.id));
      this.history = this.history.concat(data.items.filter((item: MeetingHistoryItem): boolean => !known.has(item.id)));
      this.historyPage = page;
      this.historyTotal = data.total;
      this.historyMore = page * 30 < data.total;
    } catch (error) {
      if (generation === this.historyEpoch) { this.historyError = (error as Error).message || '无法刷新录音库'; }
    } finally {
      if (generation === this.historyEpoch) { this.historyLoading = false; }
    }
  }

  private async refreshCalendar(): Promise<void> {
    const generation = ++this.calendarEpoch;
    const weeks = recordingCalendarWeeks(this.calendarAnchor, this.calendarExpanded);
    const range = recordingDateRange(weeks[0].days[0].key, weeks[weeks.length - 1].days[6].key);
    if (range === null || !this.ready) { return; }
    this.markedDays = [];
    const days = new Set<string>();
    try {
      for (let page = 1; this.active && generation === this.calendarEpoch; page++) {
        const query: MeetingQuery = { view: 'all', sort: 'created',
          since: range.since, until: range.until, page: page.toString(), page_size: '100' };
        const result = await this.api.request<MeetingHistory>('history', { query: query });
        if (generation !== this.calendarEpoch) { return; }
        for (const item of result.items) {
          const day = recordingDayKey(item.created || '');
          if (day) { days.add(day); }
        }
        this.markedDays = Array.from(days);
        if (result.items.length === 0 || page * 100 >= result.total) { break; }
      }
    } catch (error) {
      if (this.active && generation === this.calendarEpoch) { this.historyError = '录音日期标记读取失败，可刷新重试'; }
    }
  }

  private reloadLibrary(): void { this.refreshHistory(); this.refreshCalendar(); }

  private async refreshClassroomHistory(): Promise<void> {
    const generation = ++this.classroomEpoch;
    const items: MeetingHistoryItem[] = [];
    const ids = new Set<string>();
    try {
      for (let page = 1; this.active && generation === this.classroomEpoch; page++) {
        const data = await this.api.request<MeetingHistory>('history', {
          query: { view: 'all', sort: 'created', page: page.toString(), page_size: '100' }
        });
        if (generation !== this.classroomEpoch) { return; }
        for (const item of data.items) {
          if (!ids.has(item.id)) { items.push(item); ids.add(item.id); }
        }
        this.classroomHistory = items.slice();
        if (data.items.length === 0 || page * 100 >= data.total) { break; }
      }
    } catch (error) {
      if (this.active && generation === this.classroomEpoch) {
        promptAction.showToast({ message: '读取可关联的录音失败，请重新打开智慧课堂' });
      }
    }
  }

  private filesDir(): string { return (getContext(this) as common.UIAbilityContext).filesDir; }

  private back(): boolean {
    if (this.busy) { return true; }
    if (this.surface === 'classroom') {
      if (!this.classroomNavigation.back()) { this.leaveClassroom(); }
      return true;
    }
    if (this.renameOpen) { this.renameOpen = false; return true; }
    if (this.speakersOpen) { this.closeSpeakers(); return true; }
    if (this.settingsOpen) {
      if (this.settingsPane !== 'main') {
        this.showSettingsPane('main');
      } else { this.settingsOpen = false; }
      return true;
    }
    if (this.surface === 'detail') {
      this.pauseAnalysis();
      this.api.stopPlayback().catch(() => {});
      if (this.detailOrigin === 'classroom') { this.showClassroom(); }
      else { this.returnToLibrary(); }
      return true;
    }
    if (this.query.trim()) { this.query = ''; this.refreshHistory(); return true; }
    if (this.openRecordingActions) { this.openRecordingActions = ''; return true; }
    return false;
  }

  private leaveClassroom(): void {
    if (this.startInClassroom) { router.back(); }
    else { this.returnToLibrary(); }
  }

  private returnToLibrary(): void {
    this.surface = 'library'; this.classroomEpoch++; this.settingsOpen = false;
    this.scroller.scrollEdge(Edge.Top);
    if (this.ready) { this.reloadLibrary(); }
  }

  private showClassroom(): void {
    this.settingsOpen = false;
    this.surface = 'classroom';
    if (this.ready) { this.refreshClassroomHistory(); }
  }

  private async showRecording(id: string): Promise<void> {
    const from = this.surface;
    await this.open(id);
    if (from !== 'detail') { this.detailOrigin = from; }
    this.surface = 'detail'; this.settingsOpen = false;
    this.scroller.scrollEdge(Edge.Top);
  }
  private async refreshMeeting(): Promise<void> {
    const id = this.meeting.id;
    if (!id) { return; }
    const generation = ++this.meetingGeneration;
    const value = await this.api.request<MeetingRecord>('meeting', { id: id });
    if (id !== this.meeting.id || generation !== this.meetingGeneration) { return; }
    this.meeting = value;
    if (value.error && this.surface === 'detail') { this.message = value.error; }
    await this.refreshAnalysis(id);
    this.checkAutomaticSummary(value);
  }

  private async open(id: string): Promise<void> {
    if (this.capture.streaming && this.capture.mid !== id) { throw new Error('请先结束当前录音'); }
    await this.api.stopPlayback();
    if (this.meeting.id !== id) { this.analysisTaskId = ''; }
    this.preferredSpeaker = ''; this.partial = ''; this.message = '';
    this.meeting = await this.api.request<MeetingRecord>('meeting', { id: id });
  }

  private canRecord(): boolean { return this.ready && !this.busy && !this.capture.streaming; }

  private async draft(source: string, lessonId: string = ''): Promise<void> {
    const catalog = lessonId ? new ClassroomCatalog(this.filesDir()) : null;
    const lesson = catalog?.getLesson(lessonId);
    if (lessonId && !lesson) { throw new Error('课时不存在，请重新打开课程'); }
    const existing = lesson?.meetingId || '';
    const record = existing ? await this.api.request<MeetingRecord>('meeting', { id: existing }) :
      await this.api.request<MeetingRecord>('create_draft', { body: { source: source, classroom_lesson_id: lessonId || undefined } });
    if (catalog !== null) { catalog.attachMeeting(lessonId, record.id, record.title); }
    if (this.surface !== 'detail') { this.detailOrigin = this.surface; }
    this.surface = 'detail'; this.settingsOpen = false;
    if (this.meeting.id !== record.id) { this.analysisTaskId = ''; }
    this.preferredSpeaker = ''; this.partial = '';
    this.meeting = record;
    this.scroller.scrollEdge(Edge.Top);
    if (record.status === 'created' && !record.active_audio_id && !record.document.audio_id && !record.trashed_at) {
      const origin = this.detailOrigin;
      try {
        await this.startDraftCapture(record, record.source === 'recording' || record.source === 'upload' ? record.source : source, !!lessonId);
      } catch (error) {
        if (source !== 'upload' || (error as Error).message !== '已取消文件选择') { throw error as Error; }
        if (!existing) {
          await this.api.deleteRecording(record.id);
          catalog?.detachRecording(record.id);
        }
        this.meeting = emptyMeeting();
        if (origin === 'classroom') { this.showClassroom(); } else { this.returnToLibrary(); }
      }
    } else {
      await this.refreshMeeting();
    }
  }

  private startClassroomDraft(lessonId: string, source: string): void {
    if (!this.canRecord()) {
      promptAction.showToast({ message: this.capture.streaming ? '请先结束当前录音' : '离线语音服务正在准备，请稍后再试' });
      return;
    }
    this.run(() => this.draft(source, lessonId));
  }

  private languageIndex(): number {
    const index = Number(this.languagePreference);
    return Number.isInteger(index) && index >= 0 && index < RECORDING_LANGUAGES.length ? index : 0;
  }

  private useSystemModel(): boolean { return this.engine === 'system' && this.systemAvailable && !this.separateSpeakers; }

  private recordingOptions(finish: boolean = false): MeetingRecordingOptions {
    return { engine: this.useSystemModel() ? 'system' : 'sensevoice', language: RECORDING_LANGUAGES[this.languageIndex()],
      liveTranscribe: this.liveTranscribe, separateSpeakers: this.separateSpeakers, finishTranscription: finish };
  }

  private async refreshTranscriptionAvailability(): Promise<void> {
    try {
      const value = await this.api.recordingTranscriptionStatus();
      this.systemAvailable = value.systemAvailable;
      this.systemReason = value.systemReason;
      if (this.engine === 'system' && !this.systemAvailable) {
        this.engine = 'sensevoice'; SettingsStore.scheduleSave();
      }
    } catch (_) {
      this.systemAvailable = false;
      this.systemReason = '暂时无法检查 Android 系统模型';
    }
  }

  private modelReady(id: string): boolean {
    return this.models.some((group: MeetingModelGroup): boolean => group.id === id && group.ready);
  }

  private async startDraftCapture(record: MeetingRecord, source: string, classroom: boolean): Promise<void> {
    const options = this.recordingOptions(classroom);
    if (source === 'recording') {
      const liveAvailable = options.liveTranscribe && (this.useSystemModel() || this.modelReady('basic'));
      await this.api.record(record.id, options);
      if (liveAvailable || (classroom && this.modelReady('basic'))) { this.trackAutomaticSummary(record); }
      this.message = options.liveTranscribe && !liveAvailable ?
        'SenseVoice 尚未下载，本次将保存音频。可在「更多 → 离线语音模型」准备后转写。' : '';
    } else {
      await this.api.chooseAudio(record.id, 'local-sensevoice', options);
      await this.refreshMeeting();
      if (classroom && this.audioAvailable() && this.modelReady('basic')) { await this.transcribe(); }
    }
    this.reloadLibrary();
  }

  private audioId(): string { return this.meeting.document.audio_id || this.meeting.active_audio_id || ''; }

  private audioAvailable(): boolean {
    return !!this.audioId() && this.meeting.audio_deleted !== true && this.meeting.document_audio?.available !== false;
  }

  private canResume(): boolean {
    const checkpoint = this.meeting.transcription_checkpoint;
    return checkpoint !== undefined && checkpoint.completed > 0 &&
      checkpoint.language === RECORDING_LANGUAGES[this.languageIndex()] &&
      checkpoint.separate_speakers === this.separateSpeakers;
  }

  private async refreshAnalysis(id: string): Promise<void> {
    const taskId = this.analysisTaskId;
    if (!taskId || this.surface !== 'detail') { return; }
    const task = await this.api.request<MeetingTask>('task', { id: taskId });
    if (this.analysisTaskId !== taskId || this.meeting.id !== id) { return; }
    this.analysisProgress = Math.max(0, Math.min(100, task.progress * 100));
    if (task.status === 'completed' || task.status === 'cancelled' ||
      task.status === 'interrupted' || task.status === 'failed') {
      if (task.status === 'completed' && this.meeting.status === 'processing') { return; }
      this.analysisTaskId = '';
      this.message = task.status === 'completed' ?
        (this.meeting.document.transcript.trim() ? '转写已保存' : '未检测到人声，原录音已保留') :
        (task.status === 'cancelled' || task.status === 'interrupted' ?
          (this.canResume() ? '转写已暂停，已完成的进度已保存' : '转写已暂停，录音已保留') :
          (task.error || '转写未完成'));
      if (task.status !== 'completed') { this.pendingAutoSummary.delete(id); }
      this.reloadLibrary();
    }
  }

  private pauseAnalysis(): void {
    const task = this.analysisTaskId;
    if (!task) { return; }
    this.api.request<Object>('cancel_task', { id: task }).catch((error: Error): void => { this.message = error.message; });
  }

  private hasRecord(): boolean { return this.surface === 'detail' && !!this.meeting.id && !this.meeting.trashed_at; }

  private async removeAudioOnly(id: string, title: string): Promise<void> {
    if (!await CodexConfirm.ask(this.getUIContext(), '仅删除音频文件',
      '删除「' + (title || '此录音') + '」的音频后将无法播放或重新转写。已有转写文本和摘要会保留。', '取消', '删除音频')) { return; }
    await this.api.stopPlayback();
    const result = await this.api.deleteRecordingAudio(id);
    this.pendingAutoSummary.delete(id);
    if (id === this.meeting.id) { await this.refreshMeeting(); }
    this.reloadLibrary();
    this.message = result.cleanup_pending ? '音频已停用，正在清理剩余文件' : '音频已删除';
    promptAction.showToast({ message: this.message });
  }

  private async deleteRecording(id: string, title: string): Promise<void> {
    if (!await CodexConfirm.ask(this.getUIContext(), '删除录音',
      '删除「' + (title || '此录音') + '」及其音频、转写和摘要。删除后无法恢复。', '取消', '删除录音')) { return; }
    await this.api.stopPlayback();
    const result = await this.api.deleteRecording(id);
    this.pendingAutoSummary.delete(id);
    new ClassroomCatalog(this.filesDir()).detachRecording(id);
    this.settingsOpen = false; this.openRecordingActions = '';
    if (id === this.meeting.id) {
      this.meeting = emptyMeeting();
      if (this.surface === 'detail' && this.detailOrigin === 'classroom') { this.showClassroom(); }
      else { this.returnToLibrary(); }
    } else {
      this.reloadLibrary();
    }
    promptAction.showToast({ message: result.cleanup_pending ? '录音已删除，正在清理剩余文件' : '录音已删除' });
  }

  private showSettingsPane(pane: string): void {
    this.settingsPane = pane; this.settingsOpen = true;
    this.settingsScroller.scrollEdge(Edge.Top);
  }

  private openSettings(): void {
    this.openRecordingActions = '';
    this.speakerSwitchOn = undefined;
    this.showSettingsPane('main');
    this.refreshTranscriptionAvailability();
  }

  private openRename(id: string, title: string): void {
    this.renameTargetId = id; this.renameText = title;
    this.openRecordingActions = '';
    this.settingsOpen = false; this.renameOpen = true;
  }

  private async saveRename(): Promise<void> {
    const title = this.renameText.trim();
    if (!title || !this.renameTargetId) { return; }
    await this.api.request<Object>('update_meeting', { id: this.renameTargetId, body: { title: title } });
    if (this.renameTargetId === this.meeting.id) { await this.refreshMeeting(); }
    this.renameOpen = false;
    this.reloadLibrary();
  }

  private speakerLabel(id: string): string {
    return this.meeting.document.speaker_names[id] || id;
  }

  private openSpeakers(): void {
    if (!this.meeting.document.segments.length || this.capture.streaming ||
      this.speakersOpen || this.savingSpeakers) { return; }
    const ids = new Set<string>();
    const timed = new Set<string>();
    for (const row of this.meeting.document.segments) {
      if (row.speaker && row.speaker !== 'unknown' && row.speaker !== '未区分') {
        ids.add(row.speaker);
        if (row.end !== undefined && row.start !== undefined && row.end > row.start) { timed.add(row.speaker); }
      }
    }
    this.speakers = Array.from(ids).map((id: string): RecordingSpeakerEdit =>
      ({ id: id, name: this.meeting.document.speaker_names[id] || '',
        canCompare: timed.has(id) && (this.audioAvailable() || this.meeting.voiceprint_speakers?.includes(id) === true) }));
    this.persistedSpeakerNames = JSON.stringify(this.speakerNames());
    this.editRevision = this.meeting.document.revision;
    this.editHash = this.meeting.document.source_hash;
    this.comparisonStatus = ''; this.speakerGeneration++;
    this.speakersOpen = true;
  }

  private closeSpeakers(): void {
    this.speakersOpen = false;
    this.saveSpeakers();
  }

  private updateSpeaker(index: number, name: string): void {
    this.speakers = this.speakers.map((entry: RecordingSpeakerEdit, row: number): RecordingSpeakerEdit =>
      row === index ? { id: entry.id, name: name, canCompare: entry.canCompare } : entry);
  }

  private speakerNames(): Record<string, string> {
    const values: Record<string, string> = {};
    for (const row of this.speakers) { values[row.id] = row.name.trim(); }
    return values;
  }

  private async saveSpeakers(): Promise<void> {
    if (this.savingSpeakers || !this.speakers.length) { return; }
    const id = this.meeting.id;
    const generation = this.speakerGeneration;
    this.savingSpeakers = true;
    try {
      while (id === this.meeting.id && generation === this.speakerGeneration) {
        const names = this.speakerNames();
        const encoded = JSON.stringify(names);
        if (encoded === this.persistedSpeakerNames) { break; }
        const previousHash = this.editHash;
        const doc = await this.api.request<MeetingDocument>('rename_speakers', { id: id,
          body: { base_revision: this.editRevision, source_hash: previousHash, speaker_names: names } });
        if (id !== this.meeting.id || generation !== this.speakerGeneration) { break; }
        this.editRevision = doc.revision; this.editHash = doc.source_hash;
        this.persistedSpeakerNames = encoded;
        const ref = this.voiceReference;
        if (ref !== null && ref.source.id === id && ref.source.source_hash === previousHash) {
          this.voiceReference = { label: doc.speaker_names[ref.source.speaker] || ref.source.speaker,
            recordingTitle: ref.recordingTitle, source: { id: id, speaker: ref.source.speaker,
              revision: doc.revision, source_hash: doc.source_hash } };
        }
        await this.refreshMeeting();
      }
    } catch (error) {
      const message = (error as Error).message || '说话人名称保存失败';
      if (this.speakersOpen) { this.comparisonStatus = message; }
      else { this.message = message; }
    } finally { this.savingSpeakers = false; }
  }

  private async compareSpeaker(id: string): Promise<void> {
    const record = this.meeting;
    const source: MeetingVoiceprintSource = { id: record.id, speaker: id,
      revision: record.document.revision, source_hash: record.document.source_hash };
    const ref = this.voiceReference;
    if (ref === null) {
      this.voiceReference = { source: source, label: this.speakerLabel(id), recordingTitle: record.title };
      this.comparisonStatus = ''; return;
    }
    if (ref.source.id === source.id && ref.source.speaker === source.speaker) {
      this.comparisonStatus = '该说话人已选作参考，请选择另一位说话人'; return;
    }
    this.comparisonStatus = '正在本机比较声纹…';
    const result = await this.api.compareVoiceprints(ref.source, source);
    if (this.speakersOpen && this.meeting.id === source.id && this.voiceReference === ref) {
      this.comparisonStatus = result.message;
    }
  }

  private async toggleSpeakers(value: boolean): Promise<void> {
    if (this.confirmingSpeakers || this.busy || this.useSystemModel()) { return; }
    this.speakerSwitchOn = value;
    if (!value) {
      this.separateSpeakers = false; this.speakerSwitchOn = undefined; SettingsStore.scheduleSave(); return;
    }
    this.confirmingSpeakers = true;
    try {
      if (await CodexConfirm.ask(this.getUIContext(), '区分说话人',
        '录音转写时会区分不同说话人，处理时间会更长，结果可能有误。该设置只用于已保存音频的转写，边录边转写和已有结果不受影响。',
        '取消', '开启')) {
        this.separateSpeakers = true; SettingsStore.scheduleSave();
      }
    } finally {
      this.speakerSwitchOn = undefined; this.confirmingSpeakers = false;
    }
  }

  private changeEngine(engine: string): void {
    if (engine === 'system' && (!this.systemAvailable || this.separateSpeakers)) { return; }
    this.engine = engine;
    if (engine === 'system') { this.liveTranscribe = true; this.separateSpeakers = false; }
    SettingsStore.scheduleSave();
  }

  private trackAutomaticSummary(record: MeetingRecord): void {
    if (this.autoSummary) {
      this.pendingAutoSummary.set(record.id, { revision: record.document.revision, sourceHash: record.document.source_hash });
    }
  }

  private checkAutomaticSummary(record: MeetingRecord): void {
    if (!this.autoSummary || !this.active || this.busy || this.surface !== 'detail' || this.capture.streaming) { return; }
    const pending = this.pendingAutoSummary.get(record.id);
    if (!pending) { return; }
    if (record.status === 'failed' || record.status === 'interrupted') {
      this.pendingAutoSummary.delete(record.id); return;
    }
    if (record.transcription_complete !== true || !canSummarizeRecording(record) ||
      (record.document.revision === pending.revision && record.document.source_hash === pending.sourceHash)) { return; }
    this.pendingAutoSummary.delete(record.id);
    this.run(() => this.summarize(true));
  }

  private canTranscribe(): boolean {
    return this.hasRecord() && this.audioAvailable() && !this.capture.streaming &&
      this.meeting.status !== 'processing' && this.meeting.status !== 'summarizing';
  }

  private canSummarize(): boolean { return !this.capture.streaming && canSummarizeRecording(this.meeting); }

  private async transcribe(): Promise<void> {
    if (!this.canTranscribe()) { this.message = '请等待当前录音处理完成'; return; }
    if (!this.modelReady('basic') || (this.separateSpeakers && !this.modelReady('speakers'))) {
      this.showSettingsPane('models'); this.message = '请先下载所需的离线语音模型';
      return;
    }
    let action: 'start' | 'resume' | 'restart' = 'start';
    if (this.canResume()) {
      let choice: number = -1;
      try {
        const response = await promptAction.showActionMenu({ title: '转写进度已保存', buttons: [
          { text: '继续转写', color: '#172033' }, { text: '从头转写', color: '#172033' }] });
        choice = response.index;
      } catch (_) { return; }
      if (choice < 0) { return; }
      action = choice === 0 ? 'resume' : 'restart';
    }
    const options = this.recordingOptions();
    const record = this.meeting;
    const audioId = this.audioId();
    if (record.document_audio?.recoverable === true) {
      await this.api.request<Object>('recover_audio', { id: record.id, audio_id: audioId });
    }
    const result = await this.api.request<MeetingTranscriptionAccepted>('process', { id: record.id, body: {
      audio_id: audioId, compare: false, offline_model: 'sensevoice', transcription_action: action,
      sensevoice_language: options.language, separate_speakers: options.separateSpeakers } });
    this.analysisTaskId = result.task_id || '';
    this.analysisProgress = 0;
    this.trackAutomaticSummary(record);
    this.settingsOpen = false; this.message = '正在转写';
    await this.refreshMeeting();
  }

  private async summarize(automatic: boolean = false): Promise<void> {
    if (!this.canSummarize()) {
      if (!automatic) { this.message = '请先完成录音转写'; }
      return;
    }
    if (this.summarySource === 'local' && !this.modelReady('summary')) {
      if (!automatic) { this.showSettingsPane('summary-model'); }
      this.message = '请先下载本地摘要模型'; return;
    }
    const record = this.meeting;
    const source: MeetingSummarySource = this.summarySource === 'local' ? 'local' : 'cloud';
    const outcome = await this.summaryFlow.generate(this.getUIContext(), this.api, record, {
      source: source, automatic: automatic,
      ensureCurrent: (): void => {
        if (!this.active || this.meeting.id !== record.id || this.surface !== 'detail' ||
          source !== this.summarySource || (automatic && !this.autoSummary)) { throw new Error('摘要已停止'); }
      },
      progress: (message: string): void => { this.message = message; }
    });
    if (outcome !== 'cancelled') {
      this.settingsOpen = false;
      this.message = outcome === 'queued' ? '正在生成本地摘要' : '';
      await this.refreshMeeting();
      this.reloadLibrary();
    }
  }

  private phase(): string {
    if (this.capture.phase === 'paused') { return '已暂停'; }
    if (this.capture.phase === 'preparing') { return '正在准备录音'; }
    if (this.capture.phase === 'finalizing') { return '正在保存录音'; }
    return this.capture.streaming ? '正在录音' : '未录音';
  }

  private showDock(): boolean {
    return !this.settingsOpen && (this.capture.streaming || (this.surface === 'library' &&
      (!this.aiSearch || !this.query.trim())));
  }

  private recordingMeta(item: MeetingHistoryItem): string {
    if (item.audio_deleted) { return '音频已删除 · 文字已保留'; }
    const source = item.source === 'upload' ? '导入音频' : item.source === 'recording' ? '录音' : '会议记录';
    return item.audio_seconds && item.audio_seconds > 0 ? source + ' · ' + recordingTime(item.audio_seconds) : source;
  }

  @Builder private LibrarySearch() {
    if (this.aiSearch) {
      RecordingQuestionPanel({ api: this.api, view: 'all', day: this.selectedDay, scopeLabel: '全部录音',
        question: $query, visible: this.pageVisible,
        onOpenSource: (id: string): void => { this.run(() => this.showRecording(id)); } })
    } else {
      TextInput({ text: this.query, placeholder: '搜索录音' })
        .width('100%').fontSize(15).height(44).fontColor(AppTheme.text('#161B28')).borderRadius(14)
        .placeholderColor(AppTheme.text('#7C879A')).backgroundColor(AppTheme.background('#EDEFF5'))
        .maxLength(500).enterKeyType(EnterKeyType.Search).accessibilityText('搜索录音')
        .onChange((value: string): void => {
          this.query = value; if (this.ready) { this.refreshHistory(); }
        }).onSubmit((): void => { if (this.ready) { this.refreshHistory(); } })
    }
  }

  @Builder private LibrarySource() {
    Row({ space: 12 }) {
      Text('声音来源').fontSize(16).fontColor(AppTheme.text('#172033')).layoutWeight(1)
      Text('麦克风').fontSize(15).fontColor(AppTheme.text('#326ADB')).textAlign(TextAlign.End)
    }.width('100%').padding(16).borderRadius(16).backgroundColor(AppTheme.background('#FFFFFF'))
  }

  @Builder private HistoryCard() {
    Row({ space: 8 }) {
      Text('所有录音').fontSize(20).fontWeight(FontWeight.Bold)
        .fontColor(AppTheme.text('#172033')).layoutWeight(1)
      if (!this.historyLoading) {
        Text(this.historyTotal.toString() + ' 段').fontSize(13).fontColor(AppTheme.text('#7C879A'))
      }
      Button('全部日期').height(34).fontSize(13).padding({ left: 10, right: 10 })
        .fontColor(AppTheme.text('#326ADB')).backgroundColor(AppTheme.background(this.selectedDay ? '#E8EFFD' : '#EDEFF5'))
        .onClick((): void => { this.selectedDay = ''; this.refreshHistory(); })
    }.width('100%')
    RecordingCalendarBar({
      anchor: this.calendarAnchor, fullMonth: this.calendarExpanded, selected: this.selectedDay, markedDays: this.markedDays,
      onMove: (direction: number): void => {
        this.calendarAnchor = shiftRecordingCalendar(this.calendarAnchor, this.calendarExpanded, direction);
        this.refreshCalendar();
      },
      onExpand: (): void => { this.calendarExpanded = !this.calendarExpanded; this.refreshCalendar(); },
      onSelect: (day: string): void => { this.selectedDay = day; this.refreshHistory(); }
    })
    Column({ space: 10 }) {
      ForEach(this.history, (item: MeetingHistoryItem) => {
        RecordingTimelineRow({
          title: item.title, meta: this.recordingMeta(item), time: recordingDateCaption(item.created || '', !!this.selectedDay),
          preview: item.preview || '', interactionEnabled: !this.busy && !this.capture.streaming,
          canRemoveAudio: item.audio_available === true && item.audio_deleted !== true,
          actionsOpen: this.openRecordingActions === item.id,
          onActions: (open: boolean): void => {
            if (open) { this.openRecordingActions = item.id; }
            else if (this.openRecordingActions === item.id) { this.openRecordingActions = ''; }
          },
          onOpen: (): void => { this.run(() => this.showRecording(item.id)); },
          onRename: (): void => { this.openRename(item.id, item.title); },
          onRemoveAudio: (): void => { this.run(() => this.removeAudioOnly(item.id, item.title)); },
          onDelete: (): void => { this.run(() => this.deleteRecording(item.id, item.title)); }
        })
      }, (item: MeetingHistoryItem): string => item.id + '|' + item.title + '|' + item.updated + '|' + item.audio_deleted)
      if (this.historyLoading || this.historyError || this.history.length === 0) {
        Column({ space: 10 }) {
          if (!this.historyLoading && !this.historyError) {
            Image($r('app.media.source_recording')).width(36).height(36).objectFit(ImageFit.Contain).accessibilityLevel('no')
          }
          Text(this.historyLoading ? '正在读取录音…' : this.historyError ||
            (this.appliedQuery ? '没有匹配的录音' : this.selectedDay ? '这一天还没有录音' : '暂无录音'))
            .fontSize(14).fontColor(AppTheme.text('#7C879A')).textAlign(TextAlign.Center)
        }.width('100%').padding({ top: 22, bottom: 22 })
      }
      if (this.historyMore) {
        Button('加载更多录音', { type: ButtonType.Normal }).width('100%').height(46).fontSize(15)
          .fontColor(AppTheme.text('#3978E8')).backgroundColor(Color.Transparent).enabled(!this.historyLoading)
          .onClick((): void => { this.refreshHistory(true); })
      }
    }.width('100%')
  }

  private settingsTitle(): string {
    if (this.settingsPane === 'models') { return '离线语音模型'; }
    if (this.settingsPane === 'summary-model') { return '本地摘要模型'; }
    return '录音设置';
  }

  @Builder private Header() {
    AppHeader({ title: this.settingsOpen ? this.settingsTitle() :
      this.surface === 'detail' ? (this.meeting.title || '录音详情') : '录音',
      showBackButton: true, actionLabel: this.settingsOpen ? '' : '更多',
      onBackClick: (): void => { if (!this.back()) { router.back(); } },
      onActionClick: (): void => { if (!this.busy) { this.openSettings(); } } })
  }

  @Builder private Feedback() {
    if (this.surface === 'detail' && this.analysisTaskId) {
      Column({ space: 6 }) {
        Row({ space: 6 }) {
          Text(this.message || '正在转写').layoutWeight(1).fontSize(14).fontColor(AppTheme.text('#53617A'))
          Button('停止').height(34).fontSize(14).fontColor(AppTheme.text('#C24D47')).backgroundColor(Color.Transparent)
            .onClick((): void => { this.pauseAnalysis(); })
        }.width('100%')
        Progress({ value: this.analysisProgress, total: 100, type: ProgressType.Linear }).width('100%')
          .color(AppTheme.filledBackground('#3978E8')).accessibilityText('转写进度')
      }.width('100%').padding(12).backgroundColor(AppTheme.background('#EDF3FC')).borderRadius(14)
    } else if (this.message || !this.ready) {
      Text(this.message || '正在准备离线语音服务…').fontSize(13).lineHeight(20).fontColor(AppTheme.text('#53617A'))
        .width('100%').padding(13).backgroundColor(AppTheme.background('#EDF3FC')).borderRadius(14)
    }
  }

  @Builder private RenameSheetContent() {
    RecordingRenameSheet({ titleValue: this.renameText, busy: this.busy,
      onInput: (value: string): void => { this.renameText = value; },
      onSave: (): void => { this.run(() => this.saveRename()); },
      onClose: (): void => { this.renameOpen = false; } })
  }

  @Builder private SpeakersSheetContent() {
    RecordingSpeakersSheet({ entries: this.speakers, busy: this.busy, canCompare: true,
      referenceLabel: this.voiceReference === null ? '' : this.voiceReference.label + ' · ' + this.voiceReference.recordingTitle,
      status: this.comparisonStatus,
      onNameChange: (index: number, value: string): void => { this.updateSpeaker(index, value); },
      onSaveNames: (): void => { this.saveSpeakers(); },
      onFilter: (id: string): void => { this.preferredSpeaker = id; this.settingsOpen = false; },
      onVoiceprint: (id: string): void => {
        this.run(async (): Promise<void> => {
          try { await this.compareSpeaker(id); }
          catch (error) { this.comparisonStatus = (error as Error).message; }
        });
      },
      onClearReference: (): void => { this.voiceReference = null; this.comparisonStatus = ''; },
      onClose: (): void => { this.closeSpeakers(); } })
  }

  @Builder private SettingsContent() {
    Scroll(this.settingsScroller) {
      Column({ space: 12 }) {
        if (this.settingsPane === 'models') {
          RecordingOfflineModelsView({ model: this.recordingModels, busy: !this.ready || this.busy,
            feedback: this.message, downloadUrl: this.modelDownloadUrl, sourceSaved: this.modelSourceSaved,
            onUrlChange: (url: string): void => { this.modelDownloadUrl = url; this.modelSourceSaved = false; },
            onSave: (url: string): void => { this.run(() => this.saveRecordingModelSource(url)); },
            onDownload: (): void => {
              this.run(async (): Promise<void> => {
                await this.saveRecordingModelSource(this.modelDownloadUrl);
                this.recordingModels = await this.api.request<RecordingModelStatus>('recording_models_download');
              });
            },
            onCancel: (): void => {
              this.run(async (): Promise<void> => {
                this.recordingModels = await this.api.request<RecordingModelStatus>('recording_models_cancel');
              });
            },
            onImport: (): void => {
              this.run(async (): Promise<void> => {
                await this.api.chooseRecordingModels();
                await this.refreshModels();
              });
            } })
        } else if (this.settingsPane === 'summary-model') {
          Column({ space: 14 }) {
            Text(this.modelReady('summary') ? '本地摘要模型已就绪' : this.message || this.modelStatus || '请先下载本地摘要模型')
              .fontSize(15).lineHeight(22).fontColor(AppTheme.text('#53617A')).width('100%')
            Button('下载本地摘要模型').width('100%').height(48).fontSize(16)
              .backgroundColor(AppTheme.filledBackground('#5260ED'))
              .enabled(this.ready && !this.busy && !this.modelReady('summary') && this.modelState !== 'downloading')
              .onClick((): void => {
                this.run(async (): Promise<void> => {
                  await this.api.request<Object>('models_download', { body: { groups: ['summary'] } });
                  await this.refreshModels();
                });
              })
          }.width('100%').padding(18).borderRadius(20).backgroundColor(AppTheme.background('#FFFFFF'))
        } else {
          RecordingSettingsView({ busy: !this.ready || this.busy || this.capture.streaming,
            engine: this.engine, systemAvailable: this.systemAvailable, systemReason: this.systemReason,
            liveTranscribe: this.liveTranscribe, separateSpeakers: this.separateSpeakers,
            speakerSwitchOn: this.speakerSwitchOn, confirmingSpeakers: this.confirmingSpeakers,
            languageIndex: this.languageIndex(),
            autoSummary: this.autoSummary, aiSearch: this.aiSearch,
            modelsReady: this.modelReady('basic') && (!this.separateSpeakers || this.modelReady('speakers')),
            hasRecord: this.hasRecord(), hasAudio: this.audioAvailable(), audioDeleted: this.meeting.audio_deleted === true,
            hasTranscript: !!this.meeting.document.transcript.trim(), canResume: this.canResume(),
            feedback: this.message || (this.ready ? '' : '正在准备离线语音服务…'),
            onEngineChange: (engine: string): void => { this.changeEngine(engine); },
            onLiveChange: (value: boolean): void => { this.liveTranscribe = value; SettingsStore.scheduleSave(); },
            onSpeakerChange: (value: boolean): void => { this.toggleSpeakers(value); },
            onLanguageChange: (index: number): void => {
              this.languagePreference = index.toString(); SettingsStore.scheduleSave();
            },
            onSummaryChange: (): void => {
              this.summaryFlow.cancel(); SettingsStore.scheduleSave();
            },
            onAutoSummaryChange: (value: boolean): void => {
              this.autoSummary = value;
              if (!value) { this.pendingAutoSummary.clear(); this.summaryFlow.cancel(); }
              SettingsStore.scheduleSave();
            },
            onSearchModeChange: (value: boolean): void => {
              this.aiSearch = value; this.query = ''; this.refreshHistory(); SettingsStore.scheduleSave();
            },
            onModels: (): void => { this.showSettingsPane('models'); this.run(() => this.refreshModels()); },
            onRename: (): void => { this.openRename(this.meeting.id, this.meeting.title); },
            onSpeakers: (): void => { this.openSpeakers(); },
            onTranscribe: (): void => { this.run(() => this.transcribe()); },
            onSummarize: (): void => { this.run(() => this.summarize()); },
            onDeleteAudio: (): void => { this.run(() => this.removeAudioOnly(this.meeting.id, this.meeting.title)); },
            onDelete: (): void => { this.run(() => this.deleteRecording(this.meeting.id, this.meeting.title)); } })
        }
      }.width('92%').constraintSize({ maxWidth: 720 }).padding({ top: 16, bottom: 30 })
    }.width('100%').height('100%').align(Alignment.Top).scrollBar(BarState.Off)
  }

  @Builder private Content() {
    if (this.settingsOpen) {
      this.SettingsContent()
    } else {
      Stack({ alignContent: Alignment.Bottom }) {
        Scroll(this.scroller) {
          Column({ space: 12 }) {
            if (this.surface === 'detail' && this.meeting.id) {
              this.Feedback()
              RecordingDetailPanel({ meeting: this.meeting, capture: this.capture, partial: this.partial, api: this.api,
                busy: this.busy, canTranscribe: this.canTranscribe(), canSummarize: this.canSummarize(),
                preferredSpeaker: this.preferredSpeaker, onOpenSpeakers: (): void => { this.openSpeakers(); },
                onSpeakerChange: (id: string): void => { this.preferredSpeaker = id; },
                onTranscribe: (): void => { this.run(() => this.transcribe()); },
                onSummarize: (): void => { this.run(() => this.summarize()); } })
              if (this.meeting.status === 'created' && !this.audioId() && this.canRecord() && this.meeting.source) {
                Button(this.meeting.source === 'upload' ? '继续导入音频' : '继续录音').width('100%').height(44)
                  .backgroundColor(AppTheme.filledBackground('#3978E8')).onClick((): void => {
                    this.run(() => this.startDraftCapture(this.meeting, this.meeting.source || 'recording', this.detailOrigin === 'classroom'));
                  })
              }
            } else {
              this.LibrarySearch()
              this.Feedback()
              if (!this.aiSearch || !this.query.trim()) {
                this.LibrarySource()
                this.HistoryCard()
              }
            }
          }.width('92%').constraintSize({ maxWidth: 720 })
            .padding({ top: 14, bottom: this.showDock() ? RECORDING_LIBRARY_DOCK_INSET + 12 : 24 })
        }.width('100%').height('100%').align(Alignment.Top).scrollBar(BarState.Off)
        if (this.showDock()) {
          RecordingDock({ active: this.capture.streaming, paused: this.capture.paused,
            recording: this.capture.recording, finalizing: this.capture.phase === 'finalizing',
            startEnabled: this.canRecord(), busy: this.busy, phaseText: this.phase(), durationText: recordingTime(this.capture.audio_seconds),
            onImport: (): void => { this.run(() => this.draft('upload')); },
            onRecord: (): void => { this.run(() => this.draft('recording')); },
            onPause: (): void => { this.run(() => this.api.capture(this.capture.paused ? 'resume' : 'pause')); },
            onStop: (): void => { this.run(async (): Promise<void> => {
              await this.api.capture('stop'); await this.refreshMeeting(); this.reloadLibrary();
            }); } })
        }
      }.width('100%').height('100%')
    }
  }

  build() {
    Column() {
      if (this.surface === 'classroom') {
        ClassroomContent({ history: this.classroomHistory, navigation: this.classroomNavigation,
          onOpenRecording: (id: string): void => { this.run(() => this.showRecording(id)); },
          onStartRecording: (id: string): void => { this.startClassroomDraft(id, 'recording'); },
          onImportRecording: (id: string): void => { this.startClassroomDraft(id, 'upload'); },
          loadMeeting: (id: string): Promise<MeetingRecord> => this.api.request<MeetingRecord>('meeting', { id: id }),
          onClose: (): void => { this.leaveClassroom(); } })
      } else {
        FrostedPage({ pageBackgroundColor: '#F6F7FA', scrollers: this.settingsOpen ? [this.settingsScroller] : [this.scroller],
          headerBuilder: () => { this.Header(); }, contentBuilder: () => { this.Content(); } })
        Row().width(0).height(0)
          .bindSheet($$this.renameOpen, this.RenameSheetContent(), { height: 300, showClose: true,
            backgroundColor: AppTheme.pageBackground('#FFFFFF') })
        Row().width(0).height(0)
          .bindSheet($$this.speakersOpen, this.SpeakersSheetContent(), { height: SheetSize.LARGE, showClose: true,
            backgroundColor: AppTheme.pageBackground('#FFFFFF'), onDisappear: (): void => { this.closeSpeakers(); } })
      }
    }.width('100%').height('100%')
  }
}
