import { applyPatches } from './source-patches.mjs';

const actions = [
  ['collection_open_app', '打开应用', '在虚拟屏打开应用并按入口路径定位页面'],
  ['collection_navigate', '定位页面', '在当前应用内进入指定页面'],
  ['collection_read_pages', '读取页面文字', '从当前页面读取可见文字'],
  ['collection_preview', '保存采集', '将页面文字保存到本机采集记录'],
  ['weibo_open_board', '打开微博榜单', '打开微博客户端的榜单页面'],
  ['weibo_select_hot', '切换热搜标签', '进入公开榜单'],
  ['weibo_read_hot', '读取热搜', '读取可见标题和热度'],
  ['weibo_preview', '保存榜单', '将榜单写入本机记录'],
  ['xhs_public_notes', '小红书 AI 采集', '模型选择读取、翻页或结束']
];

const pageTemplates = [
  ['default_alipay_bill', 'com.eg.android.AlipayGphone', '请打开「我的 → 账单」。'],
  ['default_ele_order', 'me.ele', '请打开「我的 → 全部」。', 7],
  ['default_bilibili_history', 'tv.danmaku.bili', '请打开「我的 → 历史记录」。'],
  ['default_tencent_video_history', 'com.tencent.qqlive', '请在个人中心打开「观看历史」。'],
  ['default_weixin_chat', 'com.tencent.mm', '请打开指定联系人的聊天，定位到最新消息。', 3, 'up'],
  ['default_weixin_today_chat', 'com.tencent.mm', '请定位到指定联系人今天的消息，只读取一页。保存前请核对预览中的日期。', 1],
  ['default_dianping_order', 'com.dianping.v1', '请打开「我的 → 我的订单」。'],
  ['default_meituan_order', 'com.sankuai.meituan', '请打开「我的 → 全部订单」。'],
  ['default_xiaohongshu_history', 'com.xingin.xhs', '请打开「我 → 浏览记录」。'],
  ['default_ctrip_order', 'ctrip.android.view', '请打开「我的 → 待付款 → 全部」。']
];

function upgradeBundledPageNodes(steps) {
  for (const step of steps) {
    if (step.type === 'android_accessibility' && step.action === 'collection_open_app') {
      step.type = 'gui_task';
    } else if (step.type === 'gui_action' && (step.action === 'swipe' || step.action === 'sleep')) {
      const wait = step.action === 'sleep';
      step.type = 'gui_task';
      step.action = 'gui_operation';
      step.operation_mode = wait ? 'wait' : 'swipe';
      step.task_description = wait ? '等待聊天画面更新。' : '向下拖动聊天记录，显示更早的消息。';
      step.name ??= '';
      step.on_error ??= 'stop';
    }
    for (const branch of [step.steps, step.then_steps, step.else_steps]) {
      if (branch) upgradeBundledPageNodes(branch);
    }
  }
}

export function androidPageTemplates(readLockedWorkflow) {
  return pageTemplates.map(([id, packageName, instructions, pages = 3, direction = 'down']) => {
    const legacy = JSON.parse(readLockedWorkflow(id));
    const workflow = {
      ...legacy,
      ...(packageName === 'com.tencent.mm' ? { context: { ...legacy.context, contact_name: '' } } : {}),
      steps: [
        { id: 1, type: 'android_accessibility', action: 'collection_open_app',
          package_name: packageName, task_description: instructions },
        { id: 2, type: 'android_accessibility', action: 'collection_read_pages', page_limit: pages, direction },
        { id: 3, type: 'android_accessibility', action: 'collection_preview' }
      ]
    };
    if (packageName === 'com.tencent.mm') {
      const previousSteps = workflow.steps;
      const capture = legacy.steps.find(step => step.type === 'loop');
      if (!capture || capture.steps[1]?.inputs?.time_context !== 'capture_only') {
        throw new Error('微信模板缺少按采集时间转录的步骤');
      }
      const open = { ...previousSteps[0], task_description: '打开指定联系人的聊天，逐页核对截图中的消息。', name: '', on_error: 'stop' };
      if (id === 'default_weixin_chat') {
        capture.times = 3;
      }
      if (id === 'default_weixin_today_chat') {
        capture.max_times = 100;
        const next = capture.steps[2];
        const field = '${steps.2.output.structured_output.continue_history}';
        capture.break_if = { left: field, operator: '==', right: false };
        next.condition = { left: field, operator: '==', right: true };
        capture.steps[1].inputs.json_schema.continue_history = { type: 'boolean' };
      }
      workflow.steps = [open, capture];
      const fixedSwipeSteps = structuredClone(workflow.steps);
      const nextPage = capture.steps[2];
      const swipe = nextPage.then_steps?.[0];
      if (swipe?.action !== 'swipe_with_coords' || swipe.start_x !== swipe.end_x || swipe.start_y >= swipe.end_y) {
        throw new Error('微信模板缺少向更早消息翻页的步骤');
      }
      const { start_x, start_y, end_x, end_y, ...action } = swipe;
      nextPage.then_steps[0] = { ...action, action: 'swipe', direction: 'down' };
      const previousPageLimitSteps = structuredClone(workflow.steps);
      if (id === 'default_weixin_chat') {
        capture.times = 5;
        workflow.metadata.description = '收集指定微信用户近5页的聊天记录';
      } else {
        capture.max_times = 5;
        // Android adds the continuation decision after validating the model's two fields.
        delete capture.steps[1].inputs.json_schema.continue_history;
        nextPage.condition = { left: '${loop.last}:' + nextPage.condition.left, operator: '==', right: 'false:true' };
      }
      const prePaletteSteps = structuredClone(workflow.steps);
      upgradeBundledPageNodes(workflow.steps);
      return { id, raw: JSON.stringify(workflow, null, 2), prePaletteSteps, legacySteps: previousSteps, fixedSwipeSteps, previousPageLimitSteps };
    }
    upgradeBundledPageNodes(workflow.steps);
    return { id, raw: JSON.stringify(workflow, null, 2), legacySteps: null };
  });
}

export function patchCollectionTaskPage(page) {
  const actionLabels = actions.map(([key, label]) => `      if (step.action === '${key}') { return '${label}'; }`).join('\n');
  const summaries = actions.filter(([key]) => !['weibo_read_hot', 'collection_open_app', 'collection_read_pages', 'collection_navigate'].includes(key)).map(([key, , summary]) =>
    `      if (step.action === '${key}') { return '${summary}'; }`).join('\n');
  const option = (label, active, update) => `          Text('${label}').fontSize(11)
            .fontWeight(${active} ? FontWeight.Bold : FontWeight.Regular)
            .fontColor(AppTheme.text(${active} ? Color.White : '#148F73'))
            .height(30).padding({ left: 10, right: 10 }).textAlign(TextAlign.Center)
            .backgroundColor(AppTheme.background(${active} ? '#148F73' : '#F2F5FA'))
            .borderRadius(8).margin({ right: 8, bottom: 8 }).onClick(() => { ${update}; })`;
  return applyPatches(page, [
    ['  private cardContextSaveTimerIds:', "  private editingContactId: string = '';\n  private cardContextSaveTimerIds:"],
    ['    let context = this.taskContextMap(task);\n    if (!context)', '    let context = this.taskContextMap(this.findTask(task.id) ?? task);\n    if (!context)'],
    ['    this.setTaskContextDraft(task.id, value);\n    if (this.isTaskExecutionBusy())', '    this.setTaskContextDraft(task.id, value);\n    if (this.editingContactId === task.id || this.isTaskExecutionBusy())'],
    ['        .onChange((val: string) => { this.syncTaskContextDraft(task, val); })',
      "        .onFocus((): void => { this.editingContactId = task.id; this.clearTaskContextSaveTimer(task.id); })\n" +
      "        .onBlur((): void => {\n" +
      "          if (this.editingContactId === task.id) { this.editingContactId = ''; }\n" +
      "          const value = this.cardContextDrafts[task.id];\n" +
      "          if (value !== undefined) { this.clearTaskContextSaveTimer(task.id); this.persistTaskContextDraft(task.id, value); }\n" +
      "        })\n        .onChange((val: string) => { this.syncTaskContextDraft(task, val); })"],
    ["      step.task_description = value;", "      step.task_description = value;\n    } else if (field === 'ready_text') {\n      step.ready_text = value;\n    } else if (field === 'target_text') {\n      step.target_text = value.trim() || undefined;"],
    ["      Scroll() {\n        Row() {\n          ForEach(NODE_TEMPLATES", "      Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.SpaceBetween }) {\n          ForEach(NODE_TEMPLATES"],
    ["            .width(82)\n            .height(58)", "            .width('31%')\n            .height(58)"],
    ["            .margin({ right: 10 })\n            .onClick(() => { this.insertTemplateAfterSelection(item.key); })", "            .margin({ bottom: 8 })\n            .onClick(() => { this.insertTemplateAfterSelection(item.key); })"],
    ["          }, (item: WorkflowNodeTemplate) => item.key)\n        }\n      }\n      .width('100%')\n      .height(68)\n      .scrollable(ScrollDirection.Horizontal)\n      .scrollBar(BarState.Off)\n      .margin({ top: 12 })", "          }, (item: WorkflowNodeTemplate) => item.key)\n      }\n      .width('100%')\n      .margin({ top: 12 })"],
    ['interface WorkflowNodeTemplate {', `interface CollectionAppChoice {
  label: string;
  packageName: string;
}

interface WorkflowNodeTemplate {`],
    ['  @State private batchSyncing: boolean = false;', `  @State private batchSyncing: boolean = false;
  @State private collectionPageLimit: number = 1;
  @State private collectionDirection: string = 'down';
  @State private collectionApps: CollectionAppChoice[] = [];`],
    ["    this.nodeNameDraft = step.name || '';", "    this.nodeNameDraft = step.name || '';\n    this.collectionPageLimit = step.page_limit ?? 1;\n    this.collectionDirection = step.direction || 'down';"],
    ["return { id: id, type: 'gui_task', task_description: '打开目标应用', on_error: 'stop' };",
      "return { id: id, type: 'gui_task', action: 'collection_open_app', on_error: 'stop' };"],
    ["return { id: id, type: 'gui_task', task_description: '描述需要智能体完成的界面操作', on_error: 'stop' };", `return { id: id, type: 'gui_task', action: 'gui_operation', task_description: '', on_error: 'stop' };
    }
    if (templateKey === 'collection_read_pages') {
      return { id: id, type: 'android_accessibility', action: 'collection_read_pages',
        page_limit: 3, direction: 'down', on_error: 'stop' };
    }
    if (templateKey === 'collection_preview') {
      return { id: id, type: 'android_accessibility', action: 'collection_preview', on_error: 'stop' };`],
    ["    if (step.type === 'gui_task') {\n      if (this.isOpenAppStep(step, path)) {\n        let appName",
      "    if (step.type === 'gui_task' && !this.isModelCollectionStep(step)) {\n      if (this.isOpenAppStep(step, path)) {\n        let appName"],
    ["  private nodeLabel(step: WorkflowStep, path: string): string {", `  private nodeLabel(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task' && step.action === 'collection_open_app') { return '打开应用'; }
    if (step.action === 'collection_model_read') { return '模型读屏'; }
    if (step.type === 'android_accessibility') {
${actionLabels}
      return '无障碍采集';
    }`],
    ["  private nodeSummary(step: WorkflowStep, path: string): string {", `  private nodeSummary(step: WorkflowStep, path: string): string {
    if (step.type === 'gui_task' && step.action === 'collection_open_app') { return step.package_name || '选择目标应用'; }
    if (step.action === 'collection_model_read') { return step.task_description || '填写采集提示词'; }
    if (step.type === 'android_accessibility') {
${summaries}
      if (step.action === 'weibo_read_hot') { return step.item_limit ? '最多 ' + String(step.item_limit) + ' 条' : '逐页读取公开热搜主榜'; }
      if (step.action === 'collection_open_app') { return step.package_name || '选择目标应用'; }
      if (step.action === 'collection_read_pages') { return '最多 ' + String(step.page_limit ?? 1) + ' 页'; }
      if (step.action === 'collection_navigate') { return step.target_text || '填写目标入口'; }
      return '检查无障碍节点';
    }`],
    ["          if (this.selectedStepType() === 'gui_task') {\n            this.GuiTaskEditor()\n          }", `          if (this.selectedStepType() === 'gui_task' && !this.isModelCollectionStep(this.selectedStep())) {
            this.GuiTaskEditor()
          }`],
    ["          if (this.selectedStepType() === 'gui_action') {\n            this.GuiActionEditor()\n          }", `          if (this.selectedStepType() === 'gui_action') {
            this.GuiActionEditor()
          }
          if (this.selectedStepType() === 'android_accessibility' || this.isModelCollectionStep(this.selectedStep())) {
            this.CollectionActionEditor()
          }`],
    ["  @Builder GuiTaskEditor() {", `  private isModelCollectionStep(step: WorkflowStep | null): boolean {
    return step !== null && step.type === 'gui_task' &&
      (step.action === 'collection_open_app' || step.action === 'collection_model_read');
  }

  private updateWeiboItemLimit(limit: number): void {
    let step = this.selectedStep();
    if (step && step.type === 'android_accessibility' && step.action === 'weibo_read_hot') {
      step.item_limit = limit;
      this.markWorkflowChanged();
    }
  }

  private async chooseCollectionApp(reportErrors: boolean = true): Promise<void> {
    let node = this.selectedStep();
    try {
      let raw = await Bridge.createBridge('ClawMatePlatform').callMethod('guiCollectionApps') as string;
      let apps = ArkJSON.parse(raw) as CollectionAppChoice[];
      if (!this.editorOpen || (reportErrors && this.selectedStep() !== node)) { return; }
      if (apps.length === 0) {
        if (reportErrors) { showToastSafely('找不到可选择的应用', 2000); }
        return;
      }
      this.collectionApps = apps;
    } catch (error) {
      if (reportErrors) { showToastSafely('无法读取已安装应用，请返回任务页重试', 2200); }
    }
  }

  private updateCollectionPages(pages: number): void {
    let step = this.selectedStep();
    if (step && (step.action === 'collection_read_pages' || step.action === 'collection_model_read')) {
      step.page_limit = pages;
      this.collectionPageLimit = pages;
      this.markWorkflowChanged();
    }
  }

  @Builder CollectionActionEditor() {
    Column({ space: 8 }) {
      if (this.selectedStepAction() === 'collection_open_app') {
        this.FieldLabel('目标应用')
        if (this.collectionApps.length > 0) {
          Select(this.collectionApps.map((app: CollectionAppChoice): SelectOption =>
            ({ value: app.label + ' · ' + app.packageName })))
            .value(this.selectedStep()?.package_name || '选择已安装的应用')
            .onSelect((index: number) => {
              if (this.collectionApps[index] !== undefined && this.selectedStepAction() === 'collection_open_app') {
                this.updateSelectedStringField('package_name', this.collectionApps[index].packageName);
              }
            })
        } else {
          Button(this.selectedStep()?.package_name || '加载已安装的应用').fontSize(12)
            .onClick(() => { this.chooseCollectionApp(); })
        }
        this.FieldLabel('打开后进入的页面')
        TextInput({ placeholder: '例如 我的 → 订单', text: this.selectedStep()?.task_description || '' })
          .maxLength(180).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('task_description', value); })
        this.FieldLabel('到达页面的标志文字')
        TextInput({ placeholder: '例如 订单明细', text: this.selectedStep()?.ready_text || '' })
          .maxLength(100).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('ready_text', value); })
      } else if (this.selectedStepAction() === 'collection_model_read' || this.selectedStepAction() === 'collection_read_pages') {
        if (this.selectedStepAction() === 'collection_model_read') {
          this.FieldLabel('采集提示词（Prompt）')
          TextArea({ placeholder: '例如：逐页提取可见笔记标题，读够 5 条就结束', text: this.selectedStep()?.task_description || '' })
            .fontColor($r('app.color.ui_text_primary')).backgroundColor(AppTheme.inputBackground())
            .width('100%').height(108).maxLength(1000).borderRadius(8).padding(10)
            .onChange((value: string) => { this.updateSelectedStringField('task_description', value); })
          Text('工作流负责定位与翻页。此节点按提示词调用 Mika 读图，确认预览后保存。').fontSize(11).fontColor(AppTheme.text('#6F7584'))
        }
        this.FieldLabel('最多读取页数')
        Row({ space: 6 }) {
${[1, 2, 3].map(pages => option(String(pages), `this.collectionPageLimit === ${pages}`, `this.updateCollectionPages(${pages})`)).join('\n')}
          if (this.selectedStepAction() === 'collection_read_pages' && this.editorWorkflow.steps.length > 0 &&
            this.editorWorkflow.steps[0].package_name === 'me.ele') {
${option('5', 'this.collectionPageLimit === 5', 'this.updateCollectionPages(5)')}
${option('7', 'this.collectionPageLimit === 7', 'this.updateCollectionPages(7)')}
          }
        }
        if (this.collectionPageLimit > 1) {
          this.FieldLabel('翻页方向')
          Row({ space: 6 }) {
${[['down', '向下'], ['up', '向上']].map(([direction, label]) => option(label,
  `this.collectionDirection === '${direction}'`, `this.collectionDirection = '${direction}'; this.updateSelectedStringField('direction', '${direction}')`)).join('\n')}
          }
        }
      } else if (this.selectedStepAction() === 'collection_preview') {
        Text('确认预览后保存到本机采集记录。').fontSize(11).fontColor(AppTheme.text('#6F7584'))
      } else if (this.selectedStepAction() === 'xhs_public_notes') {
        this.FieldLabel('公开搜索关键词')
        TextInput({ placeholder: '例如 上海城市漫步', text: this.selectedStep()?.text || '' })
          .maxLength(40).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('text', value); })
        this.FieldLabel('公开搜索结果分类')
        TextInput({ placeholder: '全部', text: this.selectedStep()?.target_text || '' })
          .maxLength(40).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('target_text', value); })
        this.FieldLabel('采集提示词')
        TextArea({ placeholder: '例如 采集两页公开笔记摘录，然后预览', text: this.selectedStep()?.task_description || '' })
          .maxLength(300).height(96).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('task_description', value); })
        Text('默认流程自动读取两页。分类名称变化时可确认由 Mika 选择一次入口。自定义提示词由 Decider 选择操作。').fontSize(11).fontColor(AppTheme.text('#6F7584'))
      } else if (this.selectedStepAction() === 'weibo_select_hot') {
        this.FieldLabel('主榜入口名称')
        TextInput({ placeholder: '热搜', text: this.selectedStep()?.target_text || '' })
          .maxLength(40).backgroundColor(AppTheme.inputBackground())
          .onChange((value: string) => { this.updateSelectedStringField('target_text', value); })
      } else if (this.selectedStepAction() === 'weibo_read_hot') {
        this.FieldLabel('读取范围')
        this.SegmentButton('整榜', '0', String(this.selectedStep()?.item_limit ?? 0), '#148F73',
          () => { this.updateWeiboItemLimit(0); })
        Row({ space: 6 }) {
          ForEach([1, 2, 3, 4, 5], (limit: number) => {
            this.SegmentButton(String(limit), String(limit), String(this.selectedStep()?.item_limit ?? 0),
              '#148F73', () => { this.updateWeiboItemLimit(limit); })
          }, (limit: number) => String(limit))
        }
        Text('整榜会自动翻页。保存标题、采集日期、可核对的名次和热度。').fontSize(11).fontColor(AppTheme.text('#6F7584'))
      } else {
        Text('此节点使用微博的固定操作。可在节点之间插入等待。').fontSize(11).fontColor(AppTheme.text('#6F7584'))
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  @Builder GuiTaskEditor() {`],
    ["          this.SegmentButton('继续', 'continue', this.nodeOnErrorDraft, '#148F73', () => {\n            this.nodeOnErrorDraft = 'continue';\n          })", `          if (this.selectedStepType() !== 'android_accessibility' && !this.isModelCollectionStep(this.selectedStep())) {
            this.SegmentButton('继续', 'continue', this.nodeOnErrorDraft, '#148F73', () => {
              this.nodeOnErrorDraft = 'continue';
            })
          }`]
  ]);
}
