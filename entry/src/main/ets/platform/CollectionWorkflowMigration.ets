import { WorkflowDefinition, WorkflowStep } from '../utils/WorkflowTypes';

class CollectionNodeIds {
  private used: Set<string> = new Set<string>();
  private candidate: number = 1;

  constructor(steps: WorkflowStep[]) {
    for (const step of steps) { this.used.add(String(step.id)); }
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

/** Upgrade known collection nodes in their own scope, keeping existing references and edits. */
export function migrateCollectionWorkflow(raw: string, weiboRaw: string, xhsRaw: string): string {
  const usesWeibo = raw.includes('"weibo_') ||
    (raw.includes('"com.sina.weibo"') && raw.includes(FORMER_WEIBO_OPEN_MARKER));
  if (!raw.includes('"android_accessibility"') && !raw.includes('"gui_action"') &&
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
    const wechat = workflow.steps.some((step: WorkflowStep): boolean => step.package_name === 'com.tencent.mm');
    if (xhs && previousPublicNotes && migrateRefactorPublicNotes(workflow, xhs)) {
      return JSON.stringify(workflow, null, 2);
    }
    return migrateSteps(workflow.steps, wechat, weibo, xhs) ? JSON.stringify(workflow, null, 2) : raw;
  } catch (error) {
    return raw;
  }
}

function migrateRefactorPublicNotes(workflow: WorkflowDefinition, template: WorkflowDefinition): boolean {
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
  const keyword = typeof rawKeyword === 'string' && rawKeyword.trim() ? rawKeyword.trim() : '上海城市漫步';
  const category = typeof rawCategory === 'string' && rawCategory.trim() ? rawCategory.trim() : '全部';
  configureXhsSearch(search, template.steps[2], { keyword: keyword, category: category });
  const read = cloneCollectionStep(template.steps[3]);
  read.id = ids.next();
  if (typeof rawPrompt === 'string' && rawPrompt.trim()) { read.task_description = rawPrompt.trim(); }
  const save = cloneCollectionStep(template.steps[4]);
  save.id = ids.next();
  const reveal = newXhsSearchOpener(template.steps[1], ids.next(), search.on_error || 'stop');
  workflow.steps = [open, reveal, search, read, save];
  return true;
}

function migrateSteps(steps: WorkflowStep[], wechat: boolean, weibo?: WorkflowDefinition,
  xhs?: WorkflowDefinition): boolean {
  const ids = new CollectionNodeIds(steps);
  let changed = false;
  let boardRead: WorkflowStep | undefined;
  for (let index = 0; index < steps.length; index++) {
    const step = steps[index];
    for (const branch of [step.steps, step.then_steps, step.else_steps]) {
      if (branch) { changed = migrateSteps(branch, wechat, weibo, xhs) || changed; }
    }
    if (step.action === 'collection_open_app' && step.package_name === 'com.sina.weibo' &&
      step.ready_text === FORMER_WEIBO_OPEN_MARKER && !step.task_description && !step.route?.length) {
      const next = steps.slice(index + 1).find((candidate: WorkflowStep): boolean =>
        candidate.operation_mode !== 'wait' && !(candidate.type === 'gui_action' && candidate.action === 'sleep'));
      if (next?.action === 'gui_operation' && next.ready_text === FORMER_WEIBO_OPEN_MARKER) {
        step.ready_text = undefined;
        changed = true;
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
      step.task_description = step.task_description || (stock.task_description || '').replace('进入「热搜」', '进入「' + tab + '」');
      step.ready_text = step.ready_text || stock.ready_text;
    } else if (weibo && step.action === 'weibo_read_hot') {
      const stock = weibo.steps[2];
      step.type = 'android_accessibility';
      step.action = 'collection_read_pages';
      step.task_description = step.task_description || stock.task_description;
      step.page_limit = step.page_limit ?? stock.page_limit;
      step.direction = step.direction || stock.direction;
      step.item_limit = step.item_limit ?? stock.item_limit;
      step.collection_fields = step.collection_fields ?? stock.collection_fields;
      boardRead = step;
    } else if (weibo && step.action === 'weibo_preview') {
      step.type = 'android_accessibility';
      step.action = 'collection_preview';
      if (boardRead && steps[index - 1] === boardRead && (boardRead.item_limit ?? 0) === 0) {
        steps.splice(index++, 0, makeWeiboLead(weibo.steps[3], boardRead.id, ids));
      }
      boardRead = undefined;
    } else if (xhs && step.action === 'xhs_public_notes') {
      const parts = xhs.steps;
      const keyword = step.text?.trim() || '上海城市漫步';
      const category = step.target_text?.trim() || '全部';
      const prompt = step.task_description?.trim() || parts[3].task_description || '';
      const onError = step.on_error || 'stop';
      const open = cloneCollectionStep(parts[0]);
      open.id = ids.next();
      open.on_error = onError;
      const search = cloneCollectionStep(parts[2]);
      search.id = ids.next();
      search.on_error = onError;
      configureXhsSearch(search, parts[2], { keyword: keyword, category: category });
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
        configureXhsSearch(step, xhs.steps[2], terms);
        steps.splice(index++, 0, newXhsSearchOpener(xhs.steps[1], ids.next(), step.on_error || 'stop'));
      }
    } else {
      continue;
    }
    changed = true;
  }
  return changed;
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

function configureXhsSearch(step: WorkflowStep, template: WorkflowStep, terms: XhsSearchTerms): void {
  const goal = template.task_description || '';
  step.name = step.name || template.name;
  step.task_description = goal.replace(/「上海城市漫步」|「全部」/g, (term: string): string =>
    '「' + (term === '「上海城市漫步」' ? terms.keyword : terms.category) + '」');
  step.ready_text = (template.ready_text || '').replace('「上海城市漫步」', (): string => '「' + terms.keyword + '」');
}

function newXhsSearchOpener(template: WorkflowStep, id: number, onError: string): WorkflowStep {
  const step = cloneCollectionStep(template);
  step.id = id;
  step.on_error = onError;
  return step;
}

function makeWeiboLead(template: WorkflowStep, readId: number | string, ids: CollectionNodeIds): WorkflowStep {
  const branch = cloneCollectionStep(template);
  branch.id = ids.next();
  const reference = '${steps.' + String(readId) + '.output.first_ranked_title}';
  const stockReference = '${steps.3.output.first_ranked_title}';
  branch.condition = { left: reference, operator: '!=', right: '' };
  const children = branch.then_steps || [];
  if (children.length !== 3 || !children[2].inputs) { throw new Error('微博榜首节点配置不完整'); }
  const childIds = new CollectionNodeIds(children);
  // Avoid shadowing a user-defined parent ID inside the condition's own scope.
  for (const child of children) {
    if (String(child.id) === String(readId)) { child.id = childIds.next(); }
  }
  children[0].task_description = (children[0].task_description || '').replace(stockReference, reference);
  const input = children[2].inputs;
  input.question = (input.question || '').replace(stockReference, reference);
  input.image = '${steps.' + String(children[1].id) + '.output.image_b64}';
  return branch;
}
