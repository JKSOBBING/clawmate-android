import { dailyLogEntryBlocks, dailyLogMaxEntryId } from '../utils/DailyLogEntryIdentity';
import Bridge from '@arkui-x.bridge';
import { WorkflowTask, WorkflowDefinition, WorkflowJsonMap, WorkflowStep } from '../utils/WorkflowTypes';
import { WorkflowStorage } from '../utils/WorkflowStorage';
import { WorkflowCancellation } from '../utils/WorkflowCancellation';
import { DataManagerFacade } from '../datamanager/DataManagerFacade';
import { CollectionReminderService } from '../utils/CollectionReminderService';
import { ensureCollectionAccess } from './CollectionAccess';
import { WorkflowVlm, WorkflowVlmRequest } from './WorkflowVlm';
import { WorkflowSwipeConfig } from './WorkflowSwipeConfig';
import { isPublicNotesGraph } from './TaskServices';
import { CloudChatCompletionOptions } from '../utils/CloudModelClient';

interface GuiResult { summary: string; }
interface GuiOutput {
  mode?: string; capture_day?: string; daily_log_path?: string; model_requests?: number; tool_name?: string;
  result_screenshot_path?: string; result_screenshot_paths?: string[];
  result?: GuiResult; result_extraction_error?: string;
}
interface ExecutionStep {
  id: string; type?: string; status: string; output?: GuiOutput; gui_diagnostics?: Object;
}
interface WorkflowSummaryEntry { day: string; text: string; }
interface ExecutionResult {
  collectionModelRequests?: number; summaryEntries?: WorkflowSummaryEntry[]; hasSummaryReadFailure?: boolean;
  status: string; message: string; resultSummary: string; steps: ExecutionStep[];
}
interface ExecutionPoll { v: number; status: string; result: string; tool?: WorkflowVlmRequest; tools?: WorkflowVlmRequest[]; }
interface SummaryTaskMetadata { name: string; task_scene_id: number; source_kind: string; }
interface SummaryMetadata { entry_batch_ids?: Record<string, string>; workflow_metadata: SummaryTaskMetadata; latest_entry_index: number; }
interface SharedRunRecord {
  collection_model_requests?: number; collection_read_ms?: number; elapsed_ms?: number; source_kind: string; workflow_file: string; run_dir: string;
  status: string; message: string; result_summary: string; steps: Object[];
  result_screenshot_path?: string; result_screenshot_paths?: string[];
  result?: GuiResult; result_extraction_error?: string;
}
export class AndroidWorkflow {
  private static needsMika(steps: WorkflowStep[]): boolean {
    return steps.some((step: WorkflowStep): boolean =>
      (step.type === 'gui_task' && step.action !== 'collection_open_app' && step.action !== 'collection_model_read') ||
      AndroidWorkflow.needsMika(step.steps || []) || AndroidWorkflow.needsMika(step.then_steps || []) ||
      AndroidWorkflow.needsMika(step.else_steps || []));
  }

  private static matchesChatTemplate(steps: WorkflowStep[], template: string): boolean {
    const saved = JSON.parse(WorkflowSwipeConfig.templateSteps(steps)) as WorkflowStep[];
    const stock = (JSON.parse(template) as WorkflowDefinition).steps;
    const savedNavigation = saved[1];
    const stockNavigation = stock[1];
    if (savedNavigation?.type !== 'gui_task' || stockNavigation?.type !== 'gui_task') { return false; }
    if (!AndroidWorkflow.matchesArrivalTemplate(savedNavigation.arrival, stockNavigation.arrival) ||
      (savedNavigation.search_result !== undefined &&
        JSON.stringify(savedNavigation.search_result) !== JSON.stringify(stockNavigation.search_result))) { return false; }
    // A saved stock graph may omit the rules or order them differently on the navigation step.
    savedNavigation.arrival = undefined;
    savedNavigation.search_result = undefined;
    stockNavigation.arrival = undefined;
    stockNavigation.search_result = undefined;
    return JSON.stringify(saved) === JSON.stringify(stock);
  }

  private static matchesArrivalTemplate(saved?: Object, stock?: Object): boolean {
    if (saved === undefined || JSON.stringify(saved) === JSON.stringify(stock)) { return true; }
    if (saved === null || stock === undefined || stock === null || Array.isArray(saved) || Array.isArray(stock) ||
      typeof saved !== 'object' || typeof stock !== 'object') { return false; }
    const savedFields = saved as WorkflowJsonMap;
    const stockFields = stock as WorkflowJsonMap;
    if (savedFields['ocr_fallback'] !== undefined || stockFields['ocr_fallback'] === undefined) { return false; }
    const oldStock: WorkflowJsonMap = {};
    for (const key of Object.keys(stockFields)) {
      if (key !== 'ocr_fallback') { oldStock[key] = stockFields[key]; }
    }
    return JSON.stringify(savedFields) === JSON.stringify(oldStock);
  }

  static async run(filesDir: string, task: WorkflowTask, cancellation: WorkflowCancellation,
    authorize: () => Promise<void> = async (): Promise<void> => { throw new Error('请在共享任务页确认云端授权'); },
    interactive: boolean = false, autoSave: boolean = false, reviewStarted: number = 0): Promise<boolean> {
    let bridge = Bridge.createBridge('ClawMatePlatform');
    let id = '';
    let started = new Date();
    let runName = 'android-' + (autoSave && reviewStarted > 0 ? reviewStarted : started.getTime()).toString() + '-' + Math.floor(Math.random() * 1000000000).toString();
    let complete = false;
    let model: WorkflowVlm | null = null;
    let usedModel = false;
    const historyReads = new Set<string>();
    let historyReplyError = '';
    WorkflowStorage.updateTaskRun(filesDir, task.id, '运行中', '正在执行 Android 有界工作流');
    try {
      cancellation.throwIfCancelled();
      let raw = WorkflowStorage.readTaskWorkflowJson(filesDir, task);
      let guiConfig: CloudChatCompletionOptions | null = null;
      let definition = JSON.parse(raw) as WorkflowDefinition;
      let steps = definition.steps || [];
      const opensWechat = steps[0]?.package_name === 'com.tencent.mm' ||
        (steps[0]?.type === 'gui_task' && steps[0].task_description === '打开微信');
      let wechatCapture = opensWechat && /"time_context"\s*:\s*"capture_only"/.test(raw);
      const template = task.id === 'default_weixin_today_chat' ? WorkflowStorage.defaultWeixinTodayWorkflow :
        task.id === 'default_weixin_chat' ? WorkflowStorage.defaultWeixinWorkflow : undefined;
      const directChatCapture = wechatCapture && template !== undefined &&
        AndroidWorkflow.matchesChatTemplate(steps, template());
      if (directChatCapture) {
        const contact = definition.context?.['contact_name'];
        if (typeof contact !== 'string' || contact.trim().length === 0 || contact.trim().length > 120 ||
          /[\r\n]/.test(contact) || contact.includes('${')) { throw new Error('请先填写本次采集的微信联系人'); }
      }
      let localCollection = AndroidWorkflow.needsMika(steps) ||
        /"type"\s*:\s*"android_accessibility"|"action"\s*:\s*"collection_(open_app|navigate|read_pages|model_read|preview)"/.test(raw);
      if (localCollection) {
        await ensureCollectionAccess(cancellation, true, async (): Promise<boolean> =>
          await bridge.callMethod('workflowRequiresAccessibility', raw, autoSave, directChatCapture) as boolean);
        let destination = '';
        const legacyPublicNotes = steps[0]?.action === 'xhs_public_notes';
        const publicNotes = !definition.defaults && steps[0]?.task_description === '打开小红书' && isPublicNotesGraph(steps);
        const prompt = legacyPublicNotes ? steps[0].task_description : definition.context?.['prompt'];
        if ((legacyPublicNotes || publicNotes) && typeof prompt === 'string' && prompt.trim() !==
          '采集当前页的公开笔记摘录，然后向下翻一页，再采集这一页，最后打开预览。') {
          model = new WorkflowVlm(directChatCapture, localCollection);
          guiConfig = await model.prepareGui(authorize);
          destination = guiConfig.baseUrl + '（' + (guiConfig.model || '服务端默认 Decider') + '）';
        }
        cancellation.throwIfCancelled();
        id = await bridge.callMethod('workflowStartCollection', raw, runName, autoSave, destination, directChatCapture) as string;
      } else {
        id = await bridge.callMethod(interactive ? 'workflowStartInteractive' : 'workflowStart', raw) as string;
      }
      cancellation.setHandler((): void => { model?.cancel(); bridge.callMethod('workflowCancel', id).catch(() => {}); });
      let deadline = Date.now() + (localCollection ? 665000 : 65000);
      while (Date.now() < deadline) {
        cancellation.throwIfCancelled();
        let poll = JSON.parse(await bridge.callMethod('workflowPoll', id) as string) as ExecutionPoll;
        if (poll.v !== 1) { throw new Error('工作流接口版本不兼容'); }
        cancellation.throwIfCancelled();
        if (historyReplyError) { throw new Error(historyReplyError); }
        if (poll.status === 'running' && poll.tools && poll.tools.length > 0) {
          if (model === null) { model = new WorkflowVlm(directChatCapture, localCollection); }
          usedModel = true;
          const reader = model;
          for (const tool of poll.tools) {
            if (historyReads.has(tool.id)) { continue; }
            historyReads.add(tool.id);
            reader.execute(id, tool, (): boolean => cancellation.isCancelled(), authorize, filesDir, runName, true)
              .then((response: string): Promise<boolean> => cancellation.isCancelled() ? Promise.resolve(false) :
                bridge.callMethod('workflowToolReply', id, tool.id, JSON.stringify({ response: response, error: '' })) as Promise<boolean>,
              (failure: Error): Promise<boolean> => cancellation.isCancelled() ? Promise.resolve(false) :
                bridge.callMethod('workflowToolReply', id, tool.id, JSON.stringify({ response: '', error: failure.message.slice(0, 500) || '读图失败' })) as Promise<boolean>)
              .catch((failure: Error): void => { historyReplyError = failure.message || '读图结果无法写入'; })
              .finally((): void => { historyReads.delete(tool.id); });
          }
        } else if (poll.status === 'running' && poll.tool) {
          if (model === null) { model = new WorkflowVlm(directChatCapture, localCollection); }
          usedModel = true;
          let response = ''; let error = '';
          try {
            response = poll.tool.mode === 'planner_config' ? await model.plannerConfig(authorize, (): boolean => cancellation.isCancelled()) :
              poll.tool.mode === 'collection_authorize' ? await model.authorizeCollection(poll.tool, authorize, (): boolean => cancellation.isCancelled()) :
              guiConfig !== null && poll.tool.mode !== 'gui_result' ?
                await model.executeGui(id, poll.tool, guiConfig, (): boolean => cancellation.isCancelled()) :
              await model.execute(id, poll.tool, (): boolean => cancellation.isCancelled(), authorize, filesDir, runName);
          }
          catch (failure) { error = (failure as Error).message.slice(0, 500) || '视觉问答失败'; }
          cancellation.throwIfCancelled();
          if (!await bridge.callMethod('workflowToolReply', id, poll.tool.id, JSON.stringify({ response: response, error: error }))) {
            // The native deadline may have already closed this request and produced its partial result.
            if (poll.tool.mode === 'gui_result' || poll.tool.mode === 'summary') { continue; }
            // Keep the user's refusal or transport error even if the bounded
            // native task expired while its confirmation dialog was open.
            let expired = '视觉问答所属任务已结束，未提交迟到结果';
            throw new Error(error.length > 0 ? error + '；' + expired : expired);
          }
          continue;
        }
        if (poll.status === 'done') {
          let result = JSON.parse(poll.result) as ExecutionResult;
          let facade = new DataManagerFacade(filesDir); facade.ensureReady();
          // ArkTS owns this package's files. The native runner returns results
          // without touching a second repository or generating fabricated logs.
          let runDir = WorkflowStorage.runsDir(filesDir) + '/' + runName;
          facade.storage.ensureDir(runDir);
          if (model !== null && model.captureRequests > 0) {
            result.collectionModelRequests = (result.collectionModelRequests || 0) + model.captureRequests;
          }
          if (result.collectionModelRequests !== undefined) {
            usedModel = (result.collectionModelRequests || 0) > 0 ||
              result.steps.some((step: ExecutionStep): boolean => step.type === 'tool' && step.output?.tool_name === 'vlm_qa');
          }
          let source = usedModel ? 'android_workflow_model' : 'android_workflow';
          let gui = result.steps.find((step: ExecutionStep): boolean =>
            !localCollection && step.status === 'blocked' && step.type === 'gui_action' && step.gui_diagnostics === undefined);
          let message = result.message;
          if (result.status !== 'success' && gui !== undefined) {
            message = '第 ' + gui.id + ' 步需要自动 GUI。请核对设备控制方式。';
          }
          const dayClock = reviewStarted > 0 ? new Date(reviewStarted) : started;
          const reviewDate = dayClock.getFullYear() + '-' + String(dayClock.getMonth() + 1).padStart(2, '0') + '-' + String(dayClock.getDate()).padStart(2, '0');
          const maySave = result.status === 'success' || result.status === 'failed' && result.hasSummaryReadFailure === true;
          if (autoSave && maySave) {
            const verified = localCollection ? (result.summaryEntries || []).filter((entry: WorkflowSummaryEntry): boolean =>
              entry.day === reviewDate && entry.text.trim().length > 0) : [];
            if (verified.length === 0 && result.resultSummary.trim()) { message += '\n未核实到回顾当天的条目，已跳过保存'; }
            result.summaryEntries = verified;
            result.resultSummary = verified.map((entry: WorkflowSummaryEntry): string => entry.text).join('\n');
          }
          let savedSummary = maySave && result.resultSummary.trim().length > 0;
          const readMillis = model?.captureReadMillis || 0;
          let record: SharedRunRecord = { source_kind: source, workflow_file: task.configFileName, run_dir: runDir,
            status: result.status, message: message, collection_model_requests: result.collectionModelRequests,
            elapsed_ms: result.collectionModelRequests !== undefined ? Date.now() - started.getTime() : undefined,
            collection_read_ms: readMillis > 0 ? readMillis : undefined, result_summary: result.resultSummary, steps: result.steps };
          if (result.collectionModelRequests !== undefined) {
            message += ' · 采集模型请求 ' + result.collectionModelRequests + ' 次';
          }
          for (let step of result.steps) {
            let output = step.output;
            if (step.status === 'success' && (step.type === 'gui_task' || step.type === 'gui_action') &&
              output && (output.result || !record.result && output.result_screenshot_path)) {
              record.result_screenshot_path = output.result_screenshot_path;
              record.result_screenshot_paths = output.result_screenshot_paths;
            }
            if (output?.result && step.type === 'gui_task') {
              record.result = output.result;
              record.result_summary = output.result.summary;
              record.result_extraction_error = output.result_extraction_error;
              if (output.result_extraction_error) { message += '\nGUI 结果提取失败：' + output.result_extraction_error; }
            }
          }
          record.message = message;
          if (savedSummary) {
            let startDay = started.getFullYear().toString() + '-' + String(started.getMonth() + 1).padStart(2, '0') + '-' + String(started.getDate()).padStart(2, '0');
            let entries: WorkflowSummaryEntry[] = result.summaryEntries?.length ? result.summaryEntries : [{ day: startDay, text: result.resultSummary }];
            let writes = new Map<string, string>();
            let dailyLogFull = false;
            let name = task.id.replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 80);
            let fileName = 'android-' + name + '.md';
            if (wechatCapture) {
              let contact = String(definition.context?.['contact_name'] || '').trim();
              let encoded = encodeURIComponent(contact);
              let key = encoded.length <= 150 ? encoded : facade.storage.sha256Text(contact);
              fileName = 'com.tencent.mm__' + name + '__' + key + '.md';
            }
            for (let step of result.steps) {
              if (step.status === 'success' && step.output?.mode === 'summary' && step.output.capture_day) {
                step.output.daily_log_path = 'daily-log/' + step.output.capture_day + '/' + fileName;
              }
            }
            for (let entry of entries) {
              if (!/^\d{4}-\d{2}-\d{2}$/.test(entry.day)) { throw new Error('摘要缺少采集日期'); }
              let path = facade.paths.dailyLogRoot + '/' + entry.day + '/' + fileName;
              let previous = writes.get(path) ?? (facade.storage.exists(path) ? facade.storage.readText(path, '\u0000') : '');
              if (previous === '\u0000') { throw new Error('读取已有采集日志失败'); }
              let header = /^<!-- DAILY_LOG_METADATA\s*([\s\S]*?)-->/.exec(previous);
              if (!header && previous.startsWith('<!-- DAILY_LOG_METADATA')) { throw new Error('采集日志元数据不完整'); }
              let existing: SummaryMetadata | null = header ? JSON.parse(header[1]) as SummaryMetadata : null;
              let batches: Record<string, string> = existing?.entry_batch_ids || {};
              let count = (previous.match(/^\d+\. /gm) || []).length;
              let body = previous.replace(/<!-- DAILY_LOG_METADATA[\s\S]*?-->/, '').trim();
              // The Harmony parser separates records at a blank line followed by an entry number.
              if (body && count > 1) {
                let numbers = body.match(/^\d+(?=\. )/gm) || [];
                if (numbers.every((number: string, index: number): boolean => Number(number) === index + 1) &&
                  new RegExp('"latest_entry_index"\\s*:\\s*' + count + '(?=[,}\\s])').test(previous)) {
                  body = body.replace(/\n+(?=\d+\. )/g, '\n\n');
                }
              }
              let entryText = entry.text;
              if (autoSave) {
                const seen = new Set<string>();
                for (const block of dailyLogEntryBlocks(body)) {
                  block.text.split('\n').forEach((line: string): void => { seen.add(line.trim()); });
                }
                const lines = entry.text.split('\n');
                const headers = wechatCapture ? lines.filter((line: string): boolean => /^会话(类型|名称)：/.test(line)) : [];
                const fresh = lines.filter((line: string): boolean => {
                  const key = line.trim();
                  if (!key || headers.includes(line) || seen.has(key)) { return false; }
                  seen.add(key); return true;
                });
                if (fresh.length === 0) { continue; }
                entryText = headers.concat(fresh).join('\n');
              }
              let next = dailyLogMaxEntryId(body, existing?.latest_entry_index || 0, batches) + 1;
              batches[String(next)] = 'workflow:' + runName;
              let logSource = usedModel || /"source_kind"\s*:\s*"android_workflow_model"/.test(previous) ? 'android_workflow_model' : source;
              let envelope: SummaryMetadata = { workflow_metadata: { name: task.title, task_scene_id: task.sceneId, source_kind: logSource }, latest_entry_index: next, entry_batch_ids: batches };
              let content = '<!-- DAILY_LOG_METADATA\n' + JSON.stringify(envelope) + '\n-->\n\n' + (body ? body + '\n\n' : '') + String(next) + '. ' + entryText.replace(/\n(?=\d+\. )/g, '\n  ') + '\n\n';
              if (content.length > 200000 || count >= 60) {
                if (!directChatCapture || autoSave) { throw new Error('当日日志已达保存上限'); }
                dailyLogFull = true;
                continue;
              }
              writes.set(path, content);
            }
            if (dailyLogFull) {
              message += ' · 当日日志已满，采集结果见本机采集';
              record.message = message;
            }
            facade.storage.writeJsonAtomic(runDir + '/run_summary.json', record as Object);
            writes.forEach((content: string, path: string): void => { facade.storage.writeTextAtomic(path, content); });
            savedSummary = writes.size > 0;
            if (savedSummary && result.status === 'success') { CollectionReminderService.recordSuccessfulCollection().catch(() => {}); }
          } else { facade.storage.writeJsonAtomic(runDir + '/run_summary.json', record as Object); }
          let display = directChatCapture ? '' : result.resultSummary || record.result_summary;
          WorkflowStorage.updateTaskRun(filesDir, task.id, result.status, message + (display ? '\n' + display : ''));
          complete = true;
          if (result.status !== 'success') { throw new Error(message); }
          return savedSummary;
        }
        if (poll.status !== 'running') { throw new Error('工作流未完成或已取消'); }
        await new Promise<void>((resolve): void => { setTimeout(resolve, 120); });
      }
      throw new Error('工作流超过执行时限');
    } catch (error) {
      if (!complete) { WorkflowStorage.updateTaskRun(filesDir, task.id, cancellation.isCancelled() ? 'cancelled' : 'failed', (error as Error).message); }
      throw error as Error;
    } finally {
      model?.cancel();
      cancellation.setHandler(null);
      if (!complete && id.length > 0) { await bridge.callMethod('workflowCancel', id); }
    }
  }
}
