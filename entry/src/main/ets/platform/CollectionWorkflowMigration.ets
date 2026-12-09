import { WorkflowDefinition, WorkflowJsonMap, WorkflowStep } from '../utils/WorkflowTypes';

class CollectionNodeIds {
  private used: Set<string> = new Set<string>();
  private candidate: number = 1;

  constructor(steps: WorkflowStep[], includeBranches: boolean = false) {
    this.reserve(steps, includeBranches);
  }

  private reserve(steps: WorkflowStep[], includeBranches: boolean): void {
    for (const step of steps) {
      this.used.add(String(step.id));
      if (includeBranches) {
        for (const branch of [step.steps, step.then_steps, step.else_steps]) {
          if (branch) { this.reserve(branch, true); }
        }
      }
    }
  }

  next(): number {
    while (this.used.has(String(this.candidate))) { this.candidate++; }
    const id = this.candidate++;
    this.used.add(String(id));
    return id;
  }
}

function cloneCollectionStep(step: WorkflowStep): WorkflowStep {
  return JSON.parse(JSON.stringify(step)) as WorkflowStep;
}

interface XhsSearchTerms {
  keyword: string;
  category: string;
}

const FORMER_WEIBO_OPEN_MARKER: string = '微博实时热搜主榜';
const LEGACY_WEIBO_ENTRY: string = '如果已看到微博实时热搜主榜的数字名次和标题，直接结束。否则点击底部「发现」，打开「更多热搜」，进入「热搜」标签，核实显示带数字名次和标题的主榜。';
const PREVIOUS_WEIBO_ENTRY: string = '从微博当前可见页面进入实时热搜主榜。已显示主榜的数字名次和标题时，核实后直接结束。否则点击底部「发现」，寻找并打开「更多热搜」。如先看到热搜预览或榜单标签，打开完整热搜榜并切换到「热搜」，核实显示带数字名次和标题的主榜。';
const CONTACT_REF: string = '${context.contact_name}';
const XHS_KEYWORD_REF: string = '${context.keyword}';
const XHS_DEFAULT_KEYWORD: string = '上海城市漫步';
const FORMER_CHAT_OPEN_GOAL: string = '打开指定联系人的聊天，逐页核对截图中的消息。';

function hasWechatLaunch(steps: WorkflowStep[]): boolean {
  return steps.some((step: WorkflowStep): boolean => step.package_name === 'com.tencent.mm' ||
    step.app_name === '微信' || step.task_description === '打开微信' || hasWechatLaunch(step.steps || []) ||
    hasWechatLaunch(step.then_steps || []) || hasWechatLaunch(step.else_steps || []));
}

/** Upgrade known collection nodes in their own scope, keeping existing references and edits. */
export function migrateCollectionWorkflow(raw: string, weiboRaw: string, xhsRaw: string): string {
  const usesWeibo = raw.includes('"weibo_') ||
    (raw.includes('"com.sina.weibo"') && raw.includes(FORMER_WEIBO_OPEN_MARKER));
  if (!raw.includes('"android_accessibility"') && !raw.includes('"gui_action"') && !raw.includes('"gui_task"') &&
    !raw.includes('"collection_model_read"') && !raw.includes('"collection_navigate"') &&
    !usesWeibo && !raw.includes('"xhs_public_notes"') &&
    !raw.includes('搜索「${context.keyword}」的公开笔记')) { return raw; }
  try {
    const workflow = JSON.parse(raw) as WorkflowDefinition;
    if (!Array.isArray(workflow.steps)) { return raw; }
    const weibo = usesWeibo && weiboRaw ? JSON.parse(weiboRaw) as WorkflowDefinition : undefined;
    const previousPublicNotes = raw.includes('搜索「${context.keyword}」的公开笔记');
    const xhs = xhsRaw && (previousPublicNotes || raw.includes('"xhs_public_notes"') || raw.includes('"com.xingin.xhs"')) ?
      JSON.parse(xhsRaw) as WorkflowDefinition : undefined;
    const wechat = hasWechatLaunch(workflow.steps);
    const chatCapture = wechat && raw.includes('"capture_only"') && raw.includes('"contact_name"');
    const context: WorkflowJsonMap = workflow.context || {};
    let changed = xhs !== undefined && previousPublicNotes && migrateRefactorPublicNotes(workflow, xhs, context);
    changed = migrateSteps(workflow.steps, wechat, context, weibo, xhs) || changed;
    const ids = new CollectionNodeIds(workflow.steps, true);
    changed = materializeCollectionSteps(workflow.steps, ids, chatCapture, context) || changed;
    if (!workflow.context && Object.keys(context).length > 0) { workflow.context = context; }
    if (chatCapture && !hasSaveNode(workflow.steps)) {
      workflow.steps.push({ id: ids.next(), type: 'android_accessibility', action: 'collection_preview',
        name: '保存聊天记录', result_source: 'summaries', on_error: 'stop' });
      changed = true;
    }
    return changed ? JSON.stringify(workflow, null, 2) : raw;
  } catch (error) {
    return raw;
  }
}

function hasSaveNode(steps: WorkflowStep[]): boolean {
  return steps.some((step: WorkflowStep): boolean => step.action === 'collection_preview' ||
    hasSaveNode(step.steps || []) || hasSaveNode(step.then_steps || []) || hasSaveNode(step.else_steps || []));
}

function materializeCollectionSteps(steps: WorkflowStep[], ids: CollectionNodeIds, chatCapture: boolean,
  context: WorkflowJsonMap, inheritedPackage: string = '', inheritedWeiboBoard: boolean = false): boolean {
  let changed = false;
  let targetPackage = inheritedPackage;
  let isWeiboBoard = inheritedWeiboBoard;
  const existingOpen = steps.some((step: WorkflowStep): boolean => step.action === 'collection_open_app' ||
    (step.type === 'gui_action' && step.action === 'app_start'));
  for (let index = 0; index < steps.length; index++) {
    const step = steps[index];
    if (step.type === 'gui_action' && step.action === 'app_start') {
      step.type = 'gui_task';
      step.action = 'collection_open_app';
      if (!step.package_name && !step.app_name) { step.app_name = step.task_description; }
      step.task_description = undefined;
      changed = true;
    }
    if (step.type === 'gui_task' && step.action === undefined) {
      const legacyGoal = (step.task_description || '').trim();
      const needsOpen = !targetPackage && !existingOpen && legacyGoal.length > 0;
      const app = needsOpen ? /^打开[「“"]?([^\s，。；！？、,.;!?「」“”"]+)[」”"]?[。.]?$/.exec(legacyGoal) : null;
      if (app) {
        step.action = 'collection_open_app';
        if (!step.package_name) { step.app_name = step.app_name || app[1]; }
        step.task_description = undefined;
      } else {
        if (needsOpen) {
          const launch: WorkflowStep = { id: ids.next(), type: 'gui_task', action: 'collection_open_app',
            on_error: step.on_error || 'stop' };
          if (step.package_name) { launch.package_name = step.package_name; }
          else { launch.app_name = step.app_name || legacyGoal; }
          step.package_name = undefined;
          step.app_name = undefined;
          targetPackage = launch.package_name || launch.app_name || '';
          steps.splice(index++, 0, launch);
        }
        step.action = 'gui_operation';
      }
      changed = true;
    }
    if (step.action === 'collection_open_app') {
      targetPackage = step.package_name || (step.app_name === '微信' ? 'com.tencent.mm' : step.app_name || '');
      isWeiboBoard = false;
      const next = steps[index + 1];
      const explicitChat = next?.action === 'gui_operation' && next.conversation_title !== undefined;
      const oldChatGoal = chatCapture && next?.type === 'gui_task' &&
        (next.action === undefined || next.action === 'gui_operation') && !explicitChat &&
        (next.task_description || '').includes(CONTACT_REF) && !next.operation_mode;
      let oldChatPosition = '';
      if (oldChatGoal) {
        next.action = 'gui_operation';
        next.conversation_title = CONTACT_REF;
        if (!next.name) { next.name = '打开指定会话'; }
        oldChatPosition = step.start_position || 'last';
        step.start_position = undefined;
        if (step.task_description === FORMER_CHAT_OPEN_GOAL) { step.task_description = undefined; }
        changed = true;
      }
      const contact = targetPackage === 'com.tencent.mm' && !step.route?.length && !explicitChat && !oldChatGoal ?
        step.contact_name || (context['contact_name'] !== undefined ? CONTACT_REF : '') : '';
      changed = changed || step.start_position !== undefined || step.contact_name !== undefined;
      const additions = openOperations(step, ids, contact,
        chatCapture && !!contact ? 'last' : '');
      if (oldChatGoal && oldChatPosition !== 'current') {
        steps.splice(index + 2, 0, positionNode(ids.next(), oldChatPosition, next.on_error || 'stop', true));
      }
      if (additions.length > 0) {
        steps.splice(index + 1, 0, ...additions);
        changed = true;
      }
    }
    if (step.type === 'gui_task' && step.action === 'gui_operation' &&
      (!step.operation_mode || step.operation_mode === 'model') && step.task_inputs === undefined) {
      if (targetPackage === 'com.tencent.mm' && step.conversation_title === CONTACT_REF) {
        step.task_inputs = [{ key: 'contact_name', label: '联系人或群聊名称', required: true }];
        changed = true;
      } else if (targetPackage === 'com.xingin.xhs') {
        changed = migrateSavedXhsSearchInput(step, context) || changed;
      }
    }
    if (targetPackage === 'com.sina.weibo' && step.action === 'gui_operation' &&
      step.ready_text?.includes(FORMER_WEIBO_OPEN_MARKER)) { isWeiboBoard = true; }
    if (isWeiboBoard && step.action === 'collection_read_pages' && step.rank_max === undefined &&
      step.collection_fields?.['rank'] !== undefined && step.collection_fields?.['title'] !== undefined &&
      step.collection_fields?.['heat'] !== undefined) {
      step.rank_max = 50;
      changed = true;
    }
    if (chatCapture && step.type === 'loop') { changed = materializeHistoryCondition(step) || changed; }
    for (const branch of [step.steps, step.then_steps, step.else_steps]) {
      if (branch) { changed = materializeCollectionSteps(branch, ids, chatCapture, context, targetPackage, isWeiboBoard) || changed; }
    }
  }
  return changed;
}

function openOperations(step: WorkflowStep, ids: CollectionNodeIds, contact: string, defaultPosition: string): WorkflowStep[] {
  const nodes: WorkflowStep[] = [];
  const description = step.task_description?.trim() || '';
  const route = Array.isArray(step.route) ? step.route.join(' → ') : '';
  const ready = step.ready_text?.trim() || '';
  const draftPosition = step.start_position || '';
  const position = draftPosition || defaultPosition;
  const onError = step.on_error || 'stop';
  if (contact || description || route || ready || step.ready_id || step.arrival || step.search_result) {
    const routeGoal = route ? '依次进入：' + route : '';
    const goal = [description, routeGoal].filter((part: string): boolean => part.length > 0).join('。');
    const navigate: WorkflowStep = { id: ids.next(), type: 'gui_task', action: 'gui_operation',
      name: contact ? '打开指定会话' : '进入采集页面', on_error: onError,
      task_description: contact ? '搜索「' + contact + '」，仅打开标题完全匹配的会话，核实顶部标题和聊天正文。' +
        (goal && goal !== FORMER_CHAT_OPEN_GOAL ? goal : '') :
        goal || (ready ? '核实界面已显示「' + ready + '」。' : '核实工作流配置的页面到达条件。') };
    if (contact) { navigate.conversation_title = contact; }
    if (ready) { navigate.ready_text = ready; }
    if (step.ready_id) { navigate.ready_id = step.ready_id; }
    if (step.arrival) { navigate.arrival = step.arrival; }
    if (step.search_result) { navigate.search_result = step.search_result; }
    if (step.allow_text_input !== undefined) { navigate.allow_text_input = step.allow_text_input; }
    if (step.max_steps !== undefined) { navigate.max_steps = step.max_steps; }
    if (step.fail_on_max_steps !== undefined) { navigate.fail_on_max_steps = step.fail_on_max_steps; }
    nodes.push(navigate);
  }
  if (position && position !== 'current') { nodes.push(positionNode(ids.next(), position, onError, contact.length > 0)); }
  // Omitted by JSON serialization. The application launch no longer owns any of these behaviors.
  step.task_description = undefined;
  step.route = undefined;
  step.contact_name = undefined;
  step.start_position = undefined;
  step.ready_text = undefined;
  step.ready_id = undefined;
  step.arrival = undefined;
  step.search_result = undefined;
  step.allow_text_input = undefined;
  step.max_steps = undefined;
  step.fail_on_max_steps = undefined;
  return nodes;
}

function positionNode(id: number, position: string, onError: string, chat: boolean): WorkflowStep {
  return { id: id, type: 'gui_task', action: 'gui_operation', operation_mode: 'position', position_at: position,
    name: position === 'last' ? (chat ? '定位到会话末尾' : '定位到页面末尾') : '定位到页面开头', on_error: onError };
}

function materializeHistoryCondition(step: WorkflowStep): boolean {
  let changed = false;
  for (const read of step.steps || []) {
    if (read.tool_name !== 'vlm_qa' || read.inputs?.mode !== 'summary' || read.inputs.time_context !== 'capture_only') {
      continue;
    }
    if (read.on_error === undefined) { read.on_error = 'continue'; changed = true; }
    const schema = read.inputs?.json_schema as Record<string, Object> | undefined;
    if (schema?.['contains_today_chat'] === undefined || schema['continue_history'] !== undefined) { continue; }
    const hidden = '${steps.' + String(read.id) + '.output.structured_output.continue_history}';
    const explicit = '${steps.' + String(read.id) + '.output.structured_output.contains_today_chat}';
    if (typeof step.break_if?.left === 'string' && step.break_if.left.includes(hidden)) {
      if (step.break_if.left === hidden && step.break_if.operator === '==' && step.break_if.right === false) {
        step.break_if.operator = '!=';
        step.break_if.right = true;
      }
      step.break_if.left = step.break_if.left.replace(hidden, explicit);
      changed = true;
    }
    for (const branch of step.steps || []) {
      if (!branch.condition || typeof branch.condition !== 'object') { continue; }
      const left = branch.condition.left;
      if (typeof left === 'string' && left.includes(hidden)) {
        branch.condition.left = left.replace(hidden, explicit);
        changed = true;
      }
    }
  }
  return changed;
}

function migrateRefactorPublicNotes(workflow: WorkflowDefinition, template: WorkflowDefinition, context: WorkflowJsonMap): boolean {
  const old = workflow.steps;
  if (old.length !== 2 || old[0].type !== 'gui_task' || old[1].type !== 'gui_task' ||
    old[0].action !== undefined || old[1].action !== undefined || old[0].task_description !== '打开小红书' ||
    old[1].task_description !== '搜索「${context.keyword}」的公开笔记，选择「${context.category}」分类。${context.prompt}') {
    return false;
  }
  const ids = new CollectionNodeIds(old);
  const open = cloneCollectionStep(old[0]);
  open.action = 'collection_open_app';
  open.package_name = open.package_name || template.steps[0].package_name;
  open.task_description = undefined;
  open.on_error = open.on_error || template.steps[0].on_error;
  const search = cloneCollectionStep(old[1]);
  search.action = 'gui_operation';
  search.on_error = search.on_error || template.steps[2].on_error;
  const rawKeyword = workflow.context?.['keyword'];
  const rawCategory = workflow.context?.['category'];
  const rawPrompt = workflow.context?.['prompt'];
  const keyword = typeof rawKeyword === 'string' && rawKeyword.trim() ? rawKeyword.trim() : XHS_DEFAULT_KEYWORD;
  const category = typeof rawCategory === 'string' && rawCategory.trim() ? rawCategory.trim() : '全部';
  configureXhsSearch(search, template.steps[2], { keyword: keyword, category: category }, context);
  const read = cloneCollectionStep(template.steps[3]);
  read.id = ids.next();
  if (typeof rawPrompt === 'string' && rawPrompt.trim()) { read.task_description = rawPrompt.trim(); }
  const save = cloneCollectionStep(template.steps[4]);
  save.id = ids.next();
  const reveal = newXhsSearchOpener(template.steps[1], ids.next(), search.on_error || 'stop');
  workflow.steps = [open, reveal, search, read, save];
  return true;
}

function migrateSteps(steps: WorkflowStep[], wechat: boolean, context: WorkflowJsonMap, weibo?: WorkflowDefinition,
  xhs?: WorkflowDefinition): boolean {
  const ids = new CollectionNodeIds(steps);
  let changed = false;
  let boardRead: WorkflowStep | undefined;
  for (let index = 0; index < steps.length; index++) {
    const step = steps[index];
    for (const branch of [step.steps, step.then_steps, step.else_steps]) {
      if (branch) { changed = migrateSteps(branch, wechat, context, weibo, xhs) || changed; }
    }
    if (step.action === 'collection_open_app' && step.package_name === 'com.sina.weibo' &&
      !step.task_description && !step.route?.length && (!step.ready_text || step.ready_text === FORMER_WEIBO_OPEN_MARKER)) {
      const next = steps.slice(index + 1).find((candidate: WorkflowStep): boolean =>
        candidate.operation_mode !== 'wait' && !(candidate.type === 'gui_action' && candidate.action === 'sleep'));
      if (next?.action === 'gui_operation' && next.ready_text === FORMER_WEIBO_OPEN_MARKER) {
        if (step.ready_text === FORMER_WEIBO_OPEN_MARKER) {
          step.ready_text = undefined;
          changed = true;
        }
        if (weibo && next.type === 'gui_task' && (!next.operation_mode || next.operation_mode === 'model') &&
          next.check_arrival_before_action === undefined &&
          (next.task_description === LEGACY_WEIBO_ENTRY || next.task_description === PREVIOUS_WEIBO_ENTRY)) {
          const stock = weibo.steps[1];
          next.task_description = stock.task_description;
          next.allow_text_input = next.allow_text_input ?? stock.allow_text_input;
          next.check_arrival_before_action = stock.check_arrival_before_action;
          changed = true;
        }
      }
    }
    if (step.type === 'android_accessibility' && step.action === 'collection_open_app') {
      step.type = 'gui_task';
    } else if (step.type === 'gui_action' &&
      (step.action === 'swipe' || step.action === 'swipe_with_coords' || step.action === 'sleep')) {
      const wait = step.action === 'sleep';
      step.type = 'gui_task';
      step.action = 'gui_operation';
      step.operation_mode = wait ? 'wait' : 'swipe';
      const direction = step.direction || '';
      const label = direction === 'up' ? '向上' : direction === 'left' ? '向左' : direction === 'right' ? '向右' : '向下';
      const description = wait ? (wechat ? '等待聊天画面更新。' : '等待画面更新。') :
        (wechat && direction === 'down' ? '向下拖动聊天记录，显示更早的消息。' : '按已配置的方向和坐标滑动。');
      step.task_description = step.task_description || (wait || wechat || direction.length === 0 ?
        description : label + '滑动一页。');
      step.name = step.name ?? '';
      step.on_error = step.on_error ?? 'stop';
    } else if (step.action === 'collection_navigate') {
      const entry = step.target_text?.trim() || '';
      const ready = step.ready_text?.trim() || '';
      const goal = step.task_description?.trim() || '';
      step.type = 'gui_task';
      step.action = 'gui_operation';
      step.task_description = goal || (entry.length > 0 ? ('打开可见入口「' + entry + '」。' +
        (ready.length > 0 ? '以「' + ready + '」核实已到达。' : '核实已到达对应页面。')) :
        (ready.length > 0 ? '进入可见标志为「' + ready + '」的页面。' : ''));
    } else if (step.action === 'collection_model_read') {
      const read = cloneCollectionStep(step);
      read.id = ids.next();
      read.type = 'android_accessibility';
      read.action = 'collection_read_pages';
      step.type = 'android_accessibility';
      step.action = 'collection_preview';
      steps.splice(index++, 0, read);
    } else if (weibo && step.action === 'weibo_open_board') {
      step.type = 'gui_task';
      step.action = 'collection_open_app';
      step.package_name = step.package_name || weibo.steps[0].package_name;
      if (step.ready_text === FORMER_WEIBO_OPEN_MARKER) { step.ready_text = undefined; }
      boardRead = undefined;
    } else if (weibo && step.action === 'weibo_select_hot') {
      const stock = weibo.steps[1];
      const tab = step.target_text?.trim() || '热搜';
      step.type = 'gui_task';
      step.action = 'gui_operation';
      step.ready_text = step.ready_text || stock.ready_text;
      if (!step.task_description && tab === '热搜' && step.ready_text === stock.ready_text &&
        step.check_arrival_before_action === undefined) {
        step.task_description = stock.task_description;
        step.allow_text_input = step.allow_text_input ?? stock.allow_text_input;
        step.check_arrival_before_action = stock.check_arrival_before_action;
      } else if (!step.task_description) {
        step.task_description = LEGACY_WEIBO_ENTRY.replace('进入「热搜」', '进入「' + tab + '」');
      }
    } else if (weibo && step.action === 'weibo_read_hot') {
      const stock = weibo.steps[2].steps?.[0];
      if (!stock) { continue; }
      step.type = 'android_accessibility';
      step.action = 'collection_read_pages';
      step.task_description = step.task_description || stock.task_description;
      step.page_limit = step.page_limit ?? stock.page_limit;
      step.direction = step.direction || stock.direction;
      step.item_limit = step.item_limit ?? stock.item_limit;
      step.collection_fields = step.collection_fields ?? stock.collection_fields;
      step.rank_max = step.rank_max ?? stock.rank_max ?? 50;
      boardRead = step;
    } else if (weibo && step.action === 'weibo_preview') {
      step.type = 'android_accessibility';
      step.action = 'collection_preview';
      if (boardRead && steps[index - 1] === boardRead && (boardRead.item_limit ?? 0) === 0) {
        steps[index - 1] = makeWeiboReadLoop(weibo.steps[2], boardRead, ids.next());
      }
      boardRead = undefined;
    } else if (xhs && step.action === 'xhs_public_notes') {
      const parts = xhs.steps;
      const keyword = step.text?.trim() || XHS_DEFAULT_KEYWORD;
      const category = step.target_text?.trim() || '全部';
      const prompt = step.task_description?.trim() || parts[3].task_description || '';
      const onError = step.on_error || 'stop';
      const open = cloneCollectionStep(parts[0]);
      open.id = ids.next();
      open.on_error = onError;
      const search = cloneCollectionStep(parts[2]);
      search.id = ids.next();
      search.on_error = onError;
      configureXhsSearch(search, parts[2], { keyword: keyword, category: category }, context);
      const read = cloneCollectionStep(parts[3]);
      read.id = ids.next();
      read.on_error = onError;
      read.task_description = prompt;
      read.page_limit = step.page_limit ?? (prompt === parts[3].task_description ? 2 : 3);
      read.direction = step.direction || parts[3].direction;
      read.item_limit = step.item_limit ?? parts[3].item_limit;
      const reveal = newXhsSearchOpener(parts[1], ids.next(), onError);
      step.type = 'android_accessibility';
      step.action = 'collection_preview';
      steps.splice(index, 0, open, reveal, search, read);
      index += 4;
    } else if (xhs && step.type === 'gui_task' && step.action === 'gui_operation' && !step.operation_mode) {
      if (step.allow_text_input === undefined && isPriorXhsSearchOpener(steps, index, xhs.steps[1])) {
        step.allow_text_input = false;
      } else {
        const terms = oldXhsSearchTerms(steps, index);
        if (!terms) { continue; }
        configureXhsSearch(step, xhs.steps[2], terms, context);
        steps.splice(index++, 0, newXhsSearchOpener(xhs.steps[1], ids.next(), step.on_error || 'stop'));
      }
    } else {
      continue;
    }
    changed = true;
  }
  return (weibo !== undefined && migrateWeiboLead(steps, weibo.steps[2])) || changed;
}

function isPriorXhsSearchOpener(steps: WorkflowStep[], index: number, template: WorkflowStep): boolean {
  const open = steps[index - 1];
  const reveal = steps[index];
  const search = steps[index + 1];
  const read = steps[index + 2];
  const save = steps[index + 3];
  const ready = search?.ready_text || '';
  return open?.type === 'gui_task' && open.action === 'collection_open_app' && open.package_name === 'com.xingin.xhs' &&
    reveal.task_description === template.task_description && reveal.ready_text === template.ready_text &&
    search?.type === 'gui_task' && search.action === 'gui_operation' &&
    ready.startsWith('关键词「') && ready.endsWith('」的小红书公开笔记搜索结果') &&
    read?.action === 'collection_read_pages' && save?.action === 'collection_preview';
}

function oldXhsSearchTerms(steps: WorkflowStep[], index: number): XhsSearchTerms | undefined {
  const open = steps[index - 1];
  const read = steps[index + 1];
  const save = steps[index + 2];
  if (open?.type !== 'gui_task' || open.action !== 'collection_open_app' || open.package_name !== 'com.xingin.xhs' ||
    read?.action !== 'collection_read_pages' || save?.action !== 'collection_preview') { return undefined; }
  const search = steps[index];
  const ready = search.ready_text || '';
  const readyPrefix = '关键词「';
  const readySuffix = '」的小红书公开笔记搜索结果';
  if (!ready.startsWith(readyPrefix) || !ready.endsWith(readySuffix)) { return undefined; }
  const keyword = ready.slice(readyPrefix.length, -readySuffix.length);
  const goal = search.task_description || '';
  const goalPrefix = '在小红书搜索「' + keyword + '」的公开笔记，选择「';
  const goalSuffix = '」分类。核对搜索词、分类和可见的公开笔记搜索结果。';
  if (keyword.length === 0 || !goal.startsWith(goalPrefix) || !goal.endsWith(goalSuffix)) { return undefined; }
  const category = goal.slice(goalPrefix.length, -goalSuffix.length);
  return category.length > 0 ? { keyword: keyword, category: category } : undefined;
}

function configureXhsSearch(step: WorkflowStep, template: WorkflowStep, terms: XhsSearchTerms, context: WorkflowJsonMap): void {
  const goal = template.task_description || '';
  const ready = template.ready_text || '';
  const ref = bindXhsSearchInput(step, context, terms.keyword);
  step.name = step.name || template.name;
  step.task_description = goal.replace(goal.includes(XHS_KEYWORD_REF) ? XHS_KEYWORD_REF : XHS_DEFAULT_KEYWORD, (): string => ref)
    .replace(/「全部」/g, (): string => '「' + terms.category + '」');
  step.ready_text = ready.replace(ready.includes(XHS_KEYWORD_REF) ? XHS_KEYWORD_REF : XHS_DEFAULT_KEYWORD, (): string => ref);
}

function bindXhsSearchInput(step: WorkflowStep, context: WorkflowJsonMap, keyword: string): string {
  let key = 'keyword';
  let suffix = 2;
  while (context[key] !== undefined) {
    const stored = context[key];
    if (typeof stored === 'string' && stored.trim() === keyword) { break; }
    key = 'keyword_' + String(suffix++);
  }
  if (context[key] === undefined) { context[key] = keyword; }
  step.task_inputs = [{ key: key, label: '搜索关键词', required: true, default_value: keyword }];
  return '${context.' + key + '}';
}

function migrateSavedXhsSearchInput(step: WorkflowStep, context: WorkflowJsonMap): boolean {
  const ready = step.ready_text || '';
  const goal = step.task_description || '';
  const old = /^关键词「(.+?)」的小红书公开笔记搜索结果：/.exec(ready);
  if (!old || old[1].includes('${') || !goal.includes('替换为完整关键词「' + old[1] + '」')) { return false; }
  const ref = bindXhsSearchInput(step, context, old[1]);
  step.task_description = goal.replace('完整关键词「' + old[1] + '」', (): string => '完整关键词「' + ref + '」');
  step.ready_text = ready.replace('关键词「' + old[1] + '」', (): string => '关键词「' + ref + '」');
  return true;
}

function newXhsSearchOpener(template: WorkflowStep, id: number, onError: string): WorkflowStep {
  const step = cloneCollectionStep(template);
  step.id = id;
  step.on_error = onError;
  return step;
}

function makeWeiboReadLoop(template: WorkflowStep, read: WorkflowStep, id: number | string): WorkflowStep {
  const loop = cloneCollectionStep(template);
  loop.id = id;
  loop.steps = [read];
  return loop;
}

function isStockWeiboLead(step: WorkflowStep, read: WorkflowStep): boolean {
  if (step.type !== 'if' || typeof step.condition !== 'object' || !step.condition || step.else_steps?.length ||
    step.on_error !== 'continue' || step.name?.trim() || step.then_steps?.length !== 3) { return false; }
  const reference = '${steps.' + String(read.id) + '.output.first_ranked_title}';
  const open = step.then_steps[0];
  const shot = step.then_steps[1];
  const summary = step.then_steps[2];
  return step.condition.left === reference && step.condition.operator === '!=' && step.condition.right === '' &&
    open.type === 'gui_task' && open.action === 'gui_operation' &&
    open.task_description === '在微博实时热搜主榜上找数字名次为 1、标题完全为「' + reference +
      '」的条目。需要时先返回榜首。只打开这个条目，核实标题和公开正文已经可见。' &&
    shot.type === 'gui_action' && shot.action === 'screenshot' && shot.file_name === 'weibo_rank1.jpg' &&
    summary.type === 'tool' && summary.tool_name === 'vlm_qa' && summary.inputs?.blocking === true &&
    summary.inputs?.question === '仅从当前截图核对新闻主题，逐字填写可见主题标题和公开正文。只在页面可以确认属于本次微博热搜榜第 1 名「' +
      reference + '」时填写 topic_title 和 summary，无法核实时两个字段留空。不要补写截图中看不到的内容。';
}

function migrateWeiboLead(steps: WorkflowStep[], template: WorkflowStep): boolean {
  let changed = false;
  for (let index = 1; index < steps.length; index++) {
    const read = steps[index - 1];
    const lead = steps[index];
    if (read.action !== 'collection_read_pages' || !isStockWeiboLead(lead, read)) { continue; }
    const remaining = JSON.stringify(steps.filter((step: WorkflowStep): boolean => step !== lead));
    if (remaining.includes('${steps.' + String(lead.id) + '.')) { continue; }
    const stockSequence = index === 3 && steps.length === 5 && steps[0].action === 'collection_open_app' &&
      steps[0].package_name === 'com.sina.weibo' && steps[1].ready_text === FORMER_WEIBO_OPEN_MARKER &&
      steps[4].action === 'collection_preview' && (read.rank_max ?? 50) === 50 &&
      !remaining.includes('${steps.' + String(read.id) + '.');
    if (stockSequence) {
      steps.splice(index - 1, 2, makeWeiboReadLoop(template, read, lead.id));
    } else {
      steps.splice(index, 1);
    }
    changed = true;
    index--;
  }
  return changed;
}
