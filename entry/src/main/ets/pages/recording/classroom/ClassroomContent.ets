import { common } from '@kit.AbilityKit';
import { promptAction } from '@kit.ArkUI';
import fs from '@ohos.file.fs';
import { AppHeader } from '../../../components/AppHeader';
import { FrostedPage } from '../../../components/FrostedPage';
import { CodexPickers } from '../../../platform/CodexPickers';
import { emptyMeeting, MeetingHistoryItem, MeetingRecord } from '../../../platform/MeetingTypes';
import { AppTheme } from '../../../utils/AppTheme';
import { showToastSafely } from '../../../utils/PromptSafe';
import { exportCodexArtifact, openCodexArtifact } from '../../codex/CodexArtifactActions';
import { CodexLocalArtifact } from '../../codex/CodexTypes';
import { ClassroomAsset } from './ClassroomAssets';
import { ClassroomCatalog, ClassroomCourse, ClassroomLesson, CLASSROOM_NOTE_LIMIT } from './ClassroomCatalog';
import { ClassroomCodexView } from './ClassroomCodexView';

export class ClassroomNavigation {
  back: () => boolean = (): boolean => false;
  courseId: string = '';
  lessonId: string = '';
  inCollection: boolean = false;
}

interface ClassroomAction { title: string; action: () => void; primary?: boolean; danger?: boolean; enabled?: boolean; }

function assetMime(extension: string): string {
  switch (extension) {
    case 'pdf': return 'application/pdf';
    case 'doc': return 'application/msword';
    case 'docx': return 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
    case 'ppt': return 'application/vnd.ms-powerpoint';
    case 'pptx': return 'application/vnd.openxmlformats-officedocument.presentationml.presentation';
    case 'xls': return 'application/vnd.ms-excel';
    case 'xlsx': return 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
    case 'jpg':
    case 'jpeg': return 'image/jpeg';
    case 'png': return 'image/png';
    case 'webp': return 'image/webp';
    default: return 'text/plain';
  }
}

@Component
export struct ClassroomContent {
  @Prop history: MeetingHistoryItem[] = [];
  navigation: ClassroomNavigation = new ClassroomNavigation();
  onClose: () => void = (): void => {};
  onOpenRecording: (id: string) => void = (_id: string): void => {};
  onStartRecording: (lessonId: string) => void = (_id: string): void => {};
  onImportRecording: (lessonId: string) => void = (_id: string): void => {};
  loadMeeting: (id: string) => Promise<MeetingRecord> = async (_id: string): Promise<MeetingRecord> => emptyMeeting();
  @State private courses: ClassroomCourse[] = [];
  @State private lessons: ClassroomLesson[] = [];
  @State private lessonCounts: Record<string, number> = {};
  @State private linked: string[] = [];
  @State private courseId: string = '';
  @State private lessonId: string = '';
  @State private collectionOpen: boolean = false;
  @State private course: ClassroomCourse | undefined = undefined;
  @State private lesson: ClassroomLesson | undefined = undefined;
  @State private assets: ClassroomAsset[] = [];
  @State private savedNotes: string = '';
  @State private notes: string = '';
  @State private mode: string = '';
  @State private titleDraft: string = '';
  @State private meetingQuery: string = '';
  @State private preview: string = '';
  @State private busy: boolean = false;
  @State private status: string = '';
  @State private revision: number = 0;
  private alive: boolean = false;
  private scroller: Scroller = new Scroller();

  aboutToAppear(): void {
    this.alive = true;
    this.courseId = this.navigation.courseId;
    this.lessonId = this.navigation.lessonId;
    this.collectionOpen = this.navigation.inCollection;
    this.navigation.back = (): boolean => { this.back(); return true; };
    this.withError((): void => { this.refresh(true); });
  }

  aboutToDisappear(): void {
    this.alive = false;
    this.navigation.back = (): boolean => false;
  }

  private context(): common.UIAbilityContext { return getContext(this) as common.UIAbilityContext; }
  private store(): ClassroomCatalog { return new ClassroomCatalog(this.context().filesDir); }

  private refresh(resetNotes: boolean = false): void {
    const store = this.store();
    this.courses = store.listCourses();
    this.linked = store.linkedMeetingIds();
    if (this.lessonId) {
      this.lesson = store.getLesson(this.lessonId);
      if (this.lesson) {
        this.courseId = this.lesson.courseId;
        this.collectionOpen = true;
      } else { this.lessonId = ''; }
    } else { this.lesson = undefined; }
    this.course = this.courseId ? store.getCourse(this.courseId) : undefined;
    if (!this.course) { this.courseId = ''; }
    this.lessonCounts = store.lessonCounts();
    this.lessons = this.collectionOpen ? store.listLessons(this.courseId) : [];
    this.assets = this.lesson?.assets || this.course?.assets || [];
    this.savedNotes = this.lesson?.notes || this.course?.notes || '';
    if (resetNotes) { this.notes = this.savedNotes; }
    this.navigation.courseId = this.courseId;
    this.navigation.lessonId = this.lessonId;
    this.navigation.inCollection = this.collectionOpen;
    this.revision++;
  }

  private withError(action: () => void): void {
    this.status = '';
    try { action(); }
    catch (error) { this.fail(error as Error); }
  }

  private fail(error: Error): void {
    this.status = error.message || '课堂资料操作未完成，请重试';
    showToastSafely(this.status);
  }

  private async perform(action: () => Promise<void>): Promise<void> {
    if (this.busy) { return; }
    this.busy = true;
    this.status = '';
    try { await action(); }
    catch (error) { if (this.alive) { this.fail(error as Error); } }
    finally { if (this.alive) { this.busy = false; } }
  }

  private notesReady(): boolean {
    if (this.notes === this.savedNotes) { return true; }
    showToastSafely('请先保存笔记，或放弃修改');
    return false;
  }

  private back(): void {
    if (this.busy) { return; }
    if (this.mode || this.preview) {
      this.mode = ''; this.preview = ''; return;
    }
    if (!this.notesReady()) { return; }
    this.withError((): void => {
      if (this.lessonId) {
        this.lessonId = '';
        this.refresh(true);
      } else if (this.collectionOpen) {
        this.collectionOpen = false;
        this.courseId = '';
        this.meetingQuery = '';
        this.refresh(true);
      } else { this.onClose(); }
    });
  }

  private showCourse(id: string): void {
    if (this.busy || !this.notesReady()) { return; }
    this.withError((): void => {
      this.courseId = id; this.lessonId = ''; this.collectionOpen = true; this.mode = '';
      this.refresh(true); this.scroller.scrollTo({ xOffset: 0, yOffset: 0 });
    });
  }

  private showLesson(id: string): void {
    if (this.busy || !this.notesReady()) { return; }
    this.withError((): void => {
      this.lessonId = id; this.mode = '';
      this.refresh(true); this.scroller.scrollTo({ xOffset: 0, yOffset: 0 });
    });
  }

  private showOldRecording(item: MeetingHistoryItem): void {
    if (this.busy || !this.notesReady()) { return; }
    this.withError((): void => { this.showLesson(this.store().attachMeeting('', item.id, item.title).id); });
  }

  private startEditor(mode: string, title: string): void {
    if (!this.notesReady()) { return; }
    this.mode = mode; this.titleDraft = title; this.status = '';
    this.scroller.scrollTo({ xOffset: 0, yOffset: 0 });
  }

  private confirmName(): void {
    this.withError((): void => {
      const store = this.store();
      if (this.mode === 'newCourse') {
        this.showCourse(store.saveCourse(this.titleDraft).id);
      } else if (this.mode === 'renameCourse') {
        store.saveCourse(this.titleDraft, this.courseId);
        this.mode = ''; this.refresh(true);
      } else {
        const item = store.saveLesson(this.courseId, this.titleDraft, this.mode === 'renameLesson' ? this.lessonId : '');
        this.showLesson(item.id);
      }
    });
  }

  private async removeCourse(): Promise<void> {
    const id = this.course?.id || '';
    if (!id || !this.notesReady()) { return; }
    await this.perform(async (): Promise<void> => {
      const choice = await promptAction.showDialog({ title: '删除课程？',
        message: '课时、录音、笔记和课件将保留在「未归类」。',
        buttons: [{ text: '取消', color: $r('app.color.ui_text_secondary') },
          { text: '删除课程', color: '#D94848' }] });
      if (choice.index !== 1 || !this.alive) { return; }
      this.store().removeCourse(id);
      this.courseId = ''; this.lessonId = ''; this.refresh(true);
      showToastSafely('已将资料移入未归类');
    });
  }

  private moveLesson(courseId: string): void {
    if (!this.notesReady()) { return; }
    this.withError((): void => {
      this.store().moveLesson(this.lessonId, courseId);
      this.mode = ''; this.refresh(true);
      showToastSafely('课时已移动');
    });
  }

  private attachRecording(item: MeetingHistoryItem): void {
    this.withError((): void => {
      this.store().attachMeeting(this.lessonId, item.id, item.title);
      this.mode = ''; this.refresh();
      showToastSafely('录音已关联');
    });
  }

  private availableMeetings(): MeetingHistoryItem[] {
    const query = this.meetingQuery.trim().toLowerCase();
    return this.history.filter((item: MeetingHistoryItem): boolean =>
      !this.linked.includes(item.id) && (!query || item.title.toLowerCase().includes(query)));
  }

  private ownerId(): string { return this.lessonId || this.courseId; }
  private saveNotes(): void {
    this.withError((): void => {
      this.store().saveNotes(this.ownerId(), this.notes);
      this.refresh(true);
      showToastSafely('笔记已保存');
    });
  }

  private async chooseAsset(kind: 'photo' | 'camera' | 'file'): Promise<void> {
    const ownerId = this.ownerId();
    await this.perform(async (): Promise<void> => {
      const context = this.context();
      let path = '';
      let name = '';
      if (kind === 'camera') {
        path = await CodexPickers.takePhoto(context.cacheDir);
        name = '随堂照片.jpg';
      } else {
        const picked = await CodexPickers.pickDocument(kind === 'photo' ? 'image' : 'file');
        if (picked.status !== 'done') { return; }
        path = picked.value || '';
        name = picked.name || '';
      }
      if (!path) { return; }
      try {
        if (!this.alive || ownerId !== this.ownerId()) { return; }
        await this.store().importAsset(ownerId, path, name, kind === 'file' ? 'file' : 'photo');
        if (this.alive && ownerId === this.ownerId()) { this.refresh(); showToastSafely('资料已保存'); }
      } finally {
        if (kind === 'camera' && path.startsWith(context.cacheDir + '/chat-camera/') &&
          /^[a-f0-9-]+\.jpg$/.test(path.slice((context.cacheDir + '/chat-camera/').length))) {
          try { fs.unlinkSync(path); } catch (ignored) {}
        }
        if (kind !== 'camera' && /\/codex-pick\/codex-[0-9]+\.upload$/.test(path)) {
          try { fs.unlinkSync(path); } catch (ignored) {}
        }
      }
    });
  }

  private async openAsset(asset: ClassroomAsset, exportFile: boolean = false): Promise<void> {
    await this.perform(async (): Promise<void> => {
      const path = this.store().assetPath(this.ownerId(), asset);
      if (asset.kind === 'photo' && !exportFile) { this.preview = 'file://' + path; return; }
      const file: CodexLocalArtifact = { id: asset.id, turnId: '', name: asset.name, size: asset.size,
        mimeType: assetMime(asset.extension), sha256: '', createdAt: asset.createdAt, localPath: path };
      if (exportFile) { await exportCodexArtifact(this.context(), file); }
      else { await openCodexArtifact(this.context(), file); }
    });
  }

  private async removeAsset(asset: ClassroomAsset): Promise<void> {
    const owner = this.ownerId();
    await this.perform(async (): Promise<void> => {
      const choice = await promptAction.showDialog({ title: '移除课堂资料？',
        message: asset.name + ' 将从本机课堂资料中移除。',
        buttons: [{ text: '取消', color: $r('app.color.ui_text_secondary') },
          { text: '移除', color: '#D94848' }] });
      if (choice.index !== 1 || !this.alive || this.ownerId() !== owner) { return; }
      this.store().removeAsset(owner, asset);
      this.preview = ''; this.refresh();
    });
  }

  @Builder private Action($$: ClassroomAction) {
    Button($$.title).fontSize(13).height(38).padding({ left: 12, right: 12 }).borderRadius(12)
      .enabled($$.enabled !== false && !this.busy)
      .fontColor($$.primary ? Color.White : AppTheme.text($$.danger ? '#B93D43' : '#28645F'))
      .backgroundColor(AppTheme.background($$.primary ? '#316B69' : '#EAF3EF')).onClick($$.action)
  }

  @Builder private Label(title: string) {
    Text(title).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#25364C')).width('100%')
  }

  @Builder private RowLink(title: string, subtitle: string, action: () => void) {
    Button({ type: ButtonType.Normal }) {
      Row({ space: 10 }) {
        Column({ space: 4 }) {
          Text(title).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppTheme.text('#172033'))
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          if (subtitle) {
            Text(subtitle).fontSize(12).fontColor(AppTheme.text('#64748B')).width('100%')
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Text('›').fontSize(22).fontColor(AppTheme.text('#316B69'))
      }.width('100%').padding({ left: 16, right: 16, top: 12, bottom: 12 })
    }.width('100%').borderRadius(14).padding(0).enabled(!this.busy)
      .backgroundColor(AppTheme.background('#FFFFFF')).onClick(action)
  }

  @Builder private NameEditor() {
    Column({ space: 10 }) {
      this.Label(this.mode === 'newCourse' ? '新建课程' : this.mode === 'newLesson' ? '新建课时' : '修改名称')
      TextInput({ text: this.titleDraft, placeholder: this.mode.includes('Course') ? '课程名称' : '课时名称' })
        .maxLength(48).onChange((text: string): void => { this.titleDraft = text; })
      Row({ space: 8 }) {
        this.Action({ title: '取消', action: (): void => { this.mode = ''; } })
        this.Action({ title: '保存', primary: true, enabled: !!this.titleDraft.trim(), action: (): void => { this.confirmName(); } })
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start).padding(16).borderRadius(16)
      .backgroundColor(AppTheme.background('#FFFFFF'))
  }

  @Builder private Courses() {
    Column({ space: 10 }) {
      Text('我的课程').fontSize(26).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033')).width('100%')
      Text('按课程整理录音、笔记和课件。').fontSize(14).fontColor(AppTheme.text('#526B68')).width('100%')
      this.Action({ title: '+ 新建课程', primary: true, action: (): void => { this.startEditor('newCourse', ''); } })
    }.width('100%').alignItems(HorizontalAlign.Start).padding(18).borderRadius(18)
      .backgroundColor(AppTheme.background('#E7F2EF'))
    ForEach(this.courses, (course: ClassroomCourse): void => {
      this.RowLink(course.name, (this.lessonCounts[course.id] || 0).toString() + ' 节课', (): void => { this.showCourse(course.id); })
    }, (course: ClassroomCourse): string => course.id + ':' + course.name + ':' + (this.lessonCounts[course.id] || 0).toString())
    this.RowLink('未归类', ((this.lessonCounts['unassigned'] || 0) + this.availableMeetings().length).toString() + ' 项',
      (): void => { this.meetingQuery = ''; this.showCourse(''); })
  }

  @Builder private Collection() {
    Row({ space: 6 }) {
      this.Action({ title: '新建课时', primary: true, action: (): void => { this.startEditor('newLesson', ''); } })
      if (this.course) {
        this.Action({ title: '重命名', action: (): void => { this.startEditor('renameCourse', this.course?.name || ''); } })
        this.Action({ title: '删除课程', danger: true, action: (): void => { this.removeCourse(); } })
      }
    }.width('100%')
    this.Label('课时')
    if (this.lessons.length === 0 && (this.course || this.availableMeetings().length === 0)) {
      Text('暂无课时，可先新建课时。').fontSize(13).fontColor(AppTheme.text('#64748B')).width('100%')
    }
    ForEach(this.lessons, (lesson: ClassroomLesson): void => {
      this.RowLink(lesson.title, lesson.meetingId ? '已关联录音' : (lesson.assets.length + ' 份资料'), (): void => { this.showLesson(lesson.id); })
    }, (lesson: ClassroomLesson): string => lesson.id + ':' + lesson.title + ':' + lesson.meetingId + ':' + lesson.assets.length.toString())
    if (!this.course && this.availableMeetings().length > 0) {
      this.Label('尚未归类的录音')
      ForEach(this.availableMeetings().slice(0, 50), (item: MeetingHistoryItem): void => {
        this.RowLink(item.title || '录音', '可打开并移入课程', (): void => { this.showOldRecording(item); })
      }, (item: MeetingHistoryItem): string => item.id)
      if (this.availableMeetings().length > 50) {
        TextInput({ text: this.meetingQuery, placeholder: '搜索未归类录音' })
          .onChange((value: string): void => { this.meetingQuery = value; })
      }
    }
  }

  @Builder private LessonNavigation() {
    Row({ space: 8 }) {
      this.Action({ title: '重命名', action: (): void => { this.startEditor('renameLesson', this.lesson?.title || ''); } })
      this.Action({ title: '移动课时', action: (): void => { this.mode = 'move'; } })
    }.width('100%')
    if (this.mode === 'move') {
      this.Label('移动到')
      if (this.courseId) {
        this.RowLink('未归类', '', (): void => { this.moveLesson(''); })
      }
      ForEach(this.courses.filter((item: ClassroomCourse): boolean => item.id !== this.courseId), (item: ClassroomCourse): void => {
        this.RowLink(item.name, '', (): void => { this.moveLesson(item.id); })
      }, (item: ClassroomCourse): string => item.id)
      if (!this.courseId && this.courses.length === 0) {
        Text('先在智慧课堂首页创建课程。').fontSize(13).fontColor(AppTheme.text('#64748B')).width('100%')
      }
      this.Action({ title: '取消', action: (): void => { this.mode = ''; } })
    }
    this.Label('课堂录音')
    if (this.lesson?.meetingId) {
      this.RowLink(this.history.find((item: MeetingHistoryItem): boolean => item.id === this.lesson?.meetingId)?.title || '查看关联录音',
        '原录音、转写及纪要', (): void => {
          if (this.notesReady() && this.lesson?.meetingId) { this.onOpenRecording(this.lesson.meetingId); }
        })
    } else {
      Row({ space: 8 }) {
        this.Action({ title: '开始录音', primary: true, action: (): void => {
          if (this.notesReady()) { this.onStartRecording(this.lessonId); }
        } })
        this.Action({ title: '导入音频', action: (): void => {
          if (this.notesReady()) { this.onImportRecording(this.lessonId); }
        } })
        this.Action({ title: '关联已有录音', action: (): void => { this.meetingQuery = ''; this.mode = 'link'; } })
      }.width('100%')
      if (this.mode === 'link') {
        TextInput({ text: this.meetingQuery, placeholder: '搜索可关联的录音' })
          .onChange((value: string): void => { this.meetingQuery = value; })
        ForEach(this.availableMeetings().slice(0, 50), (item: MeetingHistoryItem): void => {
          this.RowLink(item.title || '录音', '', (): void => { this.attachRecording(item); })
        }, (item: MeetingHistoryItem): string => item.id)
        if (this.availableMeetings().length === 0) {
          Text('没有找到可关联的录音。').fontSize(13).fontColor(AppTheme.text('#64748B')).width('100%')
        }
        this.Action({ title: '取消', action: (): void => { this.mode = ''; } })
      }
    }
  }

  @Builder private MaterialSections() {
    this.Label(this.lessonId ? '课堂笔记' : '课程笔记')
    TextArea({ text: this.notes, placeholder: '记录要点或问题' }).height(120).maxLength(CLASSROOM_NOTE_LIMIT)
      .onChange((text: string): void => { this.notes = text; })
    if (this.notes !== this.savedNotes) {
      Row({ space: 8 }) {
        this.Action({ title: '保存笔记', primary: true, action: (): void => { this.saveNotes(); } })
        this.Action({ title: '放弃修改', action: (): void => { this.notes = this.savedNotes; } })
      }.width('100%')
    }
    this.Label(this.lessonId ? '随堂照片与课件' : '课程照片与课件')
    Row({ space: 6 }) {
      this.Action({ title: '拍照', action: (): void => { this.chooseAsset('camera'); } })
      this.Action({ title: '选择照片', action: (): void => { this.chooseAsset('photo'); } })
      this.Action({ title: '导入文件', action: (): void => { this.chooseAsset('file'); } })
    }.width('100%')
    if (this.preview) {
      Column({ space: 8 }) {
        Image(this.preview).width('100%').height(264).objectFit(ImageFit.Contain)
        this.Action({ title: '关闭照片', action: (): void => { this.preview = ''; } })
      }.width('100%').padding(12).borderRadius(14).backgroundColor(AppTheme.background('#FFFFFF'))
    }
    ForEach(this.assets, (asset: ClassroomAsset): void => {
      Column({ space: 8 }) {
        this.RowLink(asset.name, Math.ceil(asset.size / 1024).toString() + ' KB', (): void => { this.openAsset(asset); })
        Row({ space: 8 }) {
          this.Action({ title: '另存为', action: (): void => { this.openAsset(asset, true); } })
          this.Action({ title: '移除', danger: true, action: (): void => { this.removeAsset(asset); } })
        }.width('100%')
      }.width('100%')
    }, (asset: ClassroomAsset): string => asset.id)
  }

  @Builder private Header() {
    AppHeader({ title: this.lesson?.title || this.course?.name || (this.collectionOpen ? '未归类' : '智慧课堂'),
      showBackButton: true, onBackClick: (): void => { this.back(); } })
  }

  @Builder private Contents() {
    Scroll(this.scroller) {
      Column({ space: 13 }) {
        if (this.status) {
          Text(this.status).fontSize(13).fontColor(AppTheme.text('#B53A42')).width('100%').padding(12)
            .borderRadius(12).backgroundColor(AppTheme.background('#FFF1F1'))
        }
        if (this.mode.startsWith('new') || this.mode.startsWith('rename')) { this.NameEditor() }
        if (!this.collectionOpen) {
          this.Courses()
        } else if (!this.lessonId) {
          this.Collection()
        } else {
          this.LessonNavigation()
        }
        if (this.lesson || this.course) {
          this.MaterialSections()
          ClassroomCodexView({ filesDir: this.context().filesDir, courseId: this.courseId, lessonId: this.lessonId,
            revision: this.revision, loadMeeting: this.loadMeeting })
        }
      }.width('92%').constraintSize({ maxWidth: 720 }).alignItems(HorizontalAlign.Start).padding({ top: 16, bottom: 40 })
    }.width('100%').height('100%').align(Alignment.Top).scrollBar(BarState.Off)
  }

  build() {
    FrostedPage({ pageBackgroundColor: '#F4F6FA', scrollers: [this.scroller],
      headerBuilder: () => { this.Header(); }, contentBuilder: () => { this.Contents(); } })
  }
}
