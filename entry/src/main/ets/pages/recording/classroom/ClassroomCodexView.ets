import { MeetingRecord } from '../../../platform/MeetingTypes';
import { AppTheme } from '../../../utils/AppTheme';
import { CodexChatRunCard } from '../../codex/CodexChatRunCard';
import { ClassroomCatalog } from './ClassroomCatalog';
import { delegateClassroom } from './ClassroomCodexDelegate';
import {
  CLASSROOM_DELEGATION_MAX_ITEMS, ClassroomCodexMaterial, ClassroomCodexPurpose,
  classroomCodexPurposeLabel, classroomCodexScope, classroomReceiptSession
} from './ClassroomCodexMaterials';

const PURPOSES: ClassroomCodexPurpose[] = ['keyPoints', 'examReview', 'practiceExam'];

@Component
export struct ClassroomCodexView {
  filesDir: string = '';
  @Prop @Watch('changeOwner') courseId: string = '';
  @Prop @Watch('changeOwner') lessonId: string = '';
  @Prop @Watch('catalogChanged') revision: number = 0;
  loadMeeting: (id: string) => Promise<MeetingRecord> = async (_id: string): Promise<MeetingRecord> => {
    throw new Error('录音尚未就绪');
  };
  @State private materials: ClassroomCodexMaterial[] = [];
  @State private selected: string[] = [];
  @State private runIds: string[] = [];
  @State private purposeIndex: number = 0;
  @State private sending: boolean = false;
  @State private warning: string = '';
  private alive: boolean = false;
  private epoch: number = 0;

  aboutToAppear(): void { this.alive = true; this.refresh(); }
  aboutToDisappear(): void { this.alive = false; this.epoch++; }

  private changeOwner(): void {
    this.selected = [];
    this.warning = '';
    this.catalogChanged();
  }

  private catalogChanged(): void {
    this.epoch++;
    this.sending = false;
    this.refresh();
  }

  private refresh(): void {
    if (!this.alive || !this.filesDir) { return; }
    try {
      const catalog = new ClassroomCatalog(this.filesDir);
      const scope = classroomCodexScope(catalog, this.courseId, this.lessonId);
      this.runIds = scope?.runIds || [];
      this.materials = scope?.materials || [];
      const keys = new Set<string>(this.materials.map((material: ClassroomCodexMaterial): string => material.key));
      this.selected = this.selected.filter((key: string): boolean => keys.has(key));
    } catch (error) {
      this.materials = []; this.selected = []; this.runIds = [];
      this.warning = (error as Error).message || '未能读取课堂资料';
    }
  }

  private toggle(key: string): void {
    if (this.sending) { return; }
    if (this.selected.includes(key)) {
      this.selected = this.selected.filter((selectedKey: string): boolean => selectedKey !== key);
    } else if (this.selected.length < CLASSROOM_DELEGATION_MAX_ITEMS) {
      this.selected = this.selected.concat([key]);
    } else {
      this.warning = '每次最多选择 16 项资料';
      return;
    }
    this.warning = '';
  }

  private async submit(): Promise<void> {
    if (this.sending || this.selected.length === 0) { return; }
    this.sending = true;
    this.warning = '';
    const epoch = ++this.epoch;
    const courseId = this.courseId;
    const lessonId = this.lessonId;
    const chosen = this.selected.slice();
    const purpose = PURPOSES[this.purposeIndex];
    const ensureCurrent = (): void => {
      if (!this.alive || this.epoch !== epoch || courseId !== this.courseId || lessonId !== this.lessonId) {
        throw new Error('课堂已切换，请重新确认');
      }
    };
    try {
      const catalog = new ClassroomCatalog(this.filesDir);
      const scope = classroomCodexScope(catalog, courseId, lessonId);
      if (!scope) { throw new Error('课程或课时已变化，请重新打开'); }
      if (await delegateClassroom(this.getUIContext(), {
        scope: scope, selection: chosen, purpose: purpose,
        loadMeeting: this.loadMeeting, ensureCurrent: ensureCurrent,
        record: (id: string): void => { catalog.addRun(scope.id, id); }
      }) && this.epoch === epoch) {
        this.selected = [];
      }
    } catch (error) {
      if (this.alive && this.epoch === epoch) { this.warning = (error as Error).message || '课堂委托未完成'; }
    } finally {
      if (this.alive && this.epoch === epoch) { this.sending = false; this.refresh(); }
    }
  }

  build() {
    Column({ space: 10 }) {
      Text('Codex 学习委托').fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033'))
      if (this.materials.length > 0) {
        Select(PURPOSES.map((purpose: ClassroomCodexPurpose): SelectOption => ({ value: classroomCodexPurposeLabel(purpose) })))
          .selected(this.purposeIndex).value(classroomCodexPurposeLabel(PURPOSES[this.purposeIndex]))
          .enabled(!this.sending).width('100%')
          .onSelect((index: number): void => { if (index >= 0 && index < PURPOSES.length) { this.purposeIndex = index; } })
        Text('勾选本次发送的资料').fontSize(13).fontColor(AppTheme.text('#657184'))
        ForEach(this.materials, (material: ClassroomCodexMaterial): void => {
          Row({ space: 8 }) {
            Checkbox().select(this.selected.includes(material.key)).enabled(!this.sending)
              .accessibilityText(material.label)
              .onChange((): void => { this.toggle(material.key); })
            Text(material.label).fontSize(14).fontColor(AppTheme.text('#172033')).layoutWeight(1).maxLines(2)
            if (material.asset) {
              Text((material.asset.size / 1024).toFixed(0) + ' KB').fontSize(11).fontColor(AppTheme.text('#657184'))
            }
          }.width('100%').alignItems(VerticalAlign.Center)
        }, (material: ClassroomCodexMaterial): string => material.key)
        Button(this.sending ? '正在准备委托…' : '委托所选资料（' + this.selected.length.toString() + '）')
          .height(40).enabled(!this.sending && this.selected.length > 0).onClick((): void => { this.submit(); })
      } else {
        Text('添加笔记、转写、照片或课件后可委托 Codex。').fontSize(13).fontColor(AppTheme.text('#657184'))
      }
      if (this.warning) { Text(this.warning).fontSize(13).fontColor(AppTheme.text('#A43C35')) }
      ForEach(this.runIds, (id: string): void => {
        CodexChatRunCard({ runId: id, sessionId: classroomReceiptSession(this.lessonId || this.courseId) })
      }, (id: string): string => id)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }
}
