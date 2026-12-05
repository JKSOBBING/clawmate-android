import { applyPatches } from './source-patches.mjs';

const nodeForm = `  @Builder InlineNodeEditor() {
    Column({ space: 8 }) {
      Divider().strokeWidth(1).color($r('app.color.ui_border')).margin({ bottom: 3 })
      if (this.selectedPath.length > 0 && this.selectedStep()) {
        if (this.isSelectedShotSummaryPair()) {
          this.ShotSummaryEditor()
        } else if (this.selectedStepType() === 'android_accessibility' || this.isModelCollectionStep(this.selectedStep())) {
          this.CollectionActionEditor()
        } else if (this.selectedStepType() === 'gui_task') {
          this.GuiTaskEditor()
        } else if (this.selectedStepType() === 'gui_action') {
          this.GuiActionEditor()
        } else if (this.selectedStepType() === 'tool') {
          this.ToolEditor()
        } else if (this.selectedStepType() === 'if') {
          this.ConditionEditor('if', '判断条件')
        } else if (this.selectedStepType() === 'loop') {
          this.LoopEditor()
        }
        Button({ type: ButtonType.Normal }) {
          Row({ space: 8 }) {
            Text('高级设置').fontSize(13).fontWeight(FontWeight.Medium).layoutWeight(1)
              .fontColor($r('app.color.ui_text_primary'))
            SymbolGlyph(this.taskEditorNodeAdvancedOpen ? $r('sys.symbol.chevron_down') : $r('sys.symbol.chevron_right'))
              .fontSize(13).fontColor([$r('app.color.ui_text_secondary')])
          }.width('100%')
        }
        .width('100%').height(44).padding({ left: 10, right: 10 }).borderRadius(8)
        .backgroundColor($r('app.color.ui_surface_soft'))
        .accessibilityText(this.taskEditorNodeAdvancedOpen ? '高级设置，已展开' : '高级设置，已收起')
        .onClick((): void => { this.taskEditorNodeAdvancedOpen = !this.taskEditorNodeAdvancedOpen; })
        if (this.taskEditorNodeAdvancedOpen) {
          this.TaskEditorAdvancedFields()
        }
      }
    }.width('100%').margin({ top: 3 })
  }

  @Builder TaskEditorFieldChoice(label: string, value: string, current: string, onSelect: () => void) {
    Button(label, { type: ButtonType.Normal })
      .height(44).padding({ left: 10, right: 10 }).fontSize(13).borderRadius(8)
      .fontColor(value === current ? $r('app.color.ui_text_on_fill') : $r('app.color.ui_text_primary'))
      .backgroundColor(value === current ? $r('app.color.ui_accent_blue') : $r('app.color.ui_surface_soft'))
      .accessibilityText(label + (value === current ? '，已选中' : ''))
      .margin({ right: 6, bottom: 6 }).onClick(onSelect)
  }

  @Builder TaskEditorAdvancedFields() {
    Column({ space: 4 }) {
      if (this.isSelectedShotSummaryPair()) {
        this.TextField('截图文件名', 'screen.jpg', this.actionFileNameDraft, 'file_name')
        this.TaskEditorSummaryOptions()
      } else if (this.selectedStepType() === 'tool') {
        this.ReadOnlyField('工具名', this.selectedStringField('tool_name') || 'vlm_qa')
        this.TaskEditorSummaryOptions()
      } else if (this.selectedStepAction() === 'collection_open_app' || this.selectedStepAction() === 'collection_navigate') {
        this.TaskEditorCollectionText('到达页面的标志文字', '例如 订单明细', this.selectedStep()?.ready_text || '',
          'ready_text', 100)
      } else if ((this.selectedStepAction() === 'collection_model_read' || this.selectedStepAction() === 'collection_read_pages') &&
        this.collectionPageLimit > 1) {
        this.FieldLabelTop('翻页方向')
        Flex({ wrap: FlexWrap.Wrap }) {
          this.TaskEditorFieldChoice('向下', 'down', this.collectionDirection, (): void => {
            this.collectionDirection = 'down';
            this.updateSelectedStringField('direction', 'down');
          })
          this.TaskEditorFieldChoice('向上', 'up', this.collectionDirection, (): void => {
            this.collectionDirection = 'up';
            this.updateSelectedStringField('direction', 'up');
          })
        }.width('100%')
      }
      this.TextField('显示名称', '可选', this.nodeNameDraft, 'name')
      this.ReadOnlyField('节点 ID', this.nodeIdDraft)
      if (this.selectedStepType() !== 'android_accessibility' && !this.isModelCollectionStep(this.selectedStep())) {
        this.FieldLabelTop('失败策略')
        Flex({ wrap: FlexWrap.Wrap }) {
          this.TaskEditorFieldChoice('停止任务', 'stop', this.nodeOnErrorDraft, (): void => {
            this.nodeOnErrorDraft = 'stop';
          })
          this.TaskEditorFieldChoice('继续执行', 'continue', this.nodeOnErrorDraft, (): void => {
            this.nodeOnErrorDraft = 'continue';
          })
        }.width('100%')
      } else if (this.nodeOnErrorDraft !== 'stop') {
        this.FieldLabelTop('失败策略')
        this.TaskEditorFieldChoice('改为停止任务', 'stop', this.nodeOnErrorDraft, (): void => {
          this.nodeOnErrorDraft = 'stop';
        })
      } else {
        this.ReadOnlyField('失败策略', '停止任务')
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

`;

const collectionForm = `  private taskEditorCollectionPageOptions(): number[] {
    return this.selectedStepAction() === 'collection_read_pages' &&
      WorkflowSwipeConfig.targetPackage(this.editorWorkflow.steps) === 'me.ele' ? [1, 2, 3, 5, 7] : [1, 2, 3];
  }

  @Builder TaskEditorCollectionText(label: string, placeholder: string, value: string, field: string, limit: number) {
    Column() {
      this.FieldLabel(label)
      TextInput({ placeholder: placeholder, text: value })
        .width('100%').height(44).maxLength(limit).backgroundColor(AppTheme.inputBackground()).borderRadius(8)
        .fontSize(13).fontColor($r('app.color.ui_text_primary')).accessibilityText(label)
        .onChange((text: string): void => { this.updateSelectedStringField(field, text); })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder CollectionActionEditor() {
    Column({ space: 8 }) {
      if (this.selectedStepAction() === 'collection_open_app') {
        Column({ space: 3 }) {
          this.FieldLabel('目标应用')
          if (this.collectionApps.length > 0) {
            Select(this.collectionApps.map((app: CollectionAppChoice): SelectOption =>
              ({ value: app.label + ' · ' + app.packageName })))
              .width('100%').value(this.taskEditorAppLabel(this.selectedStep()?.package_name || '') || '选择已安装的应用')
              .onSelect((index: number): void => {
                if (this.collectionApps[index] !== undefined && this.selectedStepAction() === 'collection_open_app') {
                  this.updateSelectedStringField('package_name', this.collectionApps[index].packageName);
                }
              })
          } else {
            Button(this.taskEditorAppLabel(this.selectedStep()?.package_name || '') || '选择已安装的应用',
              { type: ButtonType.Normal })
              .width('100%').height(44).fontSize(13).borderRadius(8)
              .fontColor($r('app.color.ui_accent_blue')).backgroundColor($r('app.color.ui_surface_soft'))
              .onClick((): void => { this.chooseCollectionApp(); })
          }
        }.width('100%').alignItems(HorizontalAlign.Start)
        this.TaskEditorCollectionText('虚拟屏入口路径', '例如 我的 → 订单', this.selectedStep()?.task_description || '',
          'task_description', 180)
      } else if (this.selectedStepAction() === 'collection_model_read' || this.selectedStepAction() === 'collection_read_pages') {
        if (this.selectedStepAction() === 'collection_model_read') {
          this.FieldLabel('采集提示词')
          TextArea({ placeholder: '例如：逐页提取可见笔记标题', text: this.selectedStep()?.task_description || '' })
            .fontColor($r('app.color.ui_text_primary')).backgroundColor(AppTheme.inputBackground())
            .width('100%').height(100).maxLength(1000).borderRadius(8).padding(10).accessibilityText('采集提示词')
            .onChange((value: string): void => { this.updateSelectedStringField('task_description', value); })
        }
        this.FieldLabel('最多读取页数')
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.taskEditorCollectionPageOptions(), (pages: number): void => {
            this.TaskEditorFieldChoice(String(pages) + ' 页', String(pages), String(this.collectionPageLimit),
              (): void => { this.updateCollectionPages(pages); })
          }, (pages: number): string => String(pages))
        }.width('100%')
        if (!this.taskEditorCollectionPageOptions().includes(this.collectionPageLimit)) {
          Text('当前设置为 ' + String(this.collectionPageLimit) + ' 页').fontSize(12)
            .fontColor($r('app.color.ui_text_secondary'))
        }
      } else if (this.selectedStepAction() === 'collection_navigate') {
        this.TaskEditorCollectionText('目标入口文字', '例如 全部订单', this.selectedStep()?.target_text || '', 'target_text', 100)
      } else if (this.selectedStepAction() === 'collection_preview') {
        Text('确认预览后保存到本机采集记录。').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      } else if (this.selectedStepAction() === 'xhs_public_notes') {
        this.TaskEditorCollectionText('公开搜索关键词', '例如 上海城市漫步', this.selectedStep()?.text || '', 'text', 40)
        this.TaskEditorCollectionText('公开搜索结果分类', '全部', this.selectedStep()?.target_text || '', 'target_text', 40)
        this.FieldLabel('采集提示词')
        TextArea({ placeholder: '例如 采集两页公开笔记摘录，然后预览', text: this.selectedStep()?.task_description || '' })
          .width('100%').maxLength(300).height(96).backgroundColor(AppTheme.inputBackground()).borderRadius(8)
          .fontSize(13).fontColor($r('app.color.ui_text_primary')).accessibilityText('采集提示词')
          .onChange((value: string): void => { this.updateSelectedStringField('task_description', value); })
        Text('留空时默认读取两页。').fontSize(12).fontColor($r('app.color.ui_text_secondary'))
      } else if (this.selectedStepAction() === 'weibo_select_hot') {
        this.TaskEditorCollectionText('主榜入口名称', '热搜', this.selectedStep()?.target_text || '', 'target_text', 40)
      } else if (this.selectedStepAction() === 'weibo_read_hot') {
        this.FieldLabel('读取范围')
        Flex({ wrap: FlexWrap.Wrap }) {
          this.TaskEditorFieldChoice('整榜', '0', String(this.selectedStep()?.item_limit ?? 0),
            (): void => { this.updateWeiboItemLimit(0); })
          ForEach([1, 2, 3, 4, 5], (limit: number): void => {
            this.TaskEditorFieldChoice(String(limit) + ' 条', String(limit), String(this.selectedStep()?.item_limit ?? 0),
              (): void => { this.updateWeiboItemLimit(limit); })
          }, (limit: number): string => String(limit))
        }.width('100%')
      } else if (this.selectedStepAction() === 'weibo_open_board') {
        Text('打开微博热搜榜单所在页面。').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      } else if (this.selectedStepAction() === 'weibo_preview') {
        Text('确认预览后保存热搜榜单。').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      } else {
        Text('此节点的参数可在 JSON 中查看。').fontSize(13).fontColor($r('app.color.ui_text_secondary'))
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

`;

const summaryFields = `  @Builder TaskEditorSummaryPrompt(label: string) {
    Column() {
      this.FieldLabel(label)
      TextArea({ placeholder: '例如：总结当前截图中的关键信息', text: this.summaryQuestionDraft })
        .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue')).width('100%').height(100).fontSize(13)
        .backgroundColor(AppTheme.inputBackground()).borderRadius(8).padding(10).accessibilityText(label)
        .onChange((value: string): void => { this.summaryQuestionDraft = value; })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder TaskEditorSummaryOptions() {
    Column() {
      Row({ space: 10 }) {
        Text('等待 Summary 完成后再继续').fontSize(13).fontColor($r('app.color.ui_text_primary'))
          .layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.summaryBlockingDraft })
          .selectedColor($r('app.color.ui_accent_blue')).width(44).height(28).flexShrink(0)
          .accessibilityText('等待 Summary 完成后再继续')
          .onChange((value: boolean): void => { this.summaryBlockingDraft = value; })
      }.width('100%').constraintSize({ minHeight: 44 }).margin({ top: 6 })
      this.FieldLabelTop('结构化输出 Schema')
      TextArea({ placeholder: '{"summary":{"type":"string"}}', text: this.toolSchemaText })
        .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue')).width('100%').height(90).fontSize(12).fontFamily('monospace')
        .backgroundColor(AppTheme.inputBackground()).borderRadius(8).padding(10).accessibilityText('结构化输出 Schema')
        .onChange((value: string): void => { this.toolSchemaText = value; })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder ShotSummaryEditor() {
    this.TaskEditorSummaryPrompt('总结提示词')
  }

`;

const standaloneToolForm = `  @Builder ToolEditor() {
    Column() {
      this.TaskEditorSummaryPrompt(this.selectedToolInput('mode') === 'answer' ? '问题' : '总结提示词')
      this.FieldLabelTop('模式')
      Flex({ wrap: FlexWrap.Wrap }) {
        this.TaskEditorFieldChoice('Summary', 'summary', this.selectedToolInput('mode'), (): void => {
          this.updateSelectedToolInput('mode', 'summary');
        })
        this.TaskEditorFieldChoice('问答', 'answer', this.selectedToolInput('mode'), (): void => {
          this.updateSelectedToolInput('mode', 'answer');
        })
      }.width('100%')
      this.FieldLabelTop('图片引用')
      TextInput({ placeholder: '\${steps.3.output.image_b64}', text: this.selectedToolInput('image') })
        .fontColor($r('app.color.ui_text_primary')).placeholderColor($r('app.color.ui_text_placeholder'))
        .caretColor($r('app.color.ui_accent_blue')).width('100%').height(44).fontSize(12).fontFamily('monospace')
        .backgroundColor(AppTheme.inputBackground()).borderRadius(8).padding({ left: 10, right: 10 })
        .accessibilityText('图片引用').onChange((value: string): void => { this.updateSelectedToolInput('image', value); })
      Button('选择本机图片', { type: ButtonType.Normal }).height(44).padding({ left: 10, right: 10 }).margin({ top: 4 })
        .fontSize(13).fontColor($r('app.color.ui_accent_blue')).backgroundColor(Color.Transparent)
        .onClick((): void => { this.pickAndroidWorkflowImage(); })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

`;

export function applyTaskEditorFields(page) {
  return applyPatches(page, [
    ["  @State selectedPath: string = '';", `  @State selectedPath: string = '';
  @State private taskEditorNodeAdvancedOpen: boolean = false;`],
    ['  private clearNodeDrafts(): void {', `  private clearNodeDrafts(): void {
    this.taskEditorNodeAdvancedOpen = false;`],
    ['  private loadNodeDraft(path: string): void {', `  private loadNodeDraft(path: string): void {
    this.taskEditorNodeAdvancedOpen = false;`],
    [/^  @Builder InlineNodeEditor\([\s\S]*?(?=^  private isModelCollectionStep\()/m, nodeForm],
    [/^  @Builder CollectionActionEditor\([\s\S]*?(?=^  @Builder GuiTaskEditor\()/m, collectionForm],
    [`        this.FieldLabel('GUI 任务描述')
        TextArea({ placeholder: '例如：进入我的订单页并查看当前列表', text: this.guiTaskDraft })`,
      `        this.FieldLabel('操作指令')
        TextArea({ placeholder: '例如：打开首页上的订单入口并查看当前列表', text: this.guiTaskDraft })
          .maxLength(1000).accessibilityText('操作指令')`],
    [/^  @Builder ShotSummaryEditor\([\s\S]*?(?=^  @Builder GuiActionEditor\()/m, summaryFields],
    [/^  @Builder ToolEditor\([\s\S]*?(?=^  @Builder ConditionEditor\()/m, standaloneToolForm],
  ]);
}
