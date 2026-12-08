import Bridge from '@arkui-x.bridge';
import { CodexAnswer, CodexApproval, CodexLocalArtifact } from '../pages/codex/CodexTypes';

export interface AndroidCodexDelegationRequest {
  task: string;
  sessionId: string;
  connectionId: string;
  workspaceId: string;
  model: string;
  effort: string;
  expectedOrigin: string;
  title?: string;
  imagePaths?: string[];
}

interface CodexDelegationReservation {
  id: string;
  failure: string;
}

export interface CodexDelegationSnapshot {
  id: string;
  sessionId: string;
  connectionId: string;
  workspaceId: string;
  workspaceName: string;
  computerName: string;
  taskId: string;
  requestId: string;
  turnId: string;
  status: string;
  busy: boolean;
  submitted: boolean;
  answer: string;
  dailySubject: string;
  error: string;
  approvals: CodexApproval[];
  files: CodexLocalArtifact[];
  receivedIds: string[];
  imageCount?: number;
  uploadedImageCount?: number;
}

export class CodexDelegationReceipt {
  static async reserve(request: AndroidCodexDelegationRequest): Promise<string> {
    const bridge = Bridge.createBridge('ClawMatePlatform');
    const raw = await bridge.callMethod('codexDelegationReserve', JSON.stringify(request)) as string;
    const reservation = JSON.parse(raw) as CodexDelegationReservation;
    if (!reservation.id) { throw new Error(reservation.failure || '无法保存委托回执'); }
    return reservation.id;
  }

  static async read(id: string, sessionId: string): Promise<CodexDelegationSnapshot | null> {
    const raw = await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationRead', id, sessionId);
    if (typeof raw !== 'string' || !raw) { return null; }
    const snapshot = JSON.parse(raw) as CodexDelegationSnapshot;
    return snapshot.id === id && snapshot.sessionId === sessionId ? snapshot : null;
  }

  static async start(id: string, sessionId: string): Promise<boolean> {
    return await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationStart', id, sessionId) === true;
  }

  static async sync(id: string, sessionId: string): Promise<boolean> {
    return await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationSync', id, sessionId) === true;
  }

  static async cancel(id: string, sessionId: string): Promise<boolean> {
    return await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationCancel', id, sessionId) === true;
  }

  static async forget(id: string, sessionId: string): Promise<boolean> {
    return await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationForget', id, sessionId) === true;
  }

  static async answer(id: string, sessionId: string, approvalId: string,
    decision: string, answers: CodexAnswer[]): Promise<boolean> {
    const raw = JSON.stringify({ id: approvalId, decision: decision, answers: answers });
    return await Bridge.createBridge('ClawMatePlatform').callMethod('codexDelegationAnswer', id, sessionId, raw) === true;
  }
}
