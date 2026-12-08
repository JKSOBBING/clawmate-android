import { phoneSessionPreview } from '../../utils/PhoneActivityText';
import { AppTheme } from '../../utils/AppTheme';
import { AppLogger } from '../../utils/AppLogger';
import {
  CHAT_MODE_CLOUD_AGENT,
  CHAT_MODE_LOCAL_INFERENCE,
  chatModeLabel
} from './ChatPageTypes';
import { ChatSessionSummary, chatSessionRenderKey } from './ChatSessionTypes';
import { showToastSafely } from '../../utils/PromptSafe';

@Component
export struct ChatSessionDrawer {
  private sessionListScroller: ListScroller = new ListScroller();
  @State private multiSelect: boolean = false;
  @State private selectedSessionIds: string[] = [];
  @State private deletingSessions: boolean = false;
  @State renameOverlayVisible: boolean = false;
  @State renameSessionId: string = '';
  @State renameDraftTitle: string = '';
  @State actionMenuVisible: boolean = false;
  @State actionMenuSessionId: string = '';
  @State actionMenuSessionTitle: string = '';
  @State actionMenuSessionPinned: boolean = false;
  @Prop @Watch('pruneSelection') sessions: ChatSessionSummary[] = [];
  @Prop activeSessionId: string = '';
  @Prop restoringLocalSession: boolean = false;
  onClose: () => void = () => {};
  onCreateSession: (mode: string) => void = () => {};
  onSelectSession: (id: string) => Promise<void> = async () => {};
  onDeleteSessions: (ids: string[]) => Promise<string[]> = async () => [];
  onRenameSession: (id: string, title: string) => Promise<boolean> = async () => false;
  onToggleSessionPinned: (id: string) => Promise<void> = async () => {};

  private closeSessionSwipeActions(): void {
    try {
      this.sessionListScroller.closeAllSwipeActions();
    } catch (error) {
      AppLogger.warnCause('ChatSessionDrawer', '无法收起会话快捷操作', error as Error);
    }
  }

  private pruneSelection(): void {
    if (this.selectedSessionIds.length === 0) { return; }
    const existing = new Set<string>(this.sessions.map((session: ChatSessionSummary): string => session.id));
    const selected = this.selectedSessionIds.filter((id: string): boolean => existing.has(id));
    if (selected.length !== this.selectedSessionIds.length) { this.selectedSessionIds = selected; }
  }

  private toggleMultiSelect(): void {
    if (this.deletingSessions) { return; }
    this.closeSessionSwipeActions();
    this.selectedSessionIds = [];
    this.multiSelect = !this.multiSelect;
  }

  private setSessionSelected(id: string, selected: boolean): void {
    if (!this.multiSelect || this.deletingSessions || this.selectedSessionIds.includes(id) === selected) { return; }
    if (selected && !this.sessions.some((session: ChatSessionSummary): boolean => session.id === id)) { return; }
    this.selectedSessionIds = selected ? this.selectedSessionIds.concat([id]) :
      this.selectedSessionIds.filter((selectedId: string): boolean => selectedId !== id);
  }

  private allSessionsSelected(): boolean {
    return this.sessions.length > 0 && this.selectedSessionIds.length === this.sessions.length;
  }

  private toggleSelectAll(): void {
    if (!this.multiSelect || this.deletingSessions) { return; }
    this.selectedSessionIds = this.allSessionsSelected() ? [] :
      this.sessions.map((session: ChatSessionSummary): string => session.id);
  }

  private async deleteSessions(ids: string[]): Promise<void> {
    if (this.deletingSessions || ids.length === 0) { return; }
    this.closeSessionSwipeActions();
    this.deletingSessions = true;
    try {
      const deleted = new Set<string>(await this.onDeleteSessions(ids));
      if (this.multiSelect && deleted.size > 0) {
        this.selectedSessionIds = this.selectedSessionIds.filter((id: string): boolean => !deleted.has(id));
        this.pruneSelection();
        if (this.selectedSessionIds.length === 0) { this.multiSelect = false; }
      }
    } catch (error) {
      showToastSafely((error as Error).message || '删除会话失败，请重试');
    } finally {
      this.deletingSessions = false;
    }
  }

  private renameMaxLength(): number {
    return 40;
  }

  private sessionCount(mode: string): number {
    let count = 0;
    for (let i = 0; i < this.sessions.length; i++) {
      if (this.sessions[i].mode === mode) {
        count++;
      }
    }
    return count;
  }

  private formatSessionTime(time: number): string {
    if (time <= 0) {
      return '未知时间';
    }
    return new Date(time).toLocaleString();
  }

  private normalizedRenameTitle(): string {
    let title = this.renameDraftTitle.trim();
    return title.length > this.renameMaxLength() ? title.substring(0, this.renameMaxLength()) : title;
  }

  private openRenameOverlayByValue(sessionId: string, title: string): void {
    this.renameSessionId = sessionId;
    this.renameDraftTitle = title;
    this.renameOverlayVisible = true;
  }

  private closeRenameOverlay(): void {
    this.renameOverlayVisible = false;
    this.renameSessionId = '';
    this.renameDraftTitle = '';
  }

  private async saveRenameOverlay(): Promise<void> {
    let title = this.normalizedRenameTitle();
    if (title.length === 0) {
      showToastSafely('名称不能为空', 1400);
      return;
    }
    let saved = await this.onRenameSession(this.renameSessionId, title);
    if (saved) {
      this.closeRenameOverlay();
    }
  }

  private openSessionActionMenu(session: ChatSessionSummary): void {
    if (this.multiSelect || this.deletingSessions) { return; }
    this.closeSessionSwipeActions();
    // 长按菜单只承载管理操作；普通点击仍由卡片 onClick 负责切换会话。
    this.actionMenuSessionId = session.id;
    this.actionMenuSessionTitle = session.title;
    this.actionMenuSessionPinned = session.pinned === true;
    this.actionMenuVisible = true;
  }

  private closeSessionActionMenu(): void {
    this.actionMenuVisible = false;
    this.actionMenuSessionId = '';
    this.actionMenuSessionTitle = '';
    this.actionMenuSessionPinned = false;
  }

  private async toggleActionMenuPinned(): Promise<void> {
    let sessionId = this.actionMenuSessionId;
    this.closeSessionActionMenu();
    await this.onToggleSessionPinned(sessionId);
  }

  private renameActionMenuSession(): void {
    let sessionId = this.actionMenuSessionId;
    let title = this.actionMenuSessionTitle;
    this.closeSessionActionMenu();
    this.openRenameOverlayByValue(sessionId, title);
  }

  private async deleteActionMenuSession(): Promise<void> {
    let sessionId = this.actionMenuSessionId;
    this.closeSessionActionMenu();
    await this.deleteSessions([sessionId]);
  }

  @Builder NewSessionButton(mode: string) {
    Text('+ ' + chatModeLabel(mode))
      .fontSize(13)
      .fontWeight(FontWeight.Medium)
      .fontColor(AppTheme.text('#111827'))
      .height(36)
      .padding({ left: 12, right: 12 })
      .backgroundColor(AppTheme.background('#F4F6FA'))
      .borderRadius(18)
      .border({ width: 1, color: AppTheme.border('#E7EAF0') })
      .margin({ right: 8, bottom: 8 })
      .onClick(() => {
        this.onCreateSession(mode);
      })
  }

  @Builder SessionItem(session: ChatSessionSummary) {
    Row() {
      if (this.multiSelect) {
        Checkbox({ name: session.id })
          .select(this.selectedSessionIds.includes(session.id))
          .selectedColor(AppTheme.filledBackground('#5968FF'))
          .width(20)
          .height(20)
          .margin({ right: 10 })
          .accessibilityText('选择会话 ' + session.title)
          .onChange((selected: boolean) => { this.setSessionSelected(session.id, selected); })
      }
      Column() {
        Row() {
          Text(session.mode === CHAT_MODE_LOCAL_INFERENCE ? '本' : '云')
            .fontSize(12)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text(Color.White))
            .width(26)
            .height(26)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.filledBackground(session.mode === CHAT_MODE_LOCAL_INFERENCE ? '#111827' : '#5968FF'))
            .borderRadius(9)
          Text(session.title)
            .fontSize(15)
            .fontWeight(this.activeSessionId === session.id ? FontWeight.Bold : FontWeight.Medium)
            .fontColor(AppTheme.text('#111827'))
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .margin({ left: 10 })
          if (session.pinned === true) {
            Text('置顶')
              .fontSize(10)
              .fontColor(AppTheme.text('#5968FF'))
              .height(20)
              .padding({ left: 6, right: 6 })
              .backgroundColor(AppTheme.background('#EEF2FF'))
              .borderRadius(10)
              .margin({ left: 8 })
          }
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        Text(phoneSessionPreview(session.lastMessagePreview))
          .fontSize(12)
          .fontColor(AppTheme.text('#6B7280'))
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .margin({ top: 8 })

        Text(String(session.messageCount) + ' 条消息 · ' + this.formatSessionTime(session.updatedAt))
          .fontSize(11)
          .fontColor(AppTheme.text('#9CA3AF'))
          .width('100%')
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .margin({ top: 6 })
      }
      .layoutWeight(1)
      .onClick(async () => {
        if (this.deletingSessions) { return; }
        if (this.multiSelect) {
          this.setSessionSelected(session.id, !this.selectedSessionIds.includes(session.id));
        } else {
          await this.onSelectSession(session.id);
        }
      })
    }
    .width('100%')
    .padding(12)
    .backgroundColor(AppTheme.background(this.activeSessionId === session.id ? '#EEF2FF' : Color.White))
    .borderRadius(16)
    .border({ width: 1, color: AppTheme.border(this.activeSessionId === session.id ? '#C7D2FE' : '#EDF0F5') })
  }

  @Builder private SwipeActionButton(label: string, color: string, action: () => void) {
    Button(label, { type: ButtonType.Normal })
      .width(61)
      .height(60)
      .padding(0)
      .fontSize(12)
      .fontColor(Color.White)
      .borderRadius(12)
      .backgroundColor(AppTheme.filledBackground(color))
      .accessibilityText(label + '会话')
      .onClick(action)
  }

  @Builder private SwipeActions(session: ChatSessionSummary) {
    Row({ space: 5 }) {
      this.SwipeActionButton('重命名', '#5260ED', () => {
        this.closeSessionSwipeActions();
        this.openRenameOverlayByValue(session.id, session.title);
      })
      this.SwipeActionButton(session.pinned === true ? '取消置顶' : '置顶', '#425575', () => {
        this.closeSessionSwipeActions();
        this.onToggleSessionPinned(session.id).catch(() => { showToastSafely('无法更改置顶状态，请重试'); });
      })
      this.SwipeActionButton('删除', '#D93645', () => { this.deleteSessions([session.id]); })
    }
    .height(60)
    .padding({ left: 8 })
    .enabled(!this.deletingSessions)
  }

  @Builder SessionSection(mode: string) {
    ListItem() {
      Row() {
        Text(chatModeLabel(mode))
          .fontSize(13)
          .fontWeight(FontWeight.Bold)
          .fontColor(AppTheme.text('#374151'))
        Text(String(this.sessionCount(mode)))
          .fontSize(11)
          .fontColor(AppTheme.text('#6B7280'))
          .height(22)
          .padding({ left: 8, right: 8 })
          .backgroundColor(AppTheme.background('#F3F4F6'))
          .borderRadius(11)
          .margin({ left: 8 })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .padding({ top: 10 })
    }

    ForEach(this.sessions.filter((session: ChatSessionSummary): boolean => session.mode === mode),
      (session: ChatSessionSummary) => {
        if (this.multiSelect) {
          ListItem() { this.SessionItem(session) }
            .enabled(!this.deletingSessions)
        } else {
          ListItem() { this.SessionItem(session) }
            .enabled(!this.deletingSessions)
            .gesture(LongPressGesture({ fingers: 1, repeat: false, duration: 500 }).onAction(() => {
              this.openSessionActionMenu(session);
            }))
            .swipeAction({ end: { builder: (): void => { this.SwipeActions(session); } }, edgeEffect: SwipeEdgeEffect.Spring })
        }
      }, (session: ChatSessionSummary) => chatSessionRenderKey(session))

    if (this.sessionCount(mode) === 0) {
      ListItem() {
        Text('暂无' + chatModeLabel(mode) + '会话')
          .fontSize(12)
          .fontColor(AppTheme.text('#9CA3AF'))
          .width('100%')
          .padding({ left: 12, right: 12, top: 10, bottom: 16 })
      }
    }
  }

  @Builder private SelectionBar() {
    Row({ space: 8 }) {
      Button(this.allSessionsSelected() ? '取消全选' : '全选')
        .height(40)
        .fontSize(13)
        .padding({ left: 12, right: 12 })
        .fontColor(AppTheme.text('#5968FF'))
        .backgroundColor(AppTheme.background('#EEF2FF'))
        .enabled(this.sessions.length > 0 && !this.deletingSessions)
        .onClick(() => { this.toggleSelectAll(); })
      Text('已选 ' + this.selectedSessionIds.length + ' 项')
        .fontSize(13)
        .fontColor(AppTheme.text('#4B5563'))
        .maxLines(1)
        .layoutWeight(1)
      Button(this.deletingSessions ? '处理中…' : '删除')
        .height(40)
        .fontSize(13)
        .fontColor(Color.White)
        .backgroundColor(AppTheme.filledBackground('#D93645'))
        .enabled(this.selectedSessionIds.length > 0 && !this.deletingSessions)
        .onClick(() => { this.deleteSessions(this.selectedSessionIds.slice()); })
    }
    .width('100%')
    .margin({ top: 12 })
  }

  @Builder SessionActionMenuOverlay() {
    if (this.actionMenuVisible) {
      Stack({ alignContent: Alignment.Center }) {
        Column() {
          Text(this.actionMenuSessionTitle)
            .fontSize(16)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#111827'))
            .width('100%')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .margin({ bottom: 10 })
          Text(this.actionMenuSessionPinned ? '取消置顶' : '置顶')
            .fontSize(15)
            .fontColor(AppTheme.text('#111827'))
            .width('100%')
            .height(42)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background('#F7F9FC'))
            .borderRadius(12)
            .onClick(async () => {
              await this.toggleActionMenuPinned();
            })
          Text('重命名')
            .fontSize(15)
            .fontColor(AppTheme.text('#111827'))
            .width('100%')
            .height(42)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background('#F7F9FC'))
            .borderRadius(12)
            .margin({ top: 8 })
            .onClick(() => {
              this.renameActionMenuSession();
            })
          Text('删除')
            .fontSize(15)
            .fontColor(AppTheme.text('#EF4444'))
            .width('100%')
            .height(42)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background('#FFF1F2'))
            .borderRadius(12)
            .margin({ top: 8 })
            .onClick(async () => {
              await this.deleteActionMenuSession();
            })
          Text('取消')
            .fontSize(14)
            .fontColor(AppTheme.text('#4B5563'))
            .width('100%')
            .height(38)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background('#F3F4F6'))
            .borderRadius(12)
            .margin({ top: 12 })
            .onClick(() => {
              this.closeSessionActionMenu();
            })
        }
        .width('84%')
        .padding(16)
        .backgroundColor(AppTheme.background(Color.White))
        .borderRadius(16)
      }
      .width('100%')
      .height('100%')
      .backgroundColor(AppTheme.background('#66000000'))
      .zIndex(35)
    }
  }

  @Builder RenameOverlay() {
    if (this.renameOverlayVisible) {
      Stack({ alignContent: Alignment.Center }) {
        Column() {
          Text('重命名会话')
            .fontSize(18)
            .fontWeight(FontWeight.Bold)
            .fontColor(AppTheme.text('#111827'))
            .width('100%')
          TextInput({ placeholder: '请输入会话名称', text: this.renameDraftTitle })
            .placeholderColor($r('app.color.ui_text_placeholder'))
            .caretColor($r('app.color.ui_accent_blue'))
            .width('100%')
            .height(42)
            .fontSize(14)
            .fontColor(AppTheme.text('#111827'))
            .backgroundColor(AppTheme.inputBackground())
            .borderRadius(12)
            .padding({ left: 12, right: 12 })
            .maxLength(this.renameMaxLength())
            .margin({ top: 16 })
            .onChange((value: string) => {
              this.renameDraftTitle = value;
            })
          Row() {
            Text('取消')
              .fontSize(14)
              .fontColor(AppTheme.text('#4B5563'))
              .height(38)
              .layoutWeight(1)
              .textAlign(TextAlign.Center)
              .backgroundColor(AppTheme.background('#F3F4F6'))
              .borderRadius(12)
              .onClick(() => {
                this.closeRenameOverlay();
              })
            Text('保存')
              .fontSize(14)
              .fontColor(AppTheme.text(Color.White))
              .height(38)
              .layoutWeight(1)
              .textAlign(TextAlign.Center)
              .backgroundColor(AppTheme.filledBackground('#111827'))
              .borderRadius(12)
              .margin({ left: 10 })
              .onClick(async () => {
                await this.saveRenameOverlay();
              })
          }
          .width('100%')
          .margin({ top: 16 })
        }
        .width('86%')
        .padding(16)
        .backgroundColor(AppTheme.background(Color.White))
        .borderRadius(16)
      }
      .width('100%')
      .height('100%')
      .backgroundColor(AppTheme.background('#66000000'))
      .zIndex(40)
    }
  }

  build() {
    Stack({ alignContent: Alignment.Center }) {
      Column() {
        Row() {
          Column() {
            Text('历史会话')
              .fontSize(22)
              .fontWeight(FontWeight.Bold)
              .fontColor(AppTheme.text('#111827'))
            Text(this.restoringLocalSession ? '正在恢复本地上下文' :
              this.multiSelect ? '选择要删除的会话' : '选择历史会话继续聊天')
              .fontSize(12)
              .fontColor(AppTheme.text(this.restoringLocalSession ? '#5968FF' : '#6B7280'))
              .margin({ top: 4 })
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)

          if (this.sessions.length > 0 || this.multiSelect) {
            Button(this.multiSelect ? '取消' : '多选')
              .fontSize(13)
              .height(36)
              .padding({ left: 12, right: 12 })
              .fontColor(AppTheme.text('#5968FF'))
              .backgroundColor(AppTheme.background('#EEF2FF'))
              .margin({ right: 8 })
              .enabled(!this.deletingSessions)
              .onClick(() => { this.toggleMultiSelect(); })
          }
          Text('×')
            .fontSize(24)
            .fontColor(AppTheme.text('#4B5563'))
            .width(40)
            .height(40)
            .textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background('#F4F6FA'))
            .borderRadius(20)
            .accessibilityText('关闭历史会话')
            .onClick(() => {
              this.onClose();
            })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        if (this.multiSelect) {
          this.SelectionBar()
        } else {
          Flex({ wrap: FlexWrap.Wrap }) {
            this.NewSessionButton(CHAT_MODE_CLOUD_AGENT)
            this.NewSessionButton(CHAT_MODE_LOCAL_INFERENCE)
          }
          .width('100%')
          .margin({ top: 18 })
        }

        List({ scroller: this.sessionListScroller, space: 10 }) {
          this.SessionSection(CHAT_MODE_CLOUD_AGENT)
          this.SessionSection(CHAT_MODE_LOCAL_INFERENCE)
        }
        .layoutWeight(1)
        .width('100%')
        .margin({ top: 4 })
      }
      .width('100%')
      .height('100%')
      .padding({ left: 18, right: 18, top: 26, bottom: 20 })

      this.SessionActionMenuOverlay()
      this.RenameOverlay()
    }
    .width(320)
    .height('100%')
    .backgroundColor(AppTheme.background('#FFFFFF'))
    .shadow({ radius: 20, color: AppTheme.shadow('#26000000'), offsetX: 5, offsetY: 0 })
  }
}
