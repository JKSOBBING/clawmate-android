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

export interface CodexClassroomFile {
  ownerId: string;
  id: string;
  name: string;
  size: number;
}

export interface CodexClassroomSelection {
  manifest: string;
  files: CodexClassroomFile[];
}

export interface AndroidClassroomDelegationRequest extends AndroidCodexDelegationRequest {
  classroomSelection: CodexClassroomSelection;
}

interface CodexDelegationReservation {
  id: string;
  failure: string;
}

interface ClassroomReservationTicket { ticket?: string; failure?: string; }
interface ClassroomReservationPoll { status?: string; id?: string; failure?: string; }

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
  attachmentCount?: number;
  uploadedAttachmentCount?: number;
  classroomPackage?: boolean;
}

export class CodexDelegationReceipt {
  static async reserve(request: AndroidCodexDelegationRequest): Promise<string> {
    const bridge = Bridge.createBridge('ClawMatePlatform');
    const raw = await bridge.callMethod('codexDelegationReserve', JSON.stringify(request)) as string;
    const reservation = JSON.parse(raw) as CodexDelegationReservation;
    if (!reservation.id) { throw new Error(reservation.failure || '无法保存委托回执'); }
    return reservation.id;
  }

  static async reserveClassroom(request: AndroidClassroomDelegationRequest, ensureCurrent: () => void): Promise<string> {
    const bridge = Bridge.createBridge('ClawMatePlatform');
    const raw = await bridge.callMethod('codexClassroomReserveStart', JSON.stringify(request)) as string;
    const started = JSON.parse(raw) as ClassroomReservationTicket;
    if (!started.ticket) { throw new Error(started.failure || '无法准备课堂资料'); }
    let collected = false;
    try {
      const deadline = Date.now() + 180000;
      while (Date.now() < deadline) {
        ensureCurrent();
        const rawPoll = await bridge.callMethod('codexRequestPoll', started.ticket) as string;
        const poll = JSON.parse(rawPoll) as ClassroomReservationPoll;
        if (poll.status !== 'pending') {
          collected = true;
          if (poll.id) { return poll.id; }
          throw new Error(poll.failure || '课堂资料准备已中断，请重新选择');
        }
        await new Promise<void>((resolve): void => { setTimeout(resolve, 180); });
      }
      throw new Error('课堂资料准备超时，请减少本次资料后重试');
    } finally {
      if (!collected) { await bridge.callMethod('codexRequestCancel', started.ticket).catch((): void => {}); }
    }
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
