import { UIContext } from '@kit.ArkUI';
import { PrivacyConsentDialog } from '../../components/PrivacyConsentDialog';
import { CodexConfirm } from '../../platform/CodexConfirm';
import { MeetingApi } from '../../platform/MeetingApi';
import { MeetingRecord, MeetingSegment } from '../../platform/MeetingTypes';
import { AiServiceAccess } from '../../utils/AiServiceAccess';
import { CloudChatCompletionOptions, CloudModelClient } from '../../utils/CloudModelClient';
import { PrivacyConsent } from '../../utils/PrivacyConsent';
import { parseRecordingSummary, RECORDING_SUMMARY_SYSTEM, summaryTextChunks } from '../../utils/recording/RecordingSummaryText';
import { RecordingSummary } from '../../utils/recording/RecordingTypes';
import { recordingPlannerOptions } from './RecordingQuestion';

export type MeetingSummarySource = 'local' | 'cloud';
export type RecordingSummaryOutcome = 'queued' | 'saved' | 'cancelled';
export interface RecordingSummaryFlowOptions {
  source: MeetingSummarySource;
  automatic: boolean;
  ensureCurrent: () => void;
  progress?: (message: string) => void;
}

const MAX_CLOUD_TRANSCRIPT: number = 240000;
const CHUNK_LENGTH: number = 6000;
const MAX_STAGE_TEXT: number = 12000;
const MAX_MERGE_TEXT: number = 36000;

function hasMatchingSummary(record: MeetingRecord): boolean {
  return !!record.summary?.text.trim() &&
    (!record.summary.source_hash || record.summary.source_hash === record.document.source_hash);
}

export function canSummarizeRecording(record: MeetingRecord): boolean {
  const text = record.document.segments.length > 0 ?
    record.document.segments.some((segment: MeetingSegment): boolean => !!segment.text.trim()) :
    !!record.document.transcript.trim();
  return !!record.id && !record.trashed_at && record.transcription_complete !== false &&
    !['recording', 'processing', 'summarizing', 'interrupted'].includes(record.status) &&
    text && /^[a-f0-9]{64}$/.test(record.document.source_hash);
}

function verifySameRecording(before: MeetingRecord, current: MeetingRecord): void {
  if (before.id !== current.id || before.document.revision !== current.document.revision ||
    before.document.source_hash !== current.document.source_hash ||
    (before.summary?.text || '') !== (current.summary?.text || '') ||
    (before.summary?.source || '') !== (current.summary?.source || '') ||
    !canSummarizeRecording(current)) {
    throw new Error('这条录音的转写或摘要已更新，请重新确认');
  }
}

export class RecordingSummaryFlow {
  private client: CloudModelClient = new CloudModelClient();
  private epoch: number = 0;

  cancel(): void { this.epoch++; this.client.cancelActiveRequests(); }

  async generate(ui: UIContext, api: MeetingApi, record: MeetingRecord,
    options: RecordingSummaryFlowOptions): Promise<RecordingSummaryOutcome> {
    this.cancel();
    const epoch = this.epoch;
    const ensureCurrent = (): void => {
      if (this.epoch !== epoch) { throw new Error('摘要已停止'); }
      options.ensureCurrent();
    };
    ensureCurrent();
    if (options.automatic && hasMatchingSummary(record)) { return 'cancelled'; }
    if (!canSummarizeRecording(record)) { throw new Error('请先完成录音转写'); }
    const current = await api.request<MeetingRecord>('meeting', { id: record.id });
    ensureCurrent();
    verifySameRecording(record, current);
    if (options.source === 'local') {
      await api.request<Object>('summary', { id: current.id });
      ensureCurrent();
      return 'queued';
    }
    const transcript = current.document.transcript.trim();
    if (transcript.length > MAX_CLOUD_TRANSCRIPT) { throw new Error('转写过长，请使用本地摘要'); }
    AiServiceAccess.requireAllowed();
    const planner = recordingPlannerOptions();
    if (!await PrivacyConsentDialog.show(ui)) { return 'cancelled'; }
    ensureCurrent();
    const label = options.automatic ? '转写完成，生成云端摘要？' : '生成云端摘要？';
    const approved = await CodexConfirm.ask(ui, label,
      (current.title || '录音') + '\n\nPlanner：' + planner.baseUrl +
      '\n本次将发送此录音的转写文字（约 ' + transcript.length.toString() + ' 字），用于生成摘要。', '取消', '确认发送');
    if (!approved) { return 'cancelled'; }
    const ensureAccess = (): void => {
      ensureCurrent();
      AiServiceAccess.requireAllowed();
      PrivacyConsent.requireAccepted();
      const latest = recordingPlannerOptions();
      if (latest.baseUrl !== planner.baseUrl || latest.model !== planner.model || latest.apiKey !== planner.apiKey) {
        throw new Error('Planner 配置已变化，请重新确认');
      }
    };
    ensureAccess();
    const confirmed = await api.request<MeetingRecord>('meeting', { id: current.id });
    ensureAccess();
    verifySameRecording(current, confirmed);
    const summary = await this.cloudSummary(transcript, planner, ensureAccess, options.progress);
    ensureAccess();
    await api.saveCloudRecordingSummary(confirmed.id, {
      base_revision: confirmed.document.revision, source_hash: confirmed.document.source_hash,
      text: JSON.stringify(summary), expected_text: confirmed.summary?.text || '', expected_source: confirmed.summary?.source || ''
    });
    ensureAccess();
    return 'saved';
  }

  private async cloudSummary(transcript: string, planner: CloudChatCompletionOptions, ensure: () => void,
    progress?: (message: string) => void): Promise<RecordingSummary> {
    let parts = summaryTextChunks(transcript, CHUNK_LENGTH);
    let merge = false;
    while (parts.length > 0) {
      const results: RecordingSummary[] = [];
      for (let index = 0; index < parts.length; index++) {
        ensure();
        progress?.((merge ? '正在合并摘要' : '正在整理转写') + ' · ' + (index + 1).toString() + '/' + parts.length.toString());
        const request: CloudChatCompletionOptions = {
          baseUrl: planner.baseUrl, apiKey: planner.apiKey, model: planner.model,
          maxTokens: 2200, temperature: 0.2, readTimeout: 120000, logResponseContent: false,
          chatTemplateKwargs: { enable_thinking: false },
          messages: [{ role: 'system', content: RECORDING_SUMMARY_SYSTEM },
            { role: 'user', content: (merge ? '按顺序排列的阶段摘要资料：\n' : '录音转写资料：\n') + parts[index] }]
        };
        const response = await this.client.chatCompletion(request);
        ensure();
        if (response.content.length > MAX_STAGE_TEXT ||
          ['length', 'max_tokens', 'max_output_tokens'].includes(response.finishReason || '')) {
          throw new Error('模型摘要未完整返回，请重试');
        }
        results.push(parseRecordingSummary(response.content, planner.model || '', false));
      }
      if (results.length === 1) { return results[0]; }
      parts = [];
      for (let index = 0; index < results.length; index += 3) {
        const part = JSON.stringify(results.slice(index, index + 3));
        if (part.length > MAX_MERGE_TEXT) { throw new Error('阶段摘要过长，请重试'); }
        parts.push(part);
      }
      merge = true;
    }
    throw new Error('没有可整理的转写文字');
  }
}
