import { util } from '@kit.ArkTS';
import fs from '@ohos.file.fs';
import resourceManager from '@ohos.resourceManager';
import { DataManagerStorage } from '../datamanager/DataManagerStorage';
import { WorkflowSwipeConfig } from '../platform/WorkflowSwipeConfig';
import { migrateCollectionWorkflow } from '../platform/CollectionWorkflowMigration';
import { AppLogger } from './AppLogger';
import { workflowSceneConfigs, WorkflowSceneConfig } from './WorkflowSceneConfig';
import { parseJsonCompat, stringifyJsonCompat } from './JsonCompat';
import { decodeUtf8Compat, encodeUtf8Compat } from './TextEncodingCompat';
import {
  WorkflowDefinition,
  WorkflowFileStats,
  WorkflowJsonMap,
  WorkflowJsonValue,
  WorkflowManagedFile,
  WorkflowStep,
  WorkflowTask,
  WorkflowTaskIndex
} from './WorkflowTypes';

const WORKFLOW_DIR = 'workflows';
const CONFIG_DIR = 'configs';
const RUN_DIR = 'runs';
const CHAT_SESSION_DIR = 'chat-sessions';
const TOOL_RUNS_DIR = 'tool-runs';
const MOBILE_GUI_DIR = 'mobile-gui';
const DAILY_LOG_DIR = 'daily-log';
const TASK_INDEX_FILE = 'task-index.json';
const DELETED_DEFAULT_TASKS_FILE = 'deleted-default-tasks.json';
const DEFAULT_WORKFLOW_RAW_ROOT = 'workflows/configs';

interface DefaultWorkflowConfig {
  id: string;
  sceneId: number;
  fileName: string;
  rawFilePath: string;
}

export interface RawWorkflowResourceReader {
  getRawFileContentSync(path: string): Uint8Array;
}

export class SystemResourceManagerReader implements RawWorkflowResourceReader {
  private delegate: resourceManager.ResourceManager;

  constructor(delegate: resourceManager.ResourceManager) {
    this.delegate = delegate;
  }

  getRawFileContentSync(path: string): Uint8Array {
    return this.delegate.getRawFileContentSync(path);
  }
}

type DefaultWorkflowInstallFailureHandler = (rawFilePath: string, cause: Error) => void;

interface LegacyCollectionRoute {
  id: string;
  packageName: string;
  instruction: string;
  pages: number;
}

// Exact defaults distributed before the common Harmony graphs.
const LEGACY_COLLECTION_ROUTES: LegacyCollectionRoute[] = [
  { id: 'default_alipay_bill', packageName: 'com.eg.android.AlipayGphone', instruction: '请打开「我的 → 账单」。', pages: 3 },
  { id: 'default_bilibili_history', packageName: 'tv.danmaku.bili', instruction: '请打开「我的 → 历史记录」。', pages: 3 },
  { id: 'default_ctrip_order', packageName: 'ctrip.android.view', instruction: '请打开「我的 → 待付款 → 全部」。', pages: 3 },
  { id: 'default_dianping_order', packageName: 'com.dianping.v1', instruction: '请打开「我的 → 我的订单」。', pages: 3 },
  { id: 'default_ele_order', packageName: 'me.ele', instruction: '请打开「我的 → 全部」。', pages: 7 },
  { id: 'default_meituan_order', packageName: 'com.sankuai.meituan', instruction: '请打开「我的 → 全部订单」。', pages: 3 },
  { id: 'default_tencent_video_history', packageName: 'com.tencent.qqlive', instruction: '请在个人中心打开「观看历史」。', pages: 3 },
  { id: 'default_xiaohongshu_history', packageName: 'com.xingin.xhs', instruction: '请打开「我 → 浏览记录」。', pages: 3 }
];

const DEFAULT_WORKFLOW_CONFIGS: DefaultWorkflowConfig[] = [
  {
    id: 'default_alipay_bill',
    sceneId: 0,
    fileName: 'default_alipay_bill.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_alipay_bill.json'
  },
  {
    id: 'default_ele_order',
    sceneId: 1,
    fileName: 'default_ele_order.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_ele_order.json'
  },
  {
    id: 'default_bilibili_history',
    sceneId: 2,
    fileName: 'default_bilibili_history.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_bilibili_history.json'
  },
  {
    id: 'default_tencent_video_history',
    sceneId: 2,
    fileName: 'default_tencent_video_history.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_tencent_video_history.json'
  },
  {
    id: 'default_weixin_chat',
    sceneId: 3,
    fileName: 'default_weixin_chat.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_weixin_chat.json'
  },
  {
    id: 'default_weixin_today_chat',
    sceneId: 3,
    fileName: 'default_weixin_today_chat.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_weixin_today_chat.json'
  },
  {
    id: 'default_dianping_order',
    sceneId: 4,
    fileName: 'default_dianping_order.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_dianping_order.json'
  },
  {
    id: 'default_meituan_order',
    sceneId: 4,
    fileName: 'default_meituan_order.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_meituan_order.json'
  },
  {
    id: 'default_weibo_hot_search',
    sceneId: 5,
    fileName: 'default_weibo_hot_search.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_weibo_hot_search.json'
  },
  {
    id: 'default_xhs_public_notes',
    sceneId: 5,
    fileName: 'default_xhs_public_notes.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_xhs_public_notes.json'
  },
  {
    id: 'default_xiaohongshu_history',
    sceneId: 5,
    fileName: 'default_xiaohongshu_history.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_xiaohongshu_history.json'
  },
  {
    id: 'default_ctrip_order',
    sceneId: 6,
    fileName: 'default_ctrip_order.json',
    rawFilePath: DEFAULT_WORKFLOW_RAW_ROOT + '/default_ctrip_order.json'
  }
];

const DEFAULT_WORKFLOW_JSON_CACHE: Record<string, string> = {};

interface PriorWorkflowSteps {
  id: string;
  fingerprints: string[];
}

// Step graphs from the public Android beta.3 version codes 29 and 30, in that order.
const PRE_REFRESH_ANDROID_STEPS: PriorWorkflowSteps[] = [
  { id: 'default_alipay_bill', fingerprints: [
    '64e38224fb147fcc6b79c631783c3e64c6f444f0ff37d8004eea60b74842094e',
    '96f39d5a59f7882b0176dd8c200711727b84be185931a8f66ee7357a81e5d60d'
  ] },
  { id: 'default_ele_order', fingerprints: [
    '8501967ab2176d3c19320304f57ffaf941bbd5963e9d210346edd4e53172ca0f',
    'b87366133a78cb29d4dac9f4a54e0041ea2d9b820471fa231470e97f4adf0d86'
  ] },
  { id: 'default_weibo_hot_search', fingerprints: [
    'b1a8c6ad2f6086452868427eb037967b615b3b23ef4695abd3812ad61db4af5a',
    '5e1c6dfe655fea3a638d9ee64bef8a14527b1f26ade64265c1a8fdc7f768429d'
  ] },
  { id: 'default_weixin_chat', fingerprints: [
    'd9eeceb2a8b1d3bf924ff8c20aac1ffd48520d4f75c1b7bf1b755413637bb67f',
    'ded29eb77aa1f43f07fd736c4a2087f4df07f56800df6de1e974dba9d231772a'
  ] },
  { id: 'default_weixin_today_chat', fingerprints: [
    '99115200ea18db15ab382dfe9f6501afee859594b502733790a9cd97702a8bc5',
    '3612b922bd814453daa02429cfe4fa601271caab69d544a009ed2987d8386bb4'
  ] }
];

interface DeletedDefaultTaskIndex {
  ids: string[];
}

function nowText(): string {
  return new Date().toLocaleString();
}

export class WorkflowStorage {
  static rootDir(filesDir: string): string {
    return filesDir + '/' + WORKFLOW_DIR;
  }

  static configDir(filesDir: string): string {
    return WorkflowStorage.rootDir(filesDir) + '/' + CONFIG_DIR;
  }

  static runsDir(filesDir: string): string {
    return WorkflowStorage.rootDir(filesDir) + '/' + RUN_DIR;
  }

  static chatSessionToolRunsDir(filesDir: string, sessionId: string): string {
    return filesDir.replace(/\\/g, '/').replace(/\/+$/g, '') + '/' + CHAT_SESSION_DIR + '/' + TOOL_RUNS_DIR + '/' +
      WorkflowStorage.sanitizePathSegment(sessionId);
  }

  static chatSessionMobileGuiToolRunRoot(filesDir: string, sessionId: string): string {
    return WorkflowStorage.chatSessionToolRunsDir(filesDir, sessionId) + '/' + MOBILE_GUI_DIR;
  }

  static dailyLogDir(filesDir: string): string {
    return WorkflowStorage.rootDir(filesDir) + '/' + DAILY_LOG_DIR;
  }

  static indexPath(filesDir: string): string {
    return WorkflowStorage.rootDir(filesDir) + '/' + TASK_INDEX_FILE;
  }

  static configPath(filesDir: string, configFileName: string): string {
    return WorkflowStorage.configDir(filesDir) + '/' + configFileName;
  }

  static deletedDefaultsPath(filesDir: string): string {
    return WorkflowStorage.rootDir(filesDir) + '/' + DELETED_DEFAULT_TASKS_FILE;
  }

  static ensureDirectory(path: string): void {
    try {
      if (!fs.accessSync(path)) {
        fs.mkdirSync(path);
      }
    } catch (e) {
      try {
        fs.mkdirSync(path);
      } catch (err) {
      }
    }
  }

  static ensureWorkspace(filesDir: string): void {
    WorkflowStorage.ensureDirectory(WorkflowStorage.rootDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.configDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.runsDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.dailyLogDir(filesDir));
  }

  static ensureChatSessionMobileGuiToolRunRoot(filesDir: string, sessionId: string): string {
    WorkflowStorage.ensureDirectoryTree(filesDir);
    WorkflowStorage.ensureDirectoryTree(WorkflowStorage.chatSessionToolRunsDir(filesDir, sessionId));
    WorkflowStorage.ensureDirectoryTree(WorkflowStorage.chatSessionMobileGuiToolRunRoot(filesDir, sessionId));
    return WorkflowStorage.chatSessionMobileGuiToolRunRoot(filesDir, sessionId);
  }

  static readText(path: string): string {
    try {
      let file = fs.openSync(path, fs.OpenMode.READ_ONLY);
      try {
        let stat = fs.statSync(path);
        let buf = new ArrayBuffer(stat.size);
        fs.readSync(file.fd, buf);
        return decodeUtf8Compat(new Uint8Array(buf));
      } finally {
        fs.closeSync(file);
      }
    } catch (e) {
      let err = e as Error;
      throw err;
    }
  }

  static writeText(path: string, content: string): void {
    try {
      let byteStr = encodeUtf8Compat(content);
      let file = fs.openSync(path, fs.OpenMode.CREATE | fs.OpenMode.WRITE_ONLY | fs.OpenMode.TRUNC);
      try {
        fs.writeSync(file.fd, byteStr.buffer);
      } finally {
        fs.closeSync(file);
      }
    } catch (e) {
      let err = e as Error;
      throw err;
    }
  }

  private static fileExists(path: string): boolean {
    try {
      return fs.accessSync(path);
    } catch (e) {
      return false;
    }
  }

  static installDefaultWorkflowResources(filesDir: string, manager: RawWorkflowResourceReader): void {
    WorkflowStorage.installDefaultWorkflowResourcesWithFailureHandler(filesDir, manager,
      (rawFilePath: string, cause: Error) => {
        AppLogger.warnCause('WorkflowStorage', 'install default workflow rawfile failed path=' + rawFilePath, cause);
      });
  }

  static installDefaultWorkflowResourcesForTest(filesDir: string, manager: RawWorkflowResourceReader,
    onFailure: DefaultWorkflowInstallFailureHandler): number {
    return WorkflowStorage.installDefaultWorkflowResourcesWithFailureHandler(filesDir, manager, onFailure);
  }

  private static installDefaultWorkflowResourcesWithFailureHandler(filesDir: string, manager: RawWorkflowResourceReader,
    onFailure: DefaultWorkflowInstallFailureHandler): number {
    WorkflowStorage.ensureWorkspace(filesDir);
    let shouldInstallConfigs = !WorkflowStorage.fileExists(WorkflowStorage.indexPath(filesDir));
    let failureCount = 0;
    for (let i = 0; i < DEFAULT_WORKFLOW_CONFIGS.length; i++) {
      let config = DEFAULT_WORKFLOW_CONFIGS[i];
      try {
        let rawJson = WorkflowStorage.readRawFileText(manager, config.rawFilePath);
        WorkflowStorage.validateWorkflowJson(rawJson, false);
        DEFAULT_WORKFLOW_JSON_CACHE[config.id] = rawJson;
        if (shouldInstallConfigs && !WorkflowStorage.fileExists(WorkflowStorage.configPath(filesDir, config.fileName))) {
          WorkflowStorage.writeText(WorkflowStorage.configPath(filesDir, config.fileName), rawJson);
        }
      } catch (e) {
        let err = e as Error;
        failureCount++;
        onFailure(config.rawFilePath, err);
      }
    }
    return failureCount;
  }

  private static readRawFileText(manager: RawWorkflowResourceReader, path: string): string {
    let bytes = manager.getRawFileContentSync(path);
    return decodeUtf8Compat(bytes);
  }

  static readBytes(path: string): ArrayBuffer {
    try {
      let file = fs.openSync(path, fs.OpenMode.READ_ONLY);
      try {
        let stat = fs.statSync(path);
        let buf = new ArrayBuffer(stat.size);
        fs.readSync(file.fd, buf);
        return buf;
      } finally {
        fs.closeSync(file);
      }
    } catch (e) {
      let err = e as Error;
      throw err;
    }
  }

  static writeBytes(path: string, data: ArrayBuffer): void {
    try {
      let file = fs.openSync(path, fs.OpenMode.CREATE | fs.OpenMode.WRITE_ONLY | fs.OpenMode.TRUNC);
      try {
        fs.writeSync(file.fd, data);
      } finally {
        fs.closeSync(file);
      }
    } catch (e) {
      let err = e as Error;
      throw err;
    }
  }

  static writeBase64Image(path: string, imageBase64: string): void {
    let helper = new util.Base64Helper();
    let imageBytes = helper.decodeSync(WorkflowStorage.stripImageDataUri(imageBase64));
    WorkflowStorage.writeBytes(path, imageBytes.buffer as ArrayBuffer);
  }

  static readImageAsBase64(path: string): string {
    let helper = new util.Base64Helper();
    return helper.encodeToStringSync(new Uint8Array(WorkflowStorage.readBytes(path)));
  }

  static workflowRunRelativePath(filesDir: string, path: string): string {
    let root = filesDir.replace(/\\/g, '/').replace(/\/+$/g, '');
    let normalized = path.replace(/\\/g, '/');
    if (normalized.startsWith('file://')) {
      normalized = normalized.substring('file://'.length);
    }
    if (normalized.startsWith('workflows/')) {
      return normalized;
    }
    if (normalized.startsWith('chat-sessions/')) {
      return normalized;
    }
    if (normalized.startsWith(root + '/')) {
      return normalized.substring(root.length + 1);
    }
    let marker = '/' + WORKFLOW_DIR + '/';
    let markerIndex = normalized.indexOf(marker);
    if (markerIndex >= 0) {
      return WORKFLOW_DIR + '/' + normalized.substring(markerIndex + marker.length);
    }
    return normalized;
  }

  static workflowImageInputKind(value: string): string {
    let text = value.trim();
    if (text.length === 0) {
      return 'empty';
    }
    if (text.startsWith('data:image/') && text.indexOf('base64,') >= 0) {
      return 'data_uri';
    }
    if (WorkflowStorage.looksLikeBase64Image(text)) {
      return 'base64';
    }
    let normalized = text.replace(/\\/g, '/');
    if (normalized.startsWith('file://')) {
      normalized = normalized.substring('file://'.length);
    }
    if (normalized.startsWith('/') || normalized.startsWith('workflows/') || normalized.startsWith('chat-sessions/') ||
      normalized.startsWith('runs/') ||
      /\.(jpg|jpeg|png|webp|gif)$/i.test(normalized)) {
      return 'path';
    }
    return 'text';
  }

  static resolveWorkflowImageInputAsBase64(filesDir: string, value: string): string {
    let kind = WorkflowStorage.workflowImageInputKind(value);
    if (kind === 'empty') {
      return '';
    }
    if (kind === 'data_uri') {
      return WorkflowStorage.stripImageDataUri(value);
    }
    if (kind === 'base64') {
      return value.replace(/\s+/g, '');
    }
    if (kind === 'path') {
      return WorkflowStorage.readImageAsBase64(WorkflowStorage.workflowAbsolutePath(filesDir, value));
    }
    return value;
  }

  private static sanitizePathSegment(value: string): string {
    let text = String(value || '');
    if (text.length === 0) {
      return 'unknown';
    }
    let sanitized = text.replace(/[^A-Za-z0-9_-]/g, '_').replace(/[.]/g, '_');
    if (sanitized.replace(/_/g, '').length === 0) {
      return 'unknown';
    }
    return sanitized;
  }

  static ensureDirectoryTree(path: string): void {
    let normalized = path.replace(/\\/g, '/').replace(/\/+$/g, '');
    if (normalized.length === 0) {
      return;
    }
    let parts = normalized.split('/');
    let current = '';
    for (let i = 0; i < parts.length; i++) {
      if (parts[i].length === 0) {
        if (i === 0) {
          current = '/';
        }
        continue;
      }
      if (current === '' || current === '/') {
        current += parts[i];
      } else {
        current += '/' + parts[i];
      }
      WorkflowStorage.ensureDirectory(current);
      WorkflowStorage.assertDirectoryExists(current);
    }
    WorkflowStorage.assertDirectoryExists(normalized);
  }

  private static assertDirectoryExists(path: string): void {
    try {
      let stat = fs.statSync(path);
      if (!stat.isDirectory()) {
        throw new Error('Path is not a directory: ' + path);
      }
    } catch (e) {
      let err = e as Error;
      throw new Error('Failed to ensure directory: ' + path + ', ' + (err.message || String(e)));
    }
  }

  private static assertSafeWorkflowPath(root: string, normalized: string): void {
    if (normalized.length === 0) {
      throw new Error('Path is empty');
    }
    let segments = normalized.split('/');
    for (let i = 0; i < segments.length; i++) {
      if (segments[i] === '.' || segments[i] === '..') {
        throw new Error('Path escapes filesDir: ' + normalized);
      }
    }
    if (normalized.startsWith('/')) {
      if (normalized !== root && !normalized.startsWith(root + '/')) {
        throw new Error('Path escapes filesDir: ' + normalized);
      }
    }
  }

  private static workflowAbsolutePath(filesDir: string, path: string): string {
    let root = filesDir.replace(/\\/g, '/').replace(/\/+$/g, '');
    let normalized = path.trim().replace(/\\/g, '/');
    if (normalized.startsWith('file://')) {
      normalized = normalized.substring('file://'.length);
    }
    WorkflowStorage.assertSafeWorkflowPath(root, normalized);
    if (normalized.startsWith('/')) {
      return normalized;
    }
    if (normalized.startsWith('workflows/') || normalized.startsWith('chat-sessions/') ||
      normalized.startsWith('runs/')) {
      if (normalized.startsWith('runs/')) {
        return WorkflowStorage.rootDir(root) + '/' + normalized;
      }
      return root + '/' + normalized;
    }
    return root + '/' + normalized;
  }

  private static stripImageDataUri(value: string): string {
    let text = value.trim();
    let marker = 'base64,';
    let markerIndex = text.indexOf(marker);
    if (text.startsWith('data:image/') && markerIndex >= 0) {
      return text.substring(markerIndex + marker.length).replace(/\s+/g, '');
    }
    return text.replace(/\s+/g, '');
  }

  private static looksLikeBase64Image(value: string): boolean {
    let text = value.replace(/\s+/g, '');
    return text.startsWith('/9j/') || text.startsWith('iVBORw0KGgo') ||
      text.startsWith('R0lGOD') || text.startsWith('UklGR');
  }

  static validateWorkflowJson(rawJson: string, requireSteps: boolean = true): WorkflowDefinition {
    let parsed = parseJsonCompat<WorkflowDefinition>(rawJson);
    if (!parsed.steps) {
      throw new Error('workflow.steps 不能为空');
    }
    if (requireSteps && parsed.steps.length === 0) {
      throw new Error('workflow.steps 不能为空');
    }
    let seen: Record<string, boolean> = {};
    for (let i = 0; i < parsed.steps.length; i++) {
      let step = parsed.steps[i];
      if (step.id === undefined || step.id === null) {
        throw new Error('workflow step 缺少 id');
      }
      if (!step.type || step.type.length === 0) {
        throw new Error('workflow step 缺少 type');
      }
      let id = String(step.id);
      if (seen[id]) {
        throw new Error('重复的 workflow step id: ' + id);
      }
      seen[id] = true;
      if (!WorkflowStorage.isSupportedStepType(step.type)) {
        throw new Error('暂不支持的 step type: ' + step.type);
      }
    }
    return parsed;
  }

  static isSupportedStepType(stepType: string): boolean {
    return stepType === 'gui_task' || stepType === 'gui_action' || stepType === 'tool' ||
      stepType === 'loop' || stepType === 'if' || stepType === 'android_accessibility';
  }

  static loadTasks(filesDir: string): WorkflowTask[] {
    WorkflowStorage.ensureWorkspace(filesDir);
    let path = WorkflowStorage.indexPath(filesDir);
    try {
      if (!fs.accessSync(path)) {
        let recovered = WorkflowStorage.recoverTasksFromConfigFiles(filesDir);
        if (recovered.length > 0) {
          let syncedRecovered = WorkflowStorage.syncTasksFromConfigFiles(filesDir,
            WorkflowStorage.syncCodeDefinedDefaultTasks(filesDir, recovered));
          WorkflowStorage.saveTasks(filesDir, syncedRecovered);
          return syncedRecovered;
        }
        let defaults = WorkflowStorage.createDefaultTasks(filesDir);
        WorkflowStorage.saveTasks(filesDir, defaults);
        return defaults;
      }
      let parsed = parseJsonCompat<WorkflowTaskIndex>(WorkflowStorage.readText(path));
      let tasks = parsed.tasks || [];
      let syncedTasks = WorkflowStorage.syncTasksFromConfigFiles(filesDir,
        WorkflowStorage.syncCodeDefinedDefaultTasks(filesDir, tasks));
      if (!WorkflowStorage.areTaskListsEqual(tasks, syncedTasks)) {
        WorkflowStorage.saveTasks(filesDir, syncedTasks);
      }
      return syncedTasks;
    } catch (e) {
      WorkflowStorage.backupBrokenTaskIndex(filesDir);
      let recovered = WorkflowStorage.recoverTasksFromConfigFiles(filesDir);
      if (recovered.length > 0) {
        let syncedRecovered = WorkflowStorage.syncTasksFromConfigFiles(filesDir,
            WorkflowStorage.syncCodeDefinedDefaultTasks(filesDir, recovered));
        WorkflowStorage.saveTasks(filesDir, syncedRecovered);
        return syncedRecovered;
      }
      return WorkflowStorage.createDefaultTasks(filesDir);
    }
  }

  private static syncCodeDefinedDefaultTasks(filesDir: string, tasks: WorkflowTask[]): WorkflowTask[] {
    let defaults = WorkflowStorage.createDefaultTasks(filesDir, false);
    let deletedDefaults = WorkflowStorage.readDeletedDefaultTaskSet(filesDir);
    let defaultById: Record<string, WorkflowTask> = {};
    for (let i = 0; i < defaults.length; i++) {
      defaultById[defaults[i].id] = defaults[i];
    }

    let nextTasks: WorkflowTask[] = [];
    let storedDefaultIds: Record<string, boolean> = {};
    for (let i = 0; i < tasks.length; i++) {
      let task = tasks[i];
      let defaultTask = defaultById[task.id];
      if (defaultTask) {
        storedDefaultIds[task.id] = true;
        const merged = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
        if (task.configFileName) {
          // Saving writes the config first. It can contain a newer edit even if the
          // index already uses the current template or still lacks the modification flag.
          try {
            const file = WorkflowStorage.readText(WorkflowStorage.configPath(filesDir, task.configFileName));
            if (file !== task.workflowJson) {
              const upgraded = WorkflowStorage.migrateRefreshedDefaultWorkflow(task.id, file, defaultTask.workflowJson) ||
                WorkflowStorage.migrateBundledWorkflow(task.id, file);
              const candidate = upgraded || file;
              const definition = WorkflowStorage.validateWorkflowJson(candidate, false);
              const factory = WorkflowStorage.validateWorkflowJson(defaultTask.workflowJson, false);
              const stock = WorkflowStorage.sameJsonValue(definition as Object, factory as Object);
              if (upgraded && stock) {
                // A stale factory file must never replace the updated index or its edits.
                WorkflowStorage.writeConfig(filesDir, merged);
              } else if (!task.isUserModified && !stock) {
                merged.workflowJson = candidate;
                merged.isUserModified = true;
              }
            }
          } catch (error) { }
        }
        nextTasks.push(merged);
      } else if (WorkflowStorage.isCodeDefinedDefaultTaskId(task.id)) {
        continue;
      } else {
        nextTasks.push(task);
      }
    }
    for (let i = 0; i < defaults.length; i++) {
      let defaultId = defaults[i].id;
      if (!storedDefaultIds[defaultId] && !deletedDefaults[defaultId]) {
        nextTasks.push(defaults[i]);
      }
    }
    return nextTasks;
  }

  private static sameJsonValue(left: WorkflowJsonValue, right: WorkflowJsonValue): boolean {
    if (left === right) { return true; }
    if (left === null || right === null || typeof left !== 'object' || typeof right !== 'object' ||
      Array.isArray(left) !== Array.isArray(right)) { return false; }
    const leftKeys = Object.keys(left);
    const rightKeys = Object.keys(right);
    const leftFields = left as WorkflowJsonMap;
    const rightFields = right as WorkflowJsonMap;
    return leftKeys.length === rightKeys.length && leftKeys.every((key: string): boolean =>
      rightKeys.indexOf(key) >= 0 && WorkflowStorage.sameJsonValue(leftFields[key], rightFields[key]));
  }

  private static syncTasksFromConfigFiles(filesDir: string, tasks: WorkflowTask[]): WorkflowTask[] {
    let synced: WorkflowTask[] = [];
    for (let i = 0; i < tasks.length; i++) {
      synced.push(WorkflowStorage.taskWithLatestValidConfig(filesDir, tasks[i]));
    }
    return synced;
  }

  private static taskWithLatestValidConfig(filesDir: string, task: WorkflowTask): WorkflowTask {
    let usesIndex = (WorkflowStorage.isCodeDefinedDefaultTaskId(task.id) && task.isUserModified !== true) ||
      task.configFileName.length === 0;
    try {
      let currentJson = WorkflowStorage.readTaskWorkflowJson(filesDir, task);
      let rawJson = currentJson;
      let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
      rawJson = WorkflowStorage.prepareSwipeJson(rawJson, workflow);
      let title = usesIndex ? task.title : WorkflowStorage.titleForWorkflow(workflow);
      let source = usesIndex ? task.source : WorkflowStorage.sourceForWorkflow(workflow);
      if (rawJson === task.workflowJson && title === task.title && source === task.source) {
        return task;
      }
      return {
        id: task.id,
        sceneId: task.sceneId,
        icon: task.icon,
        iconColor: task.iconColor,
        title: title,
        source: source,
        enabled: task.enabled,
        configFileName: task.configFileName,
        workflowJson: rawJson,
        lastStatus: task.lastStatus,
        lastRun: task.lastRun,
        lastMessage: task.lastMessage,
        isUserModified: task.isUserModified
      };
    } catch (e) {
      return task;
    }
  }

  static readTaskWorkflowJson(filesDir: string, task: WorkflowTask): string {
    return WorkflowStorage.normalizeCollectionGraph(task.id, WorkflowStorage.readStoredTaskWorkflowJson(filesDir, task));
  }

  private static readStoredTaskWorkflowJson(filesDir: string, task: WorkflowTask): string {
    if (WorkflowStorage.isCodeDefinedDefaultTaskId(task.id) && task.isUserModified !== true) {
      return task.workflowJson;
    }
    if (task.configFileName.length > 0) {
      try {
        return WorkflowStorage.readText(WorkflowStorage.configPath(filesDir, task.configFileName));
      } catch (e) {
      }
    }
    return task.workflowJson;
  }

  private static backupBrokenTaskIndex(filesDir: string): void {
    let path = WorkflowStorage.indexPath(filesDir);
    try {
      if (fs.accessSync(path)) {
        WorkflowStorage.writeText(path + '.broken.' + String(new Date().getTime()), WorkflowStorage.readText(path));
      }
    } catch (e) {
    }
  }

  private static recoverTasksFromConfigFiles(filesDir: string): WorkflowTask[] {
    let files = WorkflowStorage.listConfigFiles(filesDir);
    let recovered: WorkflowTask[] = [];
    for (let i = 0; i < files.length; i++) {
      try {
        let rawJson = WorkflowStorage.readText(files[i].path);
        let taskId = WorkflowStorage.taskIdFromConfigName(files[i].name);
        let defaultTask = WorkflowStorage.findDefaultTask(filesDir, taskId);
        let sceneId = defaultTask ? defaultTask.sceneId : 0;
        let task = WorkflowStorage.createTaskFromJson(filesDir, sceneId, rawJson, taskId, false);
        task.configFileName = files[i].name;
        if (defaultTask) {
          const recoveredGraph = WorkflowStorage.validateWorkflowJson(task.workflowJson, false);
          const bundledGraph = WorkflowStorage.validateWorkflowJson(defaultTask.workflowJson, false);
          task.isUserModified = !WorkflowStorage.sameJsonValue(recoveredGraph as Object, bundledGraph as Object);
          task = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
        }
        recovered.push(task);
      } catch (e) {
      }
    }
    return recovered;
  }

  private static taskIdFromConfigName(configName: string): string {
    let name = configName;
    let slash = name.lastIndexOf('/');
    if (slash >= 0 && slash < name.length - 1) {
      name = name.substring(slash + 1);
    }
    if (name.endsWith('.json')) {
      return name.substring(0, name.length - 5);
    }
    return name;
  }

  private static readDeletedDefaultTaskSet(filesDir: string): Record<string, boolean> {
    let deleted: Record<string, boolean> = {};
    try {
      let parsed = parseJsonCompat<DeletedDefaultTaskIndex>(WorkflowStorage.readText(WorkflowStorage.deletedDefaultsPath(filesDir)));
      let ids = parsed.ids || [];
      for (let i = 0; i < ids.length; i++) {
        deleted[ids[i]] = true;
      }
    } catch (e) {
    }
    return deleted;
  }

  private static writeDeletedDefaultTaskSet(filesDir: string, deleted: Record<string, boolean>): void {
    let ids = Object.keys(deleted);
    let index: DeletedDefaultTaskIndex = {
      ids: ids
    };
    WorkflowStorage.writeText(WorkflowStorage.deletedDefaultsPath(filesDir), stringifyJsonCompat(index as Object, 2));
  }

  private static markDefaultTaskDeleted(filesDir: string, taskId: string): void {
    if (!WorkflowStorage.isCodeDefinedDefaultTaskId(taskId)) {
      return;
    }
    let deleted = WorkflowStorage.readDeletedDefaultTaskSet(filesDir);
    deleted[taskId] = true;
    WorkflowStorage.writeDeletedDefaultTaskSet(filesDir, deleted);
  }

  private static unmarkDefaultTaskDeleted(filesDir: string, taskId: string): void {
    if (!WorkflowStorage.isCodeDefinedDefaultTaskId(taskId)) {
      return;
    }
    let deleted = WorkflowStorage.readDeletedDefaultTaskSet(filesDir);
    if (!deleted[taskId]) {
      return;
    }
    let nextDeleted: Record<string, boolean> = {};
    let ids = Object.keys(deleted);
    for (let i = 0; i < ids.length; i++) {
      if (ids[i] !== taskId) {
        nextDeleted[ids[i]] = true;
      }
    }
    WorkflowStorage.writeDeletedDefaultTaskSet(filesDir, nextDeleted);
  }

  private static clearDeletedDefaultTaskSet(filesDir: string): void {
    try {
      fs.unlinkSync(WorkflowStorage.deletedDefaultsPath(filesDir));
    } catch (e) {
    }
  }

  private static mergeStoredStateIntoDefaultTask(defaultTask: WorkflowTask, storedTask: WorkflowTask): WorkflowTask {
    let sceneId = storedTask.sceneId >= 0 ? storedTask.sceneId : defaultTask.sceneId;
    let userModified = storedTask.isUserModified === true;
    const refreshed = WorkflowStorage.migrateRefreshedDefaultWorkflow(defaultTask.id, storedTask.workflowJson,
      defaultTask.workflowJson);
    let migrated = refreshed ? '' : WorkflowStorage.migrateBundledWorkflow(defaultTask.id, storedTask.workflowJson);
    let workflowJson = refreshed || migrated || (userModified ?
      WorkflowStorage.nonEmptyOrDefault(storedTask.workflowJson, defaultTask.workflowJson) :
      WorkflowStorage.defaultWithSavedSwipes(defaultTask.workflowJson, storedTask.workflowJson));
    // Older indexes and tasks recovered from config files may lack the modification flag.
    // Only recognized stock steps are eligible for replacement.
    if (!userModified && !refreshed && !migrated &&
      storedTask.workflowJson && storedTask.workflowJson !== workflowJson) {
      try {
        WorkflowStorage.validateWorkflowJson(storedTask.workflowJson, false);
        workflowJson = storedTask.workflowJson;
      } catch (error) { }
    }
    return {
      id: defaultTask.id,
      sceneId: sceneId,
      icon: WorkflowStorage.nonEmptyOrDefault(storedTask.icon, WorkflowStorage.iconForScene(sceneId)),
      iconColor: WorkflowStorage.nonEmptyOrDefault(storedTask.iconColor, WorkflowStorage.colorForScene(sceneId)),
      title: migrated && ((defaultTask.id === 'default_weibo_hot_search' && storedTask.title === '读取微博热搜') ||
        (defaultTask.id === 'default_weixin_chat' && storedTask.title === '收集指定微信用户近3页的聊天记录')) ?
        defaultTask.title : WorkflowStorage.nonEmptyOrDefault(storedTask.title, defaultTask.title),
      source: migrated && defaultTask.id === 'default_weibo_hot_search' && storedTask.source === 'android-weibo-hot-search' ?
        defaultTask.source : WorkflowStorage.nonEmptyOrDefault(storedTask.source, defaultTask.source),
      enabled: storedTask.enabled === false ? false : storedTask.enabled === true ? true : defaultTask.enabled,
      configFileName: WorkflowStorage.nonEmptyOrDefault(storedTask.configFileName, defaultTask.configFileName),
      workflowJson: workflowJson,
      lastStatus: WorkflowStorage.nonEmptyOrDefault(storedTask.lastStatus, defaultTask.lastStatus),
      lastRun: WorkflowStorage.nonEmptyOrDefault(storedTask.lastRun, defaultTask.lastRun),
      lastMessage: WorkflowStorage.nonEmptyOrDefault(storedTask.lastMessage, defaultTask.lastMessage),
      isUserModified: userModified
    };
  }

  static mergeCodeDefinedDefaultTaskForTest(defaultTask: WorkflowTask, storedTask: WorkflowTask): WorkflowTask {
    return WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, storedTask);
  }

  private static findDefaultTask(filesDir: string, taskId: string): WorkflowTask | null {
    let defaults = WorkflowStorage.createDefaultTasks(filesDir, false);
    for (let i = 0; i < defaults.length; i++) {
      if (defaults[i].id === taskId) {
        return defaults[i];
      }
    }
    return null;
  }

  private static areTaskListsEqual(left: WorkflowTask[], right: WorkflowTask[]): boolean {
    return stringifyJsonCompat(left as Object) === stringifyJsonCompat(right as Object);
  }

  private static isCodeDefinedDefaultTaskId(taskId: string): boolean {
    return taskId.startsWith('default_');
  }

  private static nonEmptyOrDefault(value: string, fallback: string): string {
    if (value && value.length > 0) {
      return value;
    }
    return fallback;
  }

  static saveTasks(filesDir: string, tasks: WorkflowTask[]): void {
    WorkflowStorage.ensureWorkspace(filesDir);
    for (let i = 0; i < tasks.length; i++) {
      WorkflowStorage.writeConfig(filesDir, tasks[i]);
    }
    WorkflowStorage.writeTaskIndex(filesDir, tasks);
  }

  private static writeTaskIndex(filesDir: string, tasks: WorkflowTask[]): void {
    WorkflowStorage.ensureWorkspace(filesDir);
    let index: WorkflowTaskIndex = {
      version: 1,
      tasks: tasks
    };
    WorkflowStorage.writeText(WorkflowStorage.indexPath(filesDir), stringifyJsonCompat(index, 2));
  }

  static writeConfig(filesDir: string, task: WorkflowTask): void {
    if (task.configFileName.length === 0) {
      return;
    }
    WorkflowStorage.ensureWorkspace(filesDir);
    WorkflowStorage.writeText(WorkflowStorage.configPath(filesDir, task.configFileName), task.workflowJson);
  }

  private static prepareTaskForUpsert(filesDir: string, task: WorkflowTask): WorkflowTask {
    let defaultTask = WorkflowStorage.findDefaultTask(filesDir, task.id);
    if (defaultTask) {
      WorkflowStorage.unmarkDefaultTaskDeleted(filesDir, task.id);
      if (task.isUserModified !== true && task.workflowJson !== defaultTask.workflowJson) {
        task.isUserModified = true;
      }
      task = WorkflowStorage.mergeStoredStateIntoDefaultTask(defaultTask, task);
    }
    task.workflowJson = WorkflowStorage.prepareSwipeJson(task.workflowJson, WorkflowStorage.validateWorkflowJson(task.workflowJson, false));
    return task;
  }

  private static replaceTaskInList(tasks: WorkflowTask[], task: WorkflowTask): WorkflowTask[] {
    let nextTasks: WorkflowTask[] = [];
    let found = false;
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === task.id) {
        nextTasks.push(task);
        found = true;
      } else {
        nextTasks.push(tasks[i]);
      }
    }
    if (!found) {
      nextTasks.push(task);
    }
    return nextTasks;
  }

  static upsertTask(filesDir: string, task: WorkflowTask): WorkflowTask[] {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let preparedTask = WorkflowStorage.prepareTaskForUpsert(filesDir, task);
    let nextTasks = WorkflowStorage.replaceTaskInList(tasks, preparedTask);
    WorkflowStorage.writeConfig(filesDir, preparedTask);
    WorkflowStorage.writeTaskIndex(filesDir, nextTasks);
    return nextTasks;
  }

  static deleteTask(filesDir: string, taskId: string): WorkflowTask[] {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let nextTasks: WorkflowTask[] = [];
    let configFileName = '';
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === taskId) {
        configFileName = tasks[i].configFileName;
      } else {
        nextTasks.push(tasks[i]);
      }
    }
    WorkflowStorage.markDefaultTaskDeleted(filesDir, taskId);
    if (configFileName.length > 0) {
      try {
        fs.unlinkSync(WorkflowStorage.configPath(filesDir, configFileName));
      } catch (e) {
      }
    }
    WorkflowStorage.writeTaskIndex(filesDir, nextTasks);
    return nextTasks;
  }

  static updateTaskEnabled(filesDir: string, taskId: string, enabled: boolean): WorkflowTask[] {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let changed = false;
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === taskId) {
        tasks[i].enabled = enabled;
        changed = true;
        break;
      }
    }
    if (changed) {
      WorkflowStorage.writeTaskIndex(filesDir, tasks);
    }
    return tasks;
  }

  static updateTaskRun(filesDir: string, taskId: string, status: string, message: string): WorkflowTask[] {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let changed = false;
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === taskId) {
        tasks[i].lastStatus = status;
        tasks[i].lastRun = nowText();
        tasks[i].lastMessage = message;
        changed = true;
        break;
      }
    }
    if (changed) {
      WorkflowStorage.writeTaskIndex(filesDir, tasks);
    }
    return tasks;
  }

  static updateTaskContextValues(filesDir: string, taskId: string, values: WorkflowJsonMap): WorkflowTask[] {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let currentTask: WorkflowTask | null = null;
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === taskId) {
        currentTask = tasks[i];
        break;
      }
    }
    if (!currentTask) {
      throw new Error('Workflow 已不存在');
    }
    const previousJson = WorkflowStorage.readStoredTaskWorkflowJson(filesDir, currentTask);
    let workflow = WorkflowStorage.validateWorkflowJson(WorkflowStorage.normalizeCollectionGraph(taskId, previousJson), false);
    let context: WorkflowJsonMap = workflow.context ? workflow.context : {};
    for (const key of Object.keys(values)) {
      context[key] = values[key];
    }
    workflow.context = context;
    let rawJson = stringifyJsonCompat(workflow as Object, 2);
    let nextTask = WorkflowStorage.createTaskFromJson(filesDir, currentTask.sceneId, rawJson, currentTask.id);
    nextTask.enabled = currentTask.enabled;
    nextTask.lastStatus = currentTask.lastStatus;
    nextTask.lastRun = currentTask.lastRun;
    nextTask.lastMessage = currentTask.lastMessage;
    nextTask.configFileName = currentTask.configFileName;
    nextTask.isUserModified = currentTask.isUserModified;
    let preparedTask = WorkflowStorage.prepareTaskForUpsert(filesDir, nextTask);
    let nextTasks = WorkflowStorage.replaceTaskInList(tasks, preparedTask);
    WorkflowStorage.writeConfig(filesDir, preparedTask);
    try {
      WorkflowStorage.writeTaskIndex(filesDir, nextTasks);
    } catch (error) {
      preparedTask.workflowJson = previousJson;
      try { WorkflowStorage.writeConfig(filesDir, preparedTask); }
      catch (restoreError) { AppLogger.errorCause('WorkflowStorage', 'Task input rollback failed', restoreError as Error); }
      throw error as Error;
    }
    return nextTasks;
  }

  private static titleForWorkflow(workflow: WorkflowDefinition): string {
    let metadata = workflow.metadata;
    return metadata && metadata.description ? metadata.description : '自定义 Workflow';
  }

  private static sourceForWorkflow(workflow: WorkflowDefinition): string {
    let metadata = workflow.metadata;
    return metadata && metadata.name ? metadata.name : 'workflow';
  }

  private static copyTitleBase(title: string): string {
    let current = title;
    while (true) {
      let stripped = WorkflowStorage.stripCopySuffix(current);
      if (stripped === current) {
        break;
      }
      current = stripped;
    }
    return current.length > 0 ? current : '自定义 Workflow';
  }

  private static stripCopySuffix(title: string): string {
    let marker = ' 复制';
    let markerIndex = title.lastIndexOf(marker);
    if (markerIndex < 0) {
      return title;
    }
    let suffix = title.substring(markerIndex + marker.length);
    if (suffix.length === 0) {
      return title.substring(0, markerIndex);
    }
    if (!suffix.startsWith(' ')) {
      return title;
    }
    let numberText = suffix.substring(1);
    if (numberText.length === 0) {
      return title;
    }
    for (let i = 0; i < numberText.length; i++) {
      let code = numberText.charCodeAt(i);
      if (code < 48 || code > 57) {
        return title;
      }
    }
    return title.substring(0, markerIndex);
  }

  private static uniqueCopyTitle(tasks: WorkflowTask[], title: string): string {
    let existing: Record<string, boolean> = {};
    for (let i = 0; i < tasks.length; i++) {
      existing[tasks[i].title] = true;
    }
    let base = WorkflowStorage.copyTitleBase(title);
    let candidate = base + ' 复制';
    if (!existing[candidate]) {
      return candidate;
    }
    let index = 2;
    while (existing[base + ' 复制 ' + index]) {
      index++;
    }
    return base + ' 复制 ' + index;
  }

  private static uniqueTaskId(filesDir: string, tasks: WorkflowTask[]): string {
    let existing: Record<string, boolean> = {};
    for (let i = 0; i < tasks.length; i++) {
      existing[tasks[i].id] = true;
    }
    let base = 'task_' + new Date().getTime();
    let candidate = base;
    let index = 1;
    while (existing[candidate] || WorkflowStorage.fileExists(WorkflowStorage.configPath(filesDir, candidate + '.json'))) {
      candidate = base + '_' + index;
      index++;
    }
    return candidate;
  }

  private static workflowJsonWithDescription(rawJson: string, title: string): string {
    let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
    if (!workflow.metadata) {
      workflow.metadata = {};
    }
    workflow.metadata.description = title;
    return stringifyJsonCompat(workflow as Object, 2);
  }

  static renameTask(filesDir: string, taskId: string, title: string): WorkflowTask[] {
    return WorkflowStorage.updateTaskInfo(filesDir, taskId, title);
  }

  static updateTaskInfo(filesDir: string, taskId: string, title: string, sceneId: number = -1): WorkflowTask[] {
    const name = title.trim();
    if (name.length === 0) { throw new Error('请输入任务名称'); }
    const tasks = WorkflowStorage.loadTasks(filesDir);
    const task = tasks.find((candidate: WorkflowTask): boolean => candidate.id === taskId);
    if (!task) { throw new Error('任务已不存在'); }
    const titleChanged = task.title !== name;
    const sceneChanged = sceneId !== -1 && task.sceneId !== sceneId;
    if (!titleChanged && !sceneChanged) { return tasks; }
    if (sceneChanged && !workflowSceneConfigs().some((scene: WorkflowSceneConfig): boolean => scene.sceneId === sceneId)) {
      throw new Error('请选择有效的任务分类');
    }

    const previousJson = titleChanged ? WorkflowStorage.readTaskWorkflowJson(filesDir, task) : '';
    if (titleChanged) {
      task.workflowJson = WorkflowStorage.workflowJsonWithDescription(previousJson, name);
      task.title = name;
    }
    if (sceneChanged) {
      task.sceneId = sceneId;
      task.icon = WorkflowStorage.iconForScene(sceneId);
      task.iconColor = WorkflowStorage.colorForScene(sceneId);
    }
    const prepared = titleChanged ? WorkflowStorage.prepareTaskForUpsert(filesDir, task) : task;
    const nextTasks = WorkflowStorage.replaceTaskInList(tasks, prepared);
    if (titleChanged) { WorkflowStorage.writeConfig(filesDir, prepared); }
    try {
      WorkflowStorage.writeTaskIndex(filesDir, nextTasks);
    } catch (error) {
      if (titleChanged) {
        prepared.workflowJson = previousJson;
        try { WorkflowStorage.writeConfig(filesDir, prepared); }
        catch (restoreError) { AppLogger.errorCause('WorkflowStorage', 'Task info rollback failed', restoreError as Error); }
      }
      throw error as Error;
    }
    return nextTasks;
  }

  static duplicateTask(filesDir: string, taskId: string): WorkflowTask {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    let sourceTask: WorkflowTask | null = null;
    for (let i = 0; i < tasks.length; i++) {
      if (tasks[i].id === taskId) {
        sourceTask = tasks[i];
        break;
      }
    }
    if (!sourceTask) {
      throw new Error('Workflow 已不存在');
    }

    let copyTitle = WorkflowStorage.uniqueCopyTitle(tasks, sourceTask.title);
    let copyJson = WorkflowStorage.workflowJsonWithDescription(
      WorkflowStorage.readTaskWorkflowJson(filesDir, sourceTask),
      copyTitle
    );
    let copyId = WorkflowStorage.uniqueTaskId(filesDir, tasks);
    let copyTask = WorkflowStorage.createTaskFromJson(filesDir, sourceTask.sceneId, copyJson, copyId);
    copyTask.enabled = sourceTask.enabled;
    copyTask.lastStatus = '未运行';
    copyTask.lastRun = '尚未执行';
    copyTask.lastMessage = '复制自“' + sourceTask.title + '”';
    tasks.push(copyTask);
    WorkflowStorage.writeConfig(filesDir, copyTask);
    WorkflowStorage.writeTaskIndex(filesDir, tasks);
    return copyTask;
  }

  static createTaskFromJson(filesDir: string, sceneId: number, rawJson: string, existingId?: string, prepareSwipes: boolean = true): WorkflowTask {
    rawJson = WorkflowStorage.normalizeCollectionGraph(existingId || '', rawJson);
    let workflow = WorkflowStorage.validateWorkflowJson(rawJson, false);
    if (prepareSwipes) { rawJson = WorkflowStorage.prepareSwipeJson(rawJson, workflow); }
    let title = WorkflowStorage.titleForWorkflow(workflow);
    let source = WorkflowStorage.sourceForWorkflow(workflow);
    let taskId = existingId && existingId.length > 0 ? existingId : 'task_' + new Date().getTime();
    let configName = taskId + '.json';
    return {
      id: taskId,
      sceneId: sceneId,
      icon: WorkflowStorage.iconForScene(sceneId),
      iconColor: WorkflowStorage.colorForScene(sceneId),
      title: title,
      source: source,
      enabled: true,
      configFileName: configName,
      workflowJson: rawJson,
      lastStatus: '未运行',
      lastRun: '尚未执行',
      lastMessage: '点击运行后开始执行 workflow'
    };
  }

  static iconForScene(sceneId: number): string {
    if (sceneId === 0) {
      return 'Buy';
    }
    if (sceneId === 1) {
      return 'Food';
    }
    if (sceneId === 2) {
      return 'Play';
    }
    if (sceneId === 3) {
      return 'Chat';
    }
    if (sceneId === 4) {
      return 'Life';
    }
    if (sceneId === 6) {
      return 'Trip';
    }
    return 'Social';
  }

  static colorForScene(sceneId: number): string {
    if (sceneId === 0) {
      return '#4B8BFF';
    }
    if (sceneId === 1) {
      return '#39BFA3';
    }
    if (sceneId === 2) {
      return '#8066FF';
    }
    if (sceneId === 3) {
      return '#FF9347';
    }
    if (sceneId === 4) {
      return '#F59E0B';
    }
    if (sceneId === 6) {
      return '#0EA5E9';
    }
    return '#E85D8E';
  }

  static createDefaultTasks(filesDir: string, prepareSwipes: boolean = true): WorkflowTask[] {
    WorkflowStorage.ensureWorkspace(filesDir);
    let tasks: WorkflowTask[] = [];
    for (let i = 0; i < DEFAULT_WORKFLOW_CONFIGS.length; i++) {
      let config = DEFAULT_WORKFLOW_CONFIGS[i];
      tasks.push(WorkflowStorage.createTaskFromJson(filesDir, config.sceneId,
        WorkflowStorage.defaultWorkflowJsonForConfig(filesDir, config), config.id, prepareSwipes));
    }
    return tasks;
  }

  static defaultWorkflowForScene(sceneId: number, filesDir: string = ''): string {
    if (sceneId === 1) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_ele_order');
    }
    if (sceneId === 2) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_bilibili_history');
    }
    if (sceneId === 3) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_weixin_chat');
    }
    if (sceneId === 4) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_meituan_order');
    }
    if (sceneId === 5) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_weibo_hot_search');
    }
    if (sceneId === 6) {
      return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_ctrip_order');
    }
    return WorkflowStorage.defaultWorkflowJsonForTaskId(filesDir, 'default_alipay_bill');
  }

  private static defaultWorkflowJsonForTaskId(filesDir: string, taskId: string): string {
    for (let i = 0; i < DEFAULT_WORKFLOW_CONFIGS.length; i++) {
      if (DEFAULT_WORKFLOW_CONFIGS[i].id === taskId) {
        return WorkflowStorage.defaultWorkflowJsonForConfig(filesDir, DEFAULT_WORKFLOW_CONFIGS[i]);
      }
    }
    return WorkflowStorage.defaultAlipayWorkflow();
  }

  private static androidWorkflowFallback(taskId: string): string {
    if (taskId === 'default_alipay_bill') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看支付宝上的用户账单信息\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开支付宝\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开支付宝，点击底部“我的”图标，进入账单页面，查看当前界面账单信息\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"alipay_bill.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的支付宝账单信息（不要使用markdown格式，也不要分点，尽量按照账单出现顺序描述每一条记录的类型、对象、金额和时间）\"\n      }\n    }\n  ],\n  \"context\": {}\n}\n"; }
    if (taskId === 'default_ele_order') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看饿了么上的用户订单信息\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开饿了么\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"点击“我的”图标，点击全部全部订单，结束任务\",\n      \"arrival\": {\n        \"all\": [\n          {\n            \"region\": [0, 0, 999, 235],\n            \"same_row\": [\n              { \"text\": \"全部订单\", \"match\": \"contains\" },\n              { \"any_text\": [\"待评价\", \"待收货\", \"退款\"], \"match\": \"contains\" }\n            ],\n            \"tolerance\": 30\n          }\n        ],\n        \"ocr_fallback\": [{\"region\": [0, 0, 999, 235], \"mode\": \"color\"}]\n      },\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"ele_order.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的外卖订单信息（不要使用markdown格式，按照第一单，第二单，第三单的顺序描述，包括点了什么，花了多少钱）\"\n      }\n    }\n  ],\n  \"context\": {}\n}\n"; }
    if (taskId === 'default_bilibili_history') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看哔哩哔哩上的用户浏览记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开哔哩哔哩\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"进入个人中心，打开历史记录页面，查看浏览记录\",\n      \"arrival\": {\n        \"all\": [\n          { \"text\": \"历史记录\", \"region\": [0, 0, 999, 150], \"center_x\": [325, 675] },\n          {\n            \"region\": [0, 40, 999, 235],\n            \"same_row\": [{ \"text\": \"全部\", \"match\": \"token\" }, { \"text\": \"视频\", \"match\": \"token\" }],\n            \"tolerance\": 30\n          }\n        ],\n        \"ocr_fallback\": [{\"region\": [0, 0, 999, 235], \"mode\": \"color\"}]\n      },\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"bilibili_history.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的哔哩哔哩浏览记录（不要使用markdown格式，也不要分点，尽量按照记录出现顺序描述每个视频的标题、分区或观看进度等信息）\"\n      }\n    }\n  ]\n}\n"; }
    if (taskId === 'default_tencent_video_history') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看腾讯视频上的用户观看记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开腾讯视频\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"进入个人中心，点击观看历史按钮，查看观看记录\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"tencent_video_history.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的腾讯视频观看记录（不要使用markdown格式，也不要分点，尽量按照记录出现顺序描述每个视频的名称、观看进度或更新时间等关键信息）\"\n      }\n    }\n  ],\n  \"context\": {}\n}\n"; }
    if (taskId === 'default_weixin_chat') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"收集指定微信用户近5页的聊天记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开微信\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"搜索${context.contact_name}，进入聊天界面\",\n      \"arrival\": {\n        \"all\": [\n          { \"text\": \"${context.contact_name}\", \"region\": [210, 0, 790, 105], \"center_x\": [430, 570] }\n        ],\n        \"ocr_fallback\": [{\"region\": [210, 0, 790, 105], \"mode\": \"color\"}]\n      },\n      \"search_result\": {\n        \"text\": \"${context.contact_name}\",\n        \"sections\": [\n          \"联系人\", \"群聊\", \"最常使用\",\n          { \"header\": \"功能\", \"only_text\": \"文件传输助手\", \"label_left\": [145, 350], \"max_gap\": 100, \"highlight_green\": true }\n        ],\n        \"excluded_sections\": [\"聊天记录\", \"搜一搜\", \"搜索网络结果\", \"小程序\", \"公众号\", \"服务\"],\n        \"section_region\": [0, 75, 145, 999],\n        \"label_region\": [0, 42, 999, 923],\n        \"section_probe\": [0, 80, 365, 390],\n        \"label_probe\": [145, 76, 800, 918]\n      },\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"loop\",\n      \"times\": 5,\n      \"steps\": [\n        {\n          \"id\": 1,\n          \"type\": \"gui_action\",\n          \"action\": \"screenshot\",\n          \"file_name\": \"chat_${loop.index}.jpg\"\n        },\n        {\n          \"id\": 2,\n          \"type\": \"tool\",\n          \"tool_name\": \"vlm_qa\",\n          \"inputs\": {\n            \"mode\": \"summary\",\n            \"image\": \"${steps.1.output.image_b64}\",\n            \"question\": \"【任务】\\n记录当前微信截图中的可见聊天内容。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\n按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n检查过程不要输出。\\n\\n【输出要求】\\n直接输出上述格式的纯文本聊天记录。\\n先输出会话类型、会话名称两行，再逐条输出消息记录，保留所有字段名。\\n记录完最后一个可见消息后立即停止，不输出额外解释或markdown代码块。\",\n            \"time_context\": \"capture_only\"\n          }\n        },\n        {\n          \"id\": 3,\n          \"type\": \"if\",\n          \"condition\": {\n            \"left\": \"${loop.last}\",\n            \"operator\": \"==\",\n            \"right\": false\n          },\n          \"then_steps\": [\n            {\n              \"id\": 1,\n              \"type\": \"gui_action\",\n              \"action\": \"swipe_with_coords\",\n              \"start_x\": 540,\n              \"start_y\": 800,\n              \"end_x\": 540,\n              \"end_y\": 2100\n            },\n            {\n              \"id\": 2,\n              \"type\": \"gui_action\",\n              \"action\": \"sleep\",\n              \"seconds\": 1\n            }\n          ],\n          \"else_steps\": []\n        }\n      ],\n      \"name\": \"\",\n      \"on_error\": \"stop\"\n    }\n  ],\n  \"context\": {\n    \"contact_name\": \"\"\n  }\n}\n"; }
    if (taskId === 'default_weixin_today_chat') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"收集指定微信用户的今天聊天记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开微信\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"搜索${context.contact_name}，进入聊天界面\",\n      \"arrival\": {\n        \"all\": [\n          { \"text\": \"${context.contact_name}\", \"region\": [210, 0, 790, 105], \"center_x\": [430, 570] }\n        ],\n        \"ocr_fallback\": [{\"region\": [210, 0, 790, 105], \"mode\": \"color\"}]\n      },\n      \"search_result\": {\n        \"text\": \"${context.contact_name}\",\n        \"sections\": [\n          \"联系人\", \"群聊\", \"最常使用\",\n          { \"header\": \"功能\", \"only_text\": \"文件传输助手\", \"label_left\": [145, 350], \"max_gap\": 100, \"highlight_green\": true }\n        ],\n        \"excluded_sections\": [\"聊天记录\", \"搜一搜\", \"搜索网络结果\", \"小程序\", \"公众号\", \"服务\"],\n        \"section_region\": [0, 75, 145, 999],\n        \"label_region\": [0, 42, 999, 923],\n        \"section_probe\": [0, 80, 365, 390],\n        \"label_probe\": [145, 76, 800, 918]\n      },\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"loop\",\n      \"max_times\": 5,\n      \"break_if\": {\n        \"left\": \"${steps.2.output.structured_output.contains_today_chat}\",\n        \"operator\": \"==\",\n        \"right\": false\n      },\n      \"steps\": [\n        {\n          \"id\": 1,\n          \"type\": \"gui_action\",\n          \"action\": \"screenshot\",\n          \"file_name\": \"chat_${loop.index}.jpg\",\n          \"name\": \"\",\n          \"on_error\": \"stop\"\n        },\n        {\n          \"id\": 2,\n          \"type\": \"tool\",\n          \"tool_name\": \"vlm_qa\",\n          \"inputs\": {\n            \"mode\": \"summary\",\n            \"image\": \"${steps.1.output.image_b64}\",\n            \"question\": \"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\n            \"time_context\": \"capture_only\",\n            \"json_schema\": {\n              \"summary\": {\n                \"type\": \"string\",\n                \"description\": \"对当前截图中可见聊天内容的简要总结\"\n              },\n              \"contains_today_chat\": {\n                \"type\": \"boolean\",\n                \"description\": \"判断当前聊天内容是否为今天的聊天内容。\"\n              }\n            },\n            \"blocking\": false\n          }\n        },\n        {\n          \"id\": 3,\n          \"type\": \"if\",\n          \"condition\": {\n            \"left\": \"${steps.2.output.structured_output.contains_today_chat}\",\n            \"operator\": \"==\",\n            \"right\": true\n          },\n          \"then_steps\": [\n            {\n              \"id\": 1,\n              \"type\": \"gui_action\",\n              \"action\": \"swipe_with_coords\",\n              \"start_x\": 540,\n              \"start_y\": 800,\n              \"end_x\": 540,\n              \"end_y\": 2100\n            },\n            {\n              \"id\": 2,\n              \"type\": \"gui_action\",\n              \"action\": \"sleep\",\n              \"seconds\": 1\n            }\n          ],\n          \"else_steps\": [],\n          \"name\": \"\",\n          \"on_error\": \"stop\"\n        }\n      ],\n      \"name\": \"\",\n      \"on_error\": \"stop\"\n    }\n  ],\n  \"context\": {\n    \"contact_name\": \"\"\n  }\n}\n"; }
    if (taskId === 'default_dianping_order') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看大众点评上的用户订单记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开大众点评\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"点击“我的”图标，进入我的订单页面\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"dianping_order.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的大众点评订单记录（不要使用markdown格式，也不要分点，尽量按照订单出现顺序描述每一单的店铺、消费内容、金额和订单状态）\"\n      }\n    }\n  ],\n  \"context\": {}\n}\n"; }
    if (taskId === 'default_meituan_order') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看美团上的用户订单记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开美团\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"点击“我的”图标，进入全部订单页面，查看订单记录\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"meituan_order.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的美团订单记录（不要使用markdown格式，也不要分点，尽量按照订单出现顺序描述每一单的商家、下单内容、金额和订单状态）\"\n      }\n    }\n  ]\n}\n"; }
    if (taskId === 'default_xiaohongshu_history') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看小红书上的用户浏览记录\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开小红书\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开小红书，进入个人中心，打开浏览记录页面，查看浏览记录\",\n      \"on_error\": \"stop\",\n      \"name\": \"\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"xiaohongshu_history.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的小红书浏览记录（不要使用markdown格式，也不要分点，尽量按照记录出现顺序描述每条内容的主题、标题或账号信息）\"\n      }\n    }\n  ],\n  \"context\": {}\n}\n"; }
    if (taskId === 'default_ctrip_order') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看携程上的用户全部订单\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开携程旅行\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"点击“我的”，进入待付款界面，切换到“全部”标签，查看当前界面的订单\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"ctrip_order.jpg\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.3.output.image_b64}\",\n        \"question\": \"帮我用一段话简要总结当前页面上的携程全部订单内容（不要使用markdown格式，也不要分点，尽量按照订单出现顺序描述每一单的出行类型、目的地或酒店/车次/航班、时间、金额和订单状态）\"\n      }\n    }\n  ]\n}\n"; }
    if (taskId === 'default_weibo_hot_search') { return "{\n  \"metadata\": {\n    \"name\": \"basic-gui-task\",\n    \"description\": \"查看微博热搜中排名第一的新闻。\"\n  },\n  \"defaults\": {\n    \"device\": \"Harmony\",\n    \"use_qwen3\": true,\n    \"use_e2e\": true,\n    \"use_experience\": false,\n    \"accept_planner_changes\": false\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开微博\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"点击App底部的发现图标，再点击“更多热搜”的文字按钮。\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 3,\n      \"type\": \"gui_task\",\n      \"task_description\": \"查看第一条微博热搜，注意不是置顶的那条微博热搜，而是左侧数字是1的那条微博热搜\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 4,\n      \"type\": \"gui_action\",\n      \"action\": \"screenshot\",\n      \"file_name\": \"vlm_input.jpg\"\n    },\n    {\n      \"id\": 5,\n      \"type\": \"tool\",\n      \"tool_name\": \"vlm_qa\",\n      \"inputs\": {\n        \"mode\": \"summary\",\n        \"image\": \"${steps.4.output.image_b64}\",\n        \"question\": \"帮我总结当前界面上新闻的内容。\"\n      }\n    }\n  ]\n}\n"; }
    if (taskId === 'default_xhs_public_notes') { return "{\n  \"metadata\": {\n    \"name\": \"android-xhs-public-notes\",\n    \"description\": \"小红书 AI 采集公开笔记\"\n  },\n  \"steps\": [\n    {\n      \"id\": 1,\n      \"type\": \"gui_task\",\n      \"task_description\": \"打开小红书\",\n      \"on_error\": \"stop\"\n    },\n    {\n      \"id\": 2,\n      \"type\": \"gui_task\",\n      \"task_description\": \"搜索「${context.keyword}」的公开笔记，选择「${context.category}」分类。${context.prompt}\",\n      \"on_error\": \"stop\"\n    }\n  ],\n  \"context\": {\n    \"keyword\": \"上海城市漫步\",\n    \"category\": \"全部\",\n    \"prompt\": \"采集当前页的公开笔记摘录，然后向下翻一页，再采集这一页，最后打开预览。\"\n  }\n}\n"; }
    return '';
  }

  private static migratePublicNotesWorkflow(raw: string): string {
    try {
      const stored = WorkflowStorage.validateWorkflowJson(raw);
      const step = stored.steps[0];
      if (stored.steps.length !== 1 || String(step.id) !== '1' || step.type !== 'android_accessibility' ||
        step.action !== 'xhs_public_notes' || (step.on_error !== undefined && step.on_error !== 'stop') ||
        Object.keys(step).some((key: string): boolean =>
          ['id', 'type', 'name', 'on_error', 'action', 'text', 'target_text', 'task_description'].indexOf(key) < 0)) { return ''; }
      // The two-step public reader has no workflow defaults and always selects a category.
      // A custom legacy prompt without a category reads the current results directly.
      if (stored.defaults !== undefined || (step.target_text === undefined &&
        step.task_description?.trim() !== '采集当前页的公开笔记摘录，然后向下翻一页，再采集这一页，最后打开预览。')) { return ''; }
      const values: WorkflowJsonMap = {};
      values['keyword'] = step.text || '';
      values['category'] = step.target_text ?? '全部';
      values['prompt'] = step.task_description || '';
      const context: WorkflowJsonMap = stored.context || {};
      for (const key of Object.keys(values)) {
        const value = values[key];
        if (typeof value !== 'string' || !value.trim() || value.trim().length > (key === 'prompt' ? 300 : 40) ||
          /[\u0000-\u001f\u007f-\u009f]/.test(value.trim()) ||
          (Object.keys(context).indexOf(key) >= 0 && context[key] !== value)) { return ''; }
        context[key] = value;
      }
      const current = WorkflowStorage.validateWorkflowJson(WorkflowStorage.androidWorkflowFallback('default_xhs_public_notes'));
      if (step.name) { current.steps[1].name = step.name; }
      stored.context = context;
      stored.steps = current.steps;
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static sortedWorkflowJson(value: WorkflowJsonValue): string {
    if (Array.isArray(value)) {
      return '[' + value.map((entry: WorkflowJsonValue): string => WorkflowStorage.sortedWorkflowJson(entry)).join(',') + ']';
    }
    if (value === null || typeof value !== 'object') { return stringifyJsonCompat(value); }
    const fields = value as WorkflowJsonMap;
    return '{' + Object.keys(fields).sort().map((key: string): string =>
      stringifyJsonCompat(key) + ':' + WorkflowStorage.sortedWorkflowJson(fields[key])).join(',') + '}';
  }

  private static migrateRefreshedDefaultWorkflow(taskId: string, raw: string, factoryRaw: string): string {
    const previous = PRE_REFRESH_ANDROID_STEPS.find((entry: PriorWorkflowSteps): boolean => entry.id === taskId);
    if (!previous || !raw || !factoryRaw) { return ''; }
    try {
      const storage = new DataManagerStorage();
      const isPrevious = (steps: WorkflowStep[]): boolean =>
        previous.fingerprints.includes(storage.sha256Text(WorkflowStorage.sortedWorkflowJson(steps as Object)));
      const stored = WorkflowStorage.validateWorkflowJson(raw, false);
      if (!isPrevious(stored.steps)) {
        const template = parseJsonCompat<WorkflowStep[]>(WorkflowSwipeConfig.templateSteps(stored.steps));
        if (!isPrevious(template)) { return ''; }
        // The generated marker alone does not prove the user left the coordinates unchanged.
        const regenerated: WorkflowDefinition = { steps: template };
        if (!WorkflowSwipeConfig.prepare(regenerated) ||
          !WorkflowStorage.sameJsonValue(stored.steps as Object, regenerated.steps as Object)) { return ''; }
      }
      const factory = WorkflowStorage.validateWorkflowJson(factoryRaw, false);
      if (isPrevious(parseJsonCompat<WorkflowStep[]>(WorkflowSwipeConfig.templateSteps(factory.steps)))) { return ''; }
      stored.steps = factory.steps;
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static migrateBundledWorkflow(taskId: string, raw: string): string {
    if (taskId === 'default_bilibili_history' || taskId === 'default_ele_order' ||
      taskId === 'default_weixin_today_chat' || taskId === 'default_weixin_chat') {
      const verified = WorkflowStorage.addBundledVerificationRules(taskId, raw);
      if (verified) { return verified; }
    }
    if (taskId === 'default_weixin_today_chat' || taskId === 'default_weixin_chat') {
      return WorkflowStorage.migrateLegacyChatWorkflow(taskId, raw);
    }
    if (taskId === 'default_xhs_public_notes') {
      return WorkflowStorage.migratePublicNotesWorkflow(raw);
    }
    const route = LEGACY_COLLECTION_ROUTES.find((item: LegacyCollectionRoute): boolean => item.id === taskId);
    const weibo = taskId === 'default_weibo_hot_search';
    if (!route && !weibo) { return ''; }
    try {
      const stored = WorkflowStorage.validateWorkflowJson(raw, false);
      if (stored.steps[0]?.type !== 'android_accessibility') { return ''; }
      const original: WorkflowStep[] = route ? [
        { id: 1, type: 'android_accessibility', action: 'collection_open_app', package_name: route.packageName,
          task_description: route.instruction },
        { id: 2, type: 'android_accessibility', action: 'collection_read_pages', page_limit: route.pages, direction: 'down' },
        { id: 3, type: 'android_accessibility', action: 'collection_preview' }
      ] : [
        { id: 1, type: 'android_accessibility', action: 'weibo_open_board' },
        { id: 2, type: 'android_accessibility', action: 'weibo_select_hot' },
        { id: 3, type: 'android_accessibility', action: 'weibo_read_hot', item_limit: 0 },
        { id: 4, type: 'android_accessibility', action: 'weibo_preview' }
      ];
      if (stored.steps.length !== original.length ||
        !stored.steps.every((step: WorkflowStep, i: number): boolean => WorkflowStorage.matchesLegacyStep(step, original[i]))) {
        return '';
      }
      const current = WorkflowStorage.validateWorkflowJson(WorkflowStorage.androidWorkflowFallback(taskId));
      stored.steps = current.steps;
      if (!stored.defaults && current.defaults) { stored.defaults = current.defaults; }
      if (weibo && stored.metadata && current.metadata) {
        if (stored.metadata.name === 'android-weibo-hot-search') { stored.metadata.name = current.metadata.name; }
        if (stored.metadata.description === '读取微博热搜') { stored.metadata.description = current.metadata.description; }
      }
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static normalizeCollectionGraph(taskId: string, raw: string): string {
    const stock = DEFAULT_WORKFLOW_JSON_CACHE[taskId];
    const refreshed = WorkflowStorage.migrateRefreshedDefaultWorkflow(taskId, raw, stock || '');
    if (refreshed) { return refreshed; }
    const legacy = WorkflowStorage.migrateBundledWorkflow(taskId, raw) || raw;
    const weibo = DEFAULT_WORKFLOW_JSON_CACHE['default_weibo_hot_search'] || '';
    const xhs = DEFAULT_WORKFLOW_JSON_CACHE['default_xhs_public_notes'] || '';
    const savedEle = taskId === 'default_ele_order' && stock ? WorkflowStorage.migrateEleOrderPages(legacy, stock) : '';
    const upgraded = migrateCollectionWorkflow(savedEle || legacy, weibo, xhs);
    if (!stock || taskId === 'default_xhs_public_notes' || !upgraded.includes('"gui_task"')) { return upgraded; }
    try {
      const saved = WorkflowStorage.validateWorkflowJson(upgraded, false);
      const before = WorkflowStorage.validateWorkflowJson(legacy, false);
      if (before.steps[0]?.action === 'collection_open_app') { return upgraded; }
      const previous = WorkflowStorage.validateWorkflowJson(
        migrateCollectionWorkflow(WorkflowStorage.androidWorkflowFallback(taskId), weibo, xhs), false);
      const steps = parseJsonCompat<WorkflowStep[]>(WorkflowSwipeConfig.templateSteps(saved.steps));
      const oldSteps = parseJsonCompat<WorkflowStep[]>(WorkflowSwipeConfig.templateSteps(previous.steps));
      const loop = steps.find((step: WorkflowStep): boolean => step.type === 'loop');
      const oldLoop = oldSteps.find((step: WorkflowStep): boolean => step.type === 'loop');
      const pageCount = taskId === 'default_weixin_chat' ? loop?.times : undefined;
      if (loop && oldLoop && typeof pageCount === 'number' && Number.isInteger(pageCount) && pageCount > 0) {
        loop.times = oldLoop.times;
      }
      if (WorkflowStorage.sameJsonValue(steps as Object, oldSteps as Object)) {
        const beforeLoop = before.steps.find((step: WorkflowStep): boolean => step.type === 'loop');
        if (taskId.startsWith('default_weixin_') &&
          WorkflowSwipeConfig.hasEditedChatSwipe(beforeLoop?.steps?.[2]?.then_steps?.[0])) { return upgraded; }
        saved.steps = WorkflowStorage.validateWorkflowJson(stock, false).steps;
        const newLoop = saved.steps.find((step: WorkflowStep): boolean => step.type === 'loop');
        if (newLoop && typeof pageCount === 'number' && Number.isInteger(pageCount) && pageCount > 0) {
          newLoop.times = pageCount;
        }
        return stringifyJsonCompat(saved as Object, 2);
      }
    } catch (error) { }
    return upgraded;
  }

  private static migrateEleOrderPages(raw: string, stock: string): string {
    try {
      const saved = WorkflowStorage.validateWorkflowJson(raw, false);
      const open = saved.steps[0];
      const read = saved.steps[1];
      const save = saved.steps[2];
      if (saved.steps.length !== 3 || open?.id !== 1 || read?.id !== 2 || save?.id !== 3 || open.package_name !== 'me.ele' ||
        open.action !== 'collection_open_app' || open.task_description !== '请打开「我的 → 全部」。' || open.route?.length ||
        open.ready_text || read.action !== 'collection_read_pages' || read.task_description || read.collection_fields ||
        (read.direction && read.direction !== 'down') || save.action !== 'collection_preview') { return ''; }
      const steps = WorkflowStorage.validateWorkflowJson(stock, false).steps;
      const loop = steps.find((step: WorkflowStep): boolean => step.type === 'loop');
      const pagedRead = steps.find((step: WorkflowStep): boolean => step.action === 'collection_read_pages');
      if (loop) {
        loop.max_times = read.page_limit ?? loop.max_times;
      } else if (pagedRead) {
        pagedRead.page_limit = read.page_limit ?? pagedRead.page_limit;
      } else {
        return '';
      }
      steps[0].name = open.name ?? steps[0].name;
      steps[0].on_error = open.on_error ?? steps[0].on_error;
      steps[steps.length - 1].name = save.name ?? steps[steps.length - 1].name;
      steps[steps.length - 1].on_error = save.on_error ?? steps[steps.length - 1].on_error;
      saved.steps = steps;
      return stringifyJsonCompat(saved as Object, 2);
    } catch (error) { return ''; }
  }

  private static addBundledVerificationRules(taskId: string, raw: string): string {
    try {
      const stored = WorkflowStorage.validateWorkflowJson(raw, false);
      const factory = WorkflowStorage.validateWorkflowJson(
        DEFAULT_WORKFLOW_JSON_CACHE[taskId] || WorkflowStorage.androidWorkflowFallback(taskId));
      const target = stored.steps[1];
      const stock = factory.steps[1];
      if (target?.type !== 'gui_task' || stock?.type !== 'gui_task') { return ''; }
      const arrival = WorkflowStorage.bundledVerificationRule(target.arrival, stock.arrival);
      const search = WorkflowStorage.bundledVerificationRule(target.search_result, stock.search_result);
      if (arrival === undefined && search === undefined) { return ''; }
      // Compare the graph without generated swipe coordinates and the two additive fields.
      const shape = parseJsonCompat<WorkflowStep[]>(WorkflowSwipeConfig.templateSteps(stored.steps));
      shape[1].arrival = undefined;
      shape[1].search_result = undefined;
      stock.arrival = undefined;
      stock.search_result = undefined;
      if (!WorkflowStorage.sameJsonValue(shape as Object, factory.steps as Object)) { return ''; }
      if (arrival !== undefined) { target.arrival = arrival; }
      if (search !== undefined) { target.search_result = search; }
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static bundledVerificationRule(saved?: Object, stock?: Object): Object | undefined {
    if (saved === undefined) { return stock; }
    if (saved === null || stock === undefined || stock === null || Array.isArray(saved) ||
      Array.isArray(stock) || typeof saved !== 'object' || typeof stock !== 'object') { return undefined; }
    const savedFields = saved as WorkflowJsonMap;
    const stockFields = stock as WorkflowJsonMap;
    if (savedFields['ocr_fallback'] !== undefined || stockFields['ocr_fallback'] === undefined) { return undefined; }
    const oldStock: WorkflowJsonMap = {};
    for (const key of Object.keys(stockFields)) {
      if (key !== 'ocr_fallback') { oldStock[key] = stockFields[key]; }
    }
    return WorkflowStorage.sameJsonValue(savedFields as Object, oldStock as Object) ? stock : undefined;
  }

  private static matchesLegacyStep(step: WorkflowStep, expected: WorkflowStep): boolean {
    const fields = step as Object as WorkflowJsonMap;
    const old = expected as Object as WorkflowJsonMap;
    // The graph editor can materialize these defaults even when only the contact or title was edited.
    return Object.keys(fields).every((key: string): boolean => (key === 'name' && fields[key] === '') ||
      (key === 'on_error' && fields[key] === 'stop') || fields[key] === old[key]) &&
      Object.keys(old).every((key: string): boolean => fields[key] === old[key]);
  }

  private static legacyChatSteps(taskId: string): string {
    if (taskId === 'default_weixin_chat') { return "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"请打开指定联系人的聊天，定位到最新消息。\"},{\"id\":2,\"type\":\"android_accessibility\",\"action\":\"collection_read_pages\",\"page_limit\":3,\"direction\":\"up\"},{\"id\":3,\"type\":\"android_accessibility\",\"action\":\"collection_preview\"}]"; }
    if (taskId === 'default_weixin_today_chat') { return "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"请定位到指定联系人今天的消息，只读取一页。保存前请核对预览中的日期。\"},{\"id\":2,\"type\":\"android_accessibility\",\"action\":\"collection_read_pages\",\"page_limit\":1,\"direction\":\"down\"},{\"id\":3,\"type\":\"android_accessibility\",\"action\":\"collection_preview\"}]"; }
    return '';
  }

  private static previousChatPageLimitSteps(taskId: string): string {
    if (taskId === 'default_weixin_chat') { return "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"times\":3,\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\n按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n检查过程不要输出。\\n\\n【输出要求】\\n直接输出上述格式的纯文本聊天记录。\\n先输出会话类型、会话名称两行，再逐条输出消息记录，保留所有字段名。\\n记录完最后一个可见消息后立即停止，不输出额外解释或markdown代码块。\",\"time_context\":\"capture_only\"}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}\",\"operator\":\"==\",\"right\":false},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe\",\"direction\":\"down\"},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[]}],\"name\":\"\",\"on_error\":\"stop\"}]"; }
    if (taskId === 'default_weixin_today_chat') { return "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"max_times\":100,\"break_if\":{\"left\":\"${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":false},\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\"time_context\":\"capture_only\",\"json_schema\":{\"summary\":{\"type\":\"string\",\"description\":\"对当前截图中可见聊天内容的简要总结\"},\"contains_today_chat\":{\"type\":\"boolean\",\"description\":\"判断当前聊天内容是否为今天的聊天内容。\"},\"continue_history\":{\"type\":\"boolean\"}},\"blocking\":false}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":true},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe\",\"direction\":\"down\"},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[],\"name\":\"\",\"on_error\":\"stop\"}],\"name\":\"\",\"on_error\":\"stop\"}]"; }
    return '';
  }

  private static migrateLegacyChatWorkflow(taskId: string, raw: string): string {
    let original = WorkflowStorage.legacyChatSteps(taskId);
    if (original.length === 0) { return ''; }
    try {
      let stored = WorkflowStorage.validateWorkflowJson(raw, false);
      const today = taskId === 'default_weixin_today_chat';
      if (WorkflowSwipeConfig.hasEditedChatSwipe(stored.steps[1]?.steps?.[2]?.then_steps?.[0])) {
        return '';
      }
      WorkflowSwipeConfig.clearSavedValues(stored.steps);
      let steps = stringifyJsonCompat(stored.steps as Object);
      let current = WorkflowStorage.validateWorkflowJson(WorkflowStorage.androidWorkflowFallback(taskId));
      let currentSteps = stringifyJsonCompat(current.steps as Object);
      if (steps === currentSteps || stored.steps.length === 0) { return ''; }
      // The graphical editor makes these two default values explicit when saving a contact.
      let open = stored.steps[0];
      if (open.name === undefined) { open.name = ''; }
      if (open.on_error === undefined) { open.on_error = 'stop'; }
      // The recent-chat loop has a fixed count on both platforms. Preserve an explicitly chosen count.
      const editorStepsBeforeCount = stringifyJsonCompat(stored.steps as Object);
      const recentLoop = !today && open.type === 'android_accessibility' && stored.steps[1]?.type === 'loop' ?
        stored.steps[1] : undefined;
      const savedTimes = recentLoop?.times;
      if (recentLoop && typeof savedTimes === 'number' && Number.isInteger(savedTimes) && savedTimes > 0) {
        recentLoop.times = 3; // historical baseline used by previousChatPageLimitSteps
      }
      let editorSteps = stringifyJsonCompat(stored.steps as Object);
      const previousAndroid = taskId === 'default_weixin_today_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"max_times\":5,\"break_if\":{\"left\":\"${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":false},\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\"time_context\":\"capture_only\",\"json_schema\":{\"summary\":{\"type\":\"string\",\"description\":\"对当前截图中可见聊天内容的简要总结\"},\"contains_today_chat\":{\"type\":\"boolean\",\"description\":\"判断当前聊天内容是否为今天的聊天内容。\"},\"continue_history\":{\"type\":\"boolean\"}},\"blocking\":false}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}:${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":\"false:true\"},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe\",\"direction\":\"down\"},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[],\"name\":\"\",\"on_error\":\"stop\"}],\"name\":\"\",\"on_error\":\"stop\"}]" : '';
      const previousTrial = taskId === 'default_weixin_today_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"max_times\":5,\"break_if\":{\"left\":\"${steps.2.output.structured_output.contains_today_chat}\",\"operator\":\"==\",\"right\":false},\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\"time_context\":\"capture_only\",\"json_schema\":{\"summary\":{\"type\":\"string\",\"description\":\"对当前截图中可见聊天内容的简要总结\"},\"contains_today_chat\":{\"type\":\"boolean\",\"description\":\"判断当前聊天内容是否为今天的聊天内容。\"}},\"blocking\":false}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}:${steps.2.output.structured_output.contains_today_chat}\",\"operator\":\"==\",\"right\":\"false:true\"},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe\",\"direction\":\"down\"},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[],\"name\":\"\",\"on_error\":\"stop\"}],\"name\":\"\",\"on_error\":\"stop\"}]" : '';
      // The last shipped Android graph removed continue_history from the model's response schema.
      const lastAndroidToday = today && editorSteps === previousAndroid.replace(',"continue_history":{"type":"boolean"}', '');
      const knownAndroid = editorSteps === WorkflowStorage.previousChatPageLimitSteps(taskId) ||
        editorSteps === previousAndroid || editorSteps === previousTrial || lastAndroidToday;
      let fixedSwipe = taskId === 'default_weixin_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"times\":3,\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\n按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n检查过程不要输出。\\n\\n【输出要求】\\n直接输出上述格式的纯文本聊天记录。\\n先输出会话类型、会话名称两行，再逐条输出消息记录，保留所有字段名。\\n记录完最后一个可见消息后立即停止，不输出额外解释或markdown代码块。\",\"time_context\":\"capture_only\"}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}\",\"operator\":\"==\",\"right\":false},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe_with_coords\",\"start_x\":540,\"start_y\":800,\"end_x\":540,\"end_y\":2100},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[]}],\"name\":\"\",\"on_error\":\"stop\"}]" :
        "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"max_times\":100,\"break_if\":{\"left\":\"${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":false},\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\"time_context\":\"capture_only\",\"json_schema\":{\"summary\":{\"type\":\"string\",\"description\":\"对当前截图中可见聊天内容的简要总结\"},\"contains_today_chat\":{\"type\":\"boolean\",\"description\":\"判断当前聊天内容是否为今天的聊天内容。\"},\"continue_history\":{\"type\":\"boolean\"}},\"blocking\":false}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${steps.2.output.structured_output.continue_history}\",\"operator\":\"==\",\"right\":true},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe_with_coords\",\"start_x\":540,\"start_y\":800,\"end_x\":540,\"end_y\":2100},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[],\"name\":\"\",\"on_error\":\"stop\"}],\"name\":\"\",\"on_error\":\"stop\"}]";
      let priorRecent = taskId === 'default_weixin_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"times\":5,\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\n按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n检查过程不要输出。\\n\\n【输出要求】\\n直接输出上述格式的纯文本聊天记录。\\n先输出会话类型、会话名称两行，再逐条输出消息记录，保留所有字段名。\\n记录完最后一个可见消息后立即停止，不输出额外解释或markdown代码块。\",\"time_context\":\"capture_only\"}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}\",\"operator\":\"==\",\"right\":false},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe_with_coords\",\"start_x\":540,\"start_y\":800,\"end_x\":540,\"end_y\":2100},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[]}],\"name\":\"\",\"on_error\":\"stop\"}]" : '';
      let blockingRecent = taskId === 'default_weixin_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"times\":3,\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\n按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n检查过程不要输出。\\n\\n【输出要求】\\n直接输出上述格式的纯文本聊天记录。\\n先输出会话类型、会话名称两行，再逐条输出消息记录，保留所有字段名。\\n记录完最后一个可见消息后立即停止，不输出额外解释或markdown代码块。\",\"time_context\":\"capture_only\",\"blocking\":true,\"json_schema\":{\"summary\":{\"type\":\"string\"}}}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${loop.last}\",\"operator\":\"==\",\"right\":false},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe_with_coords\",\"start_x\":540,\"start_y\":800,\"end_x\":540,\"end_y\":2100},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[]}],\"name\":\"\",\"on_error\":\"stop\"}]" : '';
      let priorToday = taskId === 'default_weixin_today_chat' ? "[{\"id\":1,\"type\":\"android_accessibility\",\"action\":\"collection_open_app\",\"package_name\":\"com.tencent.mm\",\"task_description\":\"打开指定联系人的聊天，逐页核对截图中的消息。\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":3,\"type\":\"loop\",\"max_times\":5,\"break_if\":{\"left\":\"${steps.2.output.structured_output.contains_today_chat}\",\"operator\":\"==\",\"right\":false},\"steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"screenshot\",\"file_name\":\"chat_${loop.index}.jpg\",\"name\":\"\",\"on_error\":\"stop\"},{\"id\":2,\"type\":\"tool\",\"tool_name\":\"vlm_qa\",\"inputs\":{\"mode\":\"summary\",\"image\":\"${steps.1.output.image_b64}\",\"question\":\"【任务】\\n记录当前微信截图中的可见聊天内容，并判断当前页是否符合今天聊天的采集条件。这是第${loop.index}次截图。任务的聊天对象或者群聊名是${context.contact_name}，仅在顶部名称不可见时参考。\\n\\n【聊天内容记录】\\nsummary按以下格式填写。会话类型、会话名称各写一行；之后每个消息气泡写一条记录，每条都保留“位置、发送人、聊天对象、时间原文、原文”五个字段名和“｜”分隔符。带斜杠的内容只选一个。\\n“按下方私聊或群聊规则填写”为填写说明，实际输出时替换为规则确定的人名、“我”或群名。\\n\\n会话类型：私聊/群聊/无法确定\\n会话名称：顶部联系人名或群名；无法辨认时写“当前会话”\\n- 位置：左侧/右侧｜发送人：按下方私聊或群聊规则填写｜聊天对象：按下方私聊或群聊规则填写｜时间原文：截图聊天时间分隔符｜原文：完整消息\\n\\n记录规则：\\n1. 从上到下记录，每个可见消息气泡对应一条记录。一个气泡中的多段文字合在同一条中。可见文字完整照录，截断处保留可见部分和省略号，看不清处写[无法识别]。图片、视频和分享卡片保留可见文字，无文字时标记[图片]或[视频]。\\n2. 逐个气泡独立判断位置、发送人和聊天对象。引用、转发中的原作者和气泡文字不改变当前气泡的发送人。\\n3. 私聊：左侧聊天头像旁没有成员昵称，聊天界面顶部的人名就是私聊对象的人名。左侧气泡的发送人填写私聊对象的人名，聊天对象填写“我”；右侧气泡的发送人填写“我”，聊天对象填写私聊对象的人名。填写截图中显示的人名，不直接填写“私聊对象”。\\n4. 群聊：顶部群名末尾的“(数字)”或“（数字）”通常表示群人数。左侧气泡的发送人填写对应头像旁的成员昵称，右侧气泡的发送人填写“我”。聊天对象根据截图中的@、称呼、回复关系和上下文判断，可能是“我”或其他群成员；涉及其他成员时填写截图中可确认的人名，多人同时被明确指向时都保留。无法确定具体接收人时填写群名，不猜测姓名。\\n5. 从截图顶部向下读取时，时间原文初始为“未显示”。遇到微信居中时间分隔标签后，将其完整照录为后续消息的时间原文，直到遇到下一个标签。已经记录的上方消息不使用新出现的下方标签。完整保留“上午/下午”等文字。时间标签本身不生成消息记录，聊天气泡中的时间表达保留在原文中。\\n\\n【今日聊天判断】\\n只检查整张截图中微信自动显示的居中时间分隔标签。聊天气泡中的内容、会话名称、成员昵称、状态栏和提示词中的日期均不参与判断。\\n\\n按顺序判断：\\n1. 任意一个时间分隔标签出现“昨天”“前天”“上周”、星期几或具体年月日，contains_today_chat返回false。同页同时出现“上午/下午＋时间”也返回false。\\n2. 没有上述日期标记，只显示“上午/下午＋时间”，返回true。\\n3. 没有显示具体日期，也返回true。\\n\\n【输出前检查】\\n确认每条记录保留了五个字段名，右侧发送人为“我”，时间取自消息上方的时间标签。\\n确认contains_today_chat遵循整页时间标签的判断结果。聊天气泡里面出现“昨天”“下周”“上个月”等时间词，不影响contains_today_chat。\\n检查过程不要输出。\\n\\n【输出要求】\\n只返回一个合法的JSON对象，顶层包含两个字段，顺序为summary、contains_today_chat。\\nsummary是字符串，填写上述格式的完整聊天记录。\\ncontains_today_chat是与summary并列的独立布尔字段，填写true或false。\\n\\n输出结构示例：\\n{\\\"summary\\\":\\\"聊天记录文本\\\",\\\"contains_today_chat\\\":true}\\n\\n示例中的“聊天记录文本”和true都需要替换为本次截图的实际结果。\\nsummary字符串内的换行写成\\\\n，内容中的英文双引号写成\\\\\\\"。\\n聊天记录写完后，用英文双引号结束summary字符串，再写逗号和\\\"contains_today_chat\\\"字段。contains_today_chat位于summary字符串外。\\n两个字段各输出一次，JSON对象结束后立即停止，不输出markdown代码块或额外解释。\\n\\n以下JSON Schema仅说明字段类型，不作为结果输出：\",\"time_context\":\"capture_only\",\"json_schema\":{\"summary\":{\"type\":\"string\",\"description\":\"对当前截图中可见聊天内容的简要总结\"},\"contains_today_chat\":{\"type\":\"boolean\",\"description\":\"判断当前聊天内容是否为今天的聊天内容。\"}},\"blocking\":false}},{\"id\":3,\"type\":\"if\",\"condition\":{\"left\":\"${steps.2.output.structured_output.contains_today_chat}\",\"operator\":\"==\",\"right\":true},\"then_steps\":[{\"id\":1,\"type\":\"gui_action\",\"action\":\"swipe_with_coords\",\"start_x\":540,\"start_y\":800,\"end_x\":540,\"end_y\":2100},{\"id\":2,\"type\":\"gui_action\",\"action\":\"sleep\",\"seconds\":1}],\"else_steps\":[],\"name\":\"\",\"on_error\":\"stop\"}],\"name\":\"\",\"on_error\":\"stop\"}]" : '';
      const older = [fixedSwipe, priorRecent, blockingRecent, priorToday];
      if (!knownAndroid && steps !== original && !older.includes(editorSteps) && !older.includes(editorStepsBeforeCount)) {
        // Contact-only edits in the pre-Android upstream defaults have these exact step digests.
        let digest = taskId === 'default_weixin_chat' ? '3b9f1dfb8052fedc6051e09e3bb6586561e97c01f402c7234b257dde1b0eabe3' : '7f160813b6c9e58c3b0afb759f3094b24a83b4de042b131423156e68d496c3d5';
        if (new DataManagerStorage().sha256Text(steps) !== digest) { return ''; }
      }
      stored.steps = current.steps;
      const currentLoop = stored.steps.find((step: WorkflowStep): boolean => step.type === 'loop');
      if (!today && currentLoop && typeof savedTimes === 'number' && Number.isInteger(savedTimes) && savedTimes > 0) {
        currentLoop.times = savedTimes;
      }
      if (stored.metadata?.description === '收集指定微信用户近3页的聊天记录') {
        stored.metadata.description = current.metadata?.description;
      }
      return stringifyJsonCompat(stored as Object, 2);
    } catch (error) { return ''; }
  }

  private static prepareSwipeJson(raw: string, workflow: WorkflowDefinition): string {
    return WorkflowSwipeConfig.prepare(workflow) ? stringifyJsonCompat(workflow as Object, 2) : raw;
  }

  private static defaultWithSavedSwipes(template: string, saved: string): string {
    if (!saved.includes('"swipe_basis"') || !template.includes('"swipe"')) { return template; }
    try {
      let workflow = WorkflowStorage.validateWorkflowJson(saved);
      WorkflowSwipeConfig.clearSavedValues(workflow.steps);
      if (stringifyJsonCompat(workflow as Object) === stringifyJsonCompat(WorkflowStorage.validateWorkflowJson(template) as Object)) {
        return saved;
      }
    } catch (error) { }
    return template;
  }

  private static defaultWorkflowJsonForConfig(filesDir: string, config: DefaultWorkflowConfig): string {
    let cached = DEFAULT_WORKFLOW_JSON_CACHE[config.id];
    if (cached && cached.length > 0) {
      return cached;
    }
    let androidDefault = WorkflowStorage.androidWorkflowFallback(config.id);
    if (androidDefault.length > 0) { return androidDefault; }
    if (filesDir.length > 0) {
      try {
        let path = WorkflowStorage.configPath(filesDir, config.fileName);
        if (WorkflowStorage.fileExists(path)) {
          return WorkflowStorage.readText(path);
        }
      } catch (e) {
      }
    }
    return WorkflowStorage.legacyDefaultWorkflowForTaskId(config.id);
  }

  private static legacyDefaultWorkflowForTaskId(taskId: string): string {
    if (taskId === 'default_ele_order') {
      return WorkflowStorage.defaultEleWorkflow();
    }
    if (taskId === 'default_bilibili_history') {
      return WorkflowStorage.defaultBilibiliWorkflow();
    }
    if (taskId === 'default_tencent_video_history') {
      return WorkflowStorage.defaultTencentVideoWorkflow();
    }
    if (taskId === 'default_weixin_chat') {
      return WorkflowStorage.defaultWeixinWorkflow();
    }
    if (taskId === 'default_weixin_today_chat') {
      return WorkflowStorage.defaultWeixinTodayWorkflow();
    }
    if (taskId === 'default_dianping_order') {
      return WorkflowStorage.defaultDianpingWorkflow();
    }
    if (taskId === 'default_meituan_order') {
      return WorkflowStorage.defaultMeituanWorkflow();
    }
    if (taskId === 'default_weibo_hot_search') {
      return WorkflowStorage.defaultWeiboWorkflow();
    }
    if (taskId === 'default_xiaohongshu_history') {
      return WorkflowStorage.defaultXiaohongshuWorkflow();
    }
    if (taskId === 'default_ctrip_order') {
      return WorkflowStorage.defaultCtripWorkflow();
    }
    return WorkflowStorage.defaultAlipayWorkflow();
  }

  static defaultAlipayWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_alipay_bill'); }

  static defaultCtripWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_ctrip_order'); }

  static defaultBilibiliWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_bilibili_history'); }

  static defaultDianpingWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_dianping_order'); }

  static defaultEleWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_ele_order'); }

  static defaultMeituanWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_meituan_order'); }

  static defaultTencentVideoWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_tencent_video_history'); }

  static defaultWeiboWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_weibo_hot_search'); }

  static defaultWeixinWorkflow(): string {
    return DEFAULT_WORKFLOW_JSON_CACHE['default_weixin_chat'] || WorkflowStorage.androidWorkflowFallback('default_weixin_chat');
  }

  static defaultWeixinTodayWorkflow(): string {
    return DEFAULT_WORKFLOW_JSON_CACHE['default_weixin_today_chat'] || WorkflowStorage.androidWorkflowFallback('default_weixin_today_chat');
  }

  static defaultXiaohongshuWorkflow(): string { return WorkflowStorage.androidWorkflowFallback('default_xiaohongshu_history'); }

  static listConfigFiles(filesDir: string): WorkflowManagedFile[] {
    WorkflowStorage.ensureWorkspace(filesDir);
    return WorkflowStorage.sortManagedFilesForDisplay(WorkflowStorage.listManagedFiles(WorkflowStorage.configDir(filesDir), ''));
  }

  static listDailyLogFiles(filesDir: string): WorkflowManagedFile[] {
    WorkflowStorage.ensureWorkspace(filesDir);
    return WorkflowStorage.sortManagedFilesForDisplay(WorkflowStorage.listManagedFiles(WorkflowStorage.dailyLogDir(filesDir), ''));
  }

  static listRunFiles(filesDir: string): WorkflowManagedFile[] {
    WorkflowStorage.ensureWorkspace(filesDir);
    return WorkflowStorage.sortManagedFilesForDisplay(WorkflowStorage.listManagedFiles(WorkflowStorage.runsDir(filesDir), '')
      .filter((file: WorkflowManagedFile): boolean => WorkflowStorage.isRunSummaryFile(file)));
  }

  static sortManagedFilesForDisplay(files: WorkflowManagedFile[]): WorkflowManagedFile[] {
    let sorted: WorkflowManagedFile[] = files.slice();
    sorted.sort((left: WorkflowManagedFile, right: WorkflowManagedFile) => {
      if (left.modifiedTime !== right.modifiedTime) {
        return right.modifiedTime - left.modifiedTime;
      }
      if (left.name === right.name) {
        return 0;
      }
      return left.name > right.name ? 1 : -1;
    });
    return sorted;
  }

  private static listManagedFiles(path: string, relativeName: string): WorkflowManagedFile[] {
    try {
      let children = fs.listFileSync(path);
      let all: WorkflowManagedFile[] = [];
      for (let i = 0; i < children.length; i++) {
        let childName = relativeName.length > 0 ? relativeName + '/' + children[i] : children[i];
        all = all.concat(WorkflowStorage.listManagedFiles(path + '/' + children[i], childName));
      }
      return all;
    } catch (e) {
      try {
        if (fs.accessSync(path)) {
          let stat = fs.statSync(path);
          let fileItem: WorkflowManagedFile = {
            name: relativeName.length > 0 ? relativeName : path,
            path: path,
            size: stat.size,
            modifiedTime: stat.mtime
          };
          return [fileItem];
        }
      } catch (err) {
      }
    }
    return [];
  }

  private static isRunSummaryFile(file: WorkflowManagedFile): boolean {
    return file.name.endsWith('/run_summary.json') || file.name === 'run_summary.json';
  }

  static countFiles(path: string): number {
    try {
      let children = fs.listFileSync(path);
      let total = 0;
      for (let i = 0; i < children.length; i++) {
        total += WorkflowStorage.countFiles(path + '/' + children[i]);
      }
      return total;
    } catch (e) {
      try {
        if (fs.accessSync(path)) {
          return 1;
        }
      } catch (err) {
      }
      return 0;
    }
  }

  static calcPathSize(path: string): number {
    try {
      let children = fs.listFileSync(path);
      let sum = 0;
      for (let i = 0; i < children.length; i++) {
        sum += WorkflowStorage.calcPathSize(path + '/' + children[i]);
      }
      return sum;
    } catch (e) {
      try {
        return fs.statSync(path).size;
      } catch (err) {
      }
      return 0;
    }
  }

  static getStats(filesDir: string): WorkflowFileStats {
    WorkflowStorage.ensureWorkspace(filesDir);
    return {
      configCount: WorkflowStorage.countFiles(WorkflowStorage.configDir(filesDir)),
      dailyLogCount: WorkflowStorage.countFiles(WorkflowStorage.dailyLogDir(filesDir)),
      runCount: WorkflowStorage.listRunFiles(filesDir).length,
      totalBytes: WorkflowStorage.calcPathSize(WorkflowStorage.rootDir(filesDir))
    };
  }

  static deletePathRecursively(path: string): number {
    try {
      let children = fs.listFileSync(path);
      let deleted = 0;
      for (let i = 0; i < children.length; i++) {
        deleted += WorkflowStorage.deletePathRecursively(path + '/' + children[i]);
      }
      fs.rmdirSync(path);
      return deleted + 1;
    } catch (e) {
      try {
        fs.unlinkSync(path);
        return 1;
      } catch (err) {
      }
      return 0;
    }
  }

  static deleteManagedFile(file: WorkflowManagedFile): number {
    return WorkflowStorage.deletePathRecursively(file.path);
  }

  static deleteManagedFiles(files: WorkflowManagedFile[]): number {
    let deleted = 0;
    for (let i = 0; i < files.length; i++) {
      deleted += WorkflowStorage.deleteManagedFile(files[i]);
    }
    return deleted;
  }

  static managedFileDeleteTarget(filesDir: string, category: string, file: WorkflowManagedFile): string {
    if (category === 'run') {
      return WorkflowStorage.runManagedFileDeleteTarget(filesDir, file);
    }
    return file.path;
  }

  static deleteManagedFileForCategory(filesDir: string, category: string, file: WorkflowManagedFile): number {
    if (category === 'config') {
      return WorkflowStorage.deleteConfigManagedFile(filesDir, file);
    }
    let deleteTarget = WorkflowStorage.managedFileDeleteTarget(filesDir, category, file);
    let deleted = WorkflowStorage.deletePathRecursively(deleteTarget);
    if (category === 'daily') {
      deleted += WorkflowStorage.deleteEmptyParentDirectory(WorkflowStorage.dailyLogDir(filesDir), file.path);
    }
    return deleted;
  }

  static deleteManagedFilesForCategory(filesDir: string, category: string, files: WorkflowManagedFile[]): number {
    let deleted = 0;
    for (let i = 0; i < files.length; i++) {
      deleted += WorkflowStorage.deleteManagedFileForCategory(filesDir, category, files[i]);
    }
    return deleted;
  }

  private static runManagedFileDeleteTarget(filesDir: string, file: WorkflowManagedFile): string {
    let runsRoot = WorkflowStorage.normalizePath(WorkflowStorage.runsDir(filesDir));
    let filePath = WorkflowStorage.normalizePath(file.path);
    let parent = WorkflowStorage.parentPath(filePath);
    if (WorkflowStorage.isRunSummaryFile(file) && WorkflowStorage.isNestedPath(parent, runsRoot)) {
      return parent;
    }
    return file.path;
  }

  private static deleteEmptyParentDirectory(categoryRoot: string, filePath: string): number {
    let root = WorkflowStorage.normalizePath(categoryRoot);
    let parent = WorkflowStorage.parentPath(WorkflowStorage.normalizePath(filePath));
    if (!WorkflowStorage.isNestedPath(parent, root)) {
      return 0;
    }
    try {
      let children = fs.listFileSync(parent);
      if (children.length === 0) {
        fs.rmdirSync(parent);
        return 1;
      }
    } catch (e) {
    }
    return 0;
  }

  private static normalizePath(path: string): string {
    let normalized = path.replace(/\\/g, '/');
    while (normalized.endsWith('/') && normalized.length > 1) {
      normalized = normalized.substring(0, normalized.length - 1);
    }
    return normalized;
  }

  private static parentPath(path: string): string {
    let normalized = WorkflowStorage.normalizePath(path);
    let index = normalized.lastIndexOf('/');
    if (index <= 0) {
      return '';
    }
    return normalized.substring(0, index);
  }

  private static isNestedPath(path: string, root: string): boolean {
    let normalizedPath = WorkflowStorage.normalizePath(path);
    let normalizedRoot = WorkflowStorage.normalizePath(root);
    return normalizedPath.length > normalizedRoot.length && normalizedPath.startsWith(normalizedRoot + '/');
  }

  private static taskMatchesConfigFile(filesDir: string, task: WorkflowTask, file: WorkflowManagedFile): boolean {
    return task.configFileName === file.name || WorkflowStorage.configPath(filesDir, task.configFileName) === file.path;
  }

  static deleteConfigManagedFile(filesDir: string, file: WorkflowManagedFile): number {
    let tasks = WorkflowStorage.loadTasks(filesDir);
    for (let i = 0; i < tasks.length; i++) {
      if (WorkflowStorage.taskMatchesConfigFile(filesDir, tasks[i], file)) {
        WorkflowStorage.deleteTask(filesDir, tasks[i].id);
        return 1;
      }
    }
    return WorkflowStorage.deleteManagedFile(file);
  }

  static deleteConfigManagedFiles(filesDir: string, files: WorkflowManagedFile[]): number {
    let deleted = 0;
    for (let i = 0; i < files.length; i++) {
      deleted += WorkflowStorage.deleteConfigManagedFile(filesDir, files[i]);
    }
    return deleted;
  }

  static deleteConfigs(filesDir: string): number {
    let deleted = WorkflowStorage.deletePathRecursively(WorkflowStorage.configDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.configDir(filesDir));
    WorkflowStorage.clearDeletedDefaultTaskSet(filesDir);
    let tasks = WorkflowStorage.createDefaultTasks(filesDir);
    WorkflowStorage.saveTasks(filesDir, tasks);
    return deleted;
  }

  static deleteDailyLogs(filesDir: string): number {
    let deleted = WorkflowStorage.deletePathRecursively(WorkflowStorage.dailyLogDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.dailyLogDir(filesDir));
    return deleted;
  }

  static deleteRunFiles(filesDir: string): number {
    let deleted = WorkflowStorage.deletePathRecursively(WorkflowStorage.runsDir(filesDir));
    WorkflowStorage.ensureDirectory(WorkflowStorage.runsDir(filesDir));
    return deleted;
  }

  static formatSize(bytes: number): string {
    if (bytes < 1024) {
      return bytes + 'B';
    }
    if (bytes < 1048576) {
      return (bytes / 1024).toFixed(1) + 'KB';
    }
    if (bytes < 1073741824) {
      return (bytes / 1048576).toFixed(1) + 'MB';
    }
    return (bytes / 1073741824).toFixed(2) + 'GB';
  }
}
