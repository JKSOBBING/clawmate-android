import { JSON as ArkJSON } from '@kit.ArkTS';
import { UIContext } from '@kit.ArkUI';
import { CODEX_DELEGATION_DEFAULT_KEY } from '../../platform/SettingsKeys';
import { SettingsStore } from '../../platform/SettingsStore';
import { confirmCodexDelegation } from './CodexDelegationDialog';
import { CodexCredentialStore } from './CodexCredentialStore';
import { CodexClient } from './CodexClient';
import { CodexChatTarget, CodexDelegationSettings } from './CodexChatTypes';
import { CodexEnvelope, CodexModel, CodexSavedConnection, CodexWorkspace } from './CodexTypes';
import { CodexSelectionOption, showCodexSelectionDialog } from './CodexSelectionDialog';

const SECRETARY_COMPUTER = 'secretaryCodexComputer';
const SECRETARY_WORKSPACE = 'secretaryCodexWorkspace';

interface DefaultTarget extends CodexChatTarget {
  computerName: string;
  workspaceName: string;
  settings: CodexDelegationSettings;
}

export interface VerifiedCodexTarget {
  origin: string;
  label: string;
}

function readDefaultTarget(raw: string = AppStorage.get<string>(CODEX_DELEGATION_DEFAULT_KEY) || ''): DefaultTarget | null {
  if (!raw) { return null; }
  try {
    const target = ArkJSON.parse(raw) as DefaultTarget;
    if (typeof target?.connectionId === 'string' && target.connectionId &&
      typeof target.workspaceId === 'string' && target.workspaceId &&
      typeof target.computerName === 'string' && typeof target.workspaceName === 'string' &&
      typeof target.settings?.model === 'string' && target.settings.model && typeof target.settings.effort === 'string') {
      return target;
    }
  } catch (error) { /* Invalid preferences fall back to the picker. */ }
  return null;
}

function saveDefaultTarget(raw: string): void {
  const previous = AppStorage.get<string>(CODEX_DELEGATION_DEFAULT_KEY) || '';
  if (previous === raw) { return; }
  AppStorage.setOrCreate(CODEX_DELEGATION_DEFAULT_KEY, raw);
  try {
    SettingsStore.save();
  } catch (error) {
    AppStorage.setOrCreate(CODEX_DELEGATION_DEFAULT_KEY, previous);
    throw new Error('无法保存默认 Codex 配置，请重试');
  }
}

export function configuredCodexTarget(): CodexChatTarget | null {
  const target = readDefaultTarget();
  return target ? { connectionId: target.connectionId, workspaceId: target.workspaceId,
    settings: target.settings, fromDefault: true } : null;
}

export function defaultTargetLabel(raw: string = AppStorage.get<string>(CODEX_DELEGATION_DEFAULT_KEY) || ''): string {
  const target = readDefaultTarget(raw);
  return target ? [target.computerName, target.workspaceName, target.settings.model,
    target.settings.effort || '模型默认强度'].join(' · ') : '';
}

export function clearDefaultTarget(connectionId?: string): void {
  if (connectionId === undefined || readDefaultTarget()?.connectionId === connectionId) { saveDefaultTarget(''); }
}

function requireDelegationSupport(info: CodexEnvelope): void {
  if (info.ready !== true || !info.workspaces?.length) { throw new Error('电脑连接器尚未就绪或没有工作目录'); }
  if (info.artifactsSupported !== true || info.permissionSettingsSupported !== true) {
    throw new Error('请更新电脑端连接器以支持任务委托');
  }
}

export async function validateConfiguredCodexTarget(target: CodexChatTarget): Promise<VerifiedCodexTarget> {
  if (!target.connectionId || !target.workspaceId || !target.settings?.model) { throw new Error('请先设置默认 Codex 配置'); }
  const settings = target.settings;
  const connection = await CodexCredentialStore.load(target.connectionId);
  if (connection === null) { throw new Error('默认电脑连接已移除，请重新选择'); }
  const client = new CodexClient();
  try {
    client.configure(connection);
    const info = await client.call('/v1/info');
    requireDelegationSupport(info);
    const workspace = info.workspaces?.find((item: CodexWorkspace): boolean => item.id === target.workspaceId);
    if (!workspace) {
      throw new Error('默认工作目录已移除，请重新选择');
    }
    const model = info.models?.find((candidate: CodexModel): boolean => (candidate.model || candidate.id) === settings.model);
    if (!model) { throw new Error('默认模型已不可用，请重新选择'); }
    if (settings.effort && !model.supportedReasoningEfforts?.some(item => item.reasoningEffort === settings.effort)) {
      throw new Error('默认思考强度已不可用，请重新选择');
    }
    const computerName = readDefaultTarget()?.computerName || 'Codex 电脑';
    return { origin: connection.origin, label: computerName + '（' + connection.origin + '） · ' + workspace.name };
  } finally { client.close(); }
}

export function setSecretaryTarget(connectionId: string, workspaceId: string): void {
  AppStorage.setOrCreate(SECRETARY_COMPUTER, connectionId);
  AppStorage.setOrCreate(SECRETARY_WORKSPACE, workspaceId);
  SettingsStore.scheduleSave();
}

export async function pickCodexChatTarget(uiContext: UIContext, task: string,
  imageCount: number, secretary: boolean = false, classroom: boolean = false,
  fallbackReason: string = ''): Promise<CodexChatTarget | null> {
  const configured = fallbackReason ? null : configuredCodexTarget();
  if (configured !== null) { return configured; }
  return await selectTarget(uiContext, task, imageCount, secretary && !fallbackReason, classroom, fallbackReason, false);
}

export async function configureDefaultTarget(uiContext: UIContext): Promise<void> {
  await selectTarget(uiContext, '', 0, false, false, '', true);
}

async function selectTarget(uiContext: UIContext, task: string, imageCount: number, useSecretary: boolean,
  classroom: boolean, fallbackReason: string, configuring: boolean): Promise<CodexChatTarget | null> {
  const saved = await CodexCredentialStore.list();
  if (saved.length === 0) { throw new Error('请先在 Codex 页创建并保存电脑连接'); }
  const preferred = useSecretary ? AppStorage.get<string>(SECRETARY_COMPUTER) || '' : '';
  let selected: number | null = saved.findIndex((item: CodexSavedConnection): boolean => item.id === preferred);
  const computers = saved.map((item: CodexSavedConnection): CodexSelectionOption =>
    ({ id: item.id, title: item.name, subtitle: item.origin.replace('https://', '') }));
  if (useSecretary && !preferred && saved.length === 1) { selected = 0; }
  const client = new CodexClient();
  let closed = false;
  let info: CodexEnvelope = {};
  let verifiedOrigin = '';
  const loadProjects = async (index: number): Promise<void> => {
    const connection = await CodexCredentialStore.load(saved[index].id);
    if (closed) { return; }
    if (connection === null) { throw new Error('该电脑连接已移除，请重新配对'); }
    client.configure(connection);
    info = await client.call('/v1/info');
    if (!info.ready || !info.workspaces?.length) { throw new Error('电脑连接器尚未就绪或没有工作目录'); }
    if (configuring) { requireDelegationSupport(info); }
    verifiedOrigin = connection.origin;
  };
  try {
    if (selected < 0) {
      selected = await showCodexSelectionDialog(uiContext, '选择执行设备',
        fallbackReason ? '默认配置暂不可用，请重新选择。\n' + fallbackReason :
          configuring ? '选择默认执行委托的电脑' : '选择执行委托的电脑',
        computers, false, loadProjects);
    } else {
      await loadProjects(selected);
    }
    if (selected === null) { return null; }
    const computer = saved[selected];
    const workspaces = info.workspaces || [];
    const preferredFolder = preferred === computer.id ? AppStorage.get<string>(SECRETARY_WORKSPACE) || '' : '';
    let index: number | null = workspaces.findIndex((item: CodexWorkspace): boolean => item.id === preferredFolder);
    const folders = workspaces.map((item: CodexWorkspace): CodexSelectionOption =>
      ({ id: item.id, title: item.name, subtitle: '' }));
    if (useSecretary && !preferredFolder && workspaces.length === 1) { index = 0; }
    if (index < 0) {
      index = await showCodexSelectionDialog(uiContext, '选择工作文件夹', '任务与交付文件将保存在所选目录中', folders, true);
    }
    if (index === null) { return null; }
    const workspace = workspaces[index];
    if (workspace === undefined) { return null; }
    const project = computer.name + '（' + verifiedOrigin + '） · ' + workspace.name;
    const summary = configuring ? project + '\n\n新的 Codex 委托会使用此配置。每项委托有独立会话，允许修改工作目录，额外操作仍需批准。' :
      project + '\n\n' + task + '\n\n将新建独立会话，允许工作目录内修改，额外操作请求批准。' +
        (imageCount > 0 ? '\n会发送本条消息附带的 ' + imageCount + ' 张图片。' : '') +
        (classroom ? '\n生成的文件会返回发起委托的课堂或课程页面。' : '\n文本及最终交付文件将返回此聊天，由手机 Agent 继续处理。');
    const settings = await confirmCodexDelegation(uiContext, summary, info.models || [], configuring);
    if (settings === null) { return null; }
    if (configuring) {
      const target: DefaultTarget = { connectionId: computer.id, computerName: computer.name,
        workspaceId: workspace.id, workspaceName: workspace.name, settings: settings };
      saveDefaultTarget(ArkJSON.stringify(target));
    }
    if (useSecretary) { setSecretaryTarget(computer.id, workspace.id); }
    return { connectionId: computer.id, workspaceId: workspace.id, settings: settings, origin: verifiedOrigin };
  } finally { closed = true; client.close(); }
}
