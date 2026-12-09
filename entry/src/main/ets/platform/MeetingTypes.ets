export interface MeetingSegment { text: string; speaker: string; start?: number; end?: number; refinement_status?: string; }
export interface MeetingQuery {
  view?: string; q?: string; page?: string; page_size?: string; meeting_id?: string;
  since?: string; until?: string; sort?: string; status?: string; source?: string;
}
export interface MeetingRevision { base_revision: number; source_hash: string; }
export interface MeetingBody {
  source?: string; title?: string; tags?: string[]; name?: string; refinement_profile_id?: string;
  classroom_lesson_id?: string;
  auto_refine?: boolean; summary_instructions?: string; template_id?: string; revision?: number;
  base_revision?: number; source_hash?: string; segments?: MeetingSegment[]; speaker_names?: Record<string, string>;
  audio_id?: string; compare?: boolean; offline_model?: string; selection?: string; groups?: string[];
  sensevoice_language?: string; separate_speakers?: boolean;
  transcription_action?: 'start' | 'resume' | 'restart';
  ids?: string[]; action?: string; q?: string;
  left?: MeetingVoiceprintSource; right?: MeetingVoiceprintSource;
  text?: string; expected_text?: string; expected_source?: string;
  base_url?: string;
}
export interface MeetingArgs { id?: string; audio_id?: string; body?: MeetingBody; query?: MeetingQuery; }
export interface MeetingDocument { revision: number; source_hash: string; audio_id?: string; transcript: string; segments: MeetingSegment[]; speaker_names: Record<string, string>; }
export interface MeetingSummary { text: string; source_hash?: string; source?: string; }
export interface MeetingCloudSummaryWrite extends MeetingRevision { text: string; expected_text: string; expected_source: string; }
export interface MeetingAudio { recoverable?: boolean; available?: boolean; state?: string; duration?: number; }
export interface MeetingRecord {
  id: string; title: string; tags: string[]; status: string; draft: boolean; error?: string;
  document: MeetingDocument; summary?: MeetingSummary; document_audio?: MeetingAudio; active_audio_id?: string;
  audio_deleted?: boolean; source?: string; trashed_at?: string | null; created?: string; updated?: string;
  transcription_complete?: boolean;
  transcription_checkpoint?: MeetingTranscriptionCheckpoint;
  voiceprint_speakers?: string[];
}
export interface MeetingHistoryItem {
  id: string; title: string; status: string; preview?: string; created?: string; updated?: string;
  audio_available?: boolean; audio_deleted?: boolean; audio_seconds?: number; source?: string;
}
export interface MeetingHistory { items: MeetingHistoryItem[]; total: number; }
export interface MeetingCapture { mid?: string; streaming: boolean; recording: boolean; paused: boolean; audio_seconds: number; phase: string; message?: string; audio_id?: string; finals: MeetingSegment[]; }
export interface MeetingEngine { phase: string; error?: string; }
export interface MeetingEvent { type: string; text?: string; id?: string; notice?: string; transcription_complete?: boolean; }
export interface MeetingPoll { v: number; engine: MeetingEngine; capture: MeetingCapture; events: string[]; sequence: number; overflowed: boolean; }
export interface MeetingJob { v: number; status: string; payload: string; error: string; http_status: number; }
export interface MeetingModelGroup { id: string; ready: boolean; downloadable: boolean; missing: string[]; }
export interface RecordingModelStatus {
  state: string; message: string; base_url: string; default_base_url: string;
  ready_count: number; file_count: number; prepared_bytes: number; total_bytes: number; percent: number;
}
export interface RecordingModelSource { base_url: string; }
export interface MeetingModels { groups: MeetingModelGroup[]; state: string; message: string; recording?: RecordingModelStatus; }
export interface MeetingTask { id: string; status: string; stage: string; progress: number; error?: string; }
export interface MeetingTasks { items: MeetingTask[]; }
export interface MeetingTranscriptionCheckpoint { completed: number; language: string; separate_speakers: boolean; }
export interface MeetingTranscriptionAccepted { id: string; status: string; task_id?: string; }
export interface MeetingVersion { revision: number; origin: string; }
export interface MeetingVersions { versions: MeetingVersion[]; }
export interface MeetingHandoffSource { namespace: string; instance_id: string; meeting_id: string; audio_id?: string; revision: number; source_hash: string; }
export interface MeetingHandoffPayload { v: number; source: MeetingHandoffSource; title: string; created: string; tags: string[]; selection: string; text: string; summary_included: boolean; }
export interface MeetingHandoffEnvelope { v: number; export_id: string; payload: string; }
export interface MeetingImportReceipt { v: number; export_id: string; source: MeetingHandoffSource; imported_at: string; }
export interface MeetingAudioDeletion { deleted: number; cleanup_pending: boolean; }
export interface MeetingRecordingDeletion { id: string; deleted: boolean; cleanup_pending: boolean; lesson_id?: string; }
export interface MeetingRecordingText { id: string; title: string; created: string; text: string; }
export interface MeetingRecordingContext { items: MeetingRecordingText[]; }
export interface MeetingVoiceprintSource { id: string; speaker: string; revision: number; source_hash: string; }
export interface MeetingVoiceprintComparison {
  status: string; message: string; similarity?: number; model?: string; version?: string;
}
export interface MeetingPlayback {
  v: number; state: 'idle' | 'loading' | 'playing' | 'paused' | 'error'; id: string; audioId: string;
  position: number; duration: number; error: string;
}
export interface MeetingRecordingOptions {
  engine: string; language: string; liveTranscribe: boolean; separateSpeakers: boolean; finishTranscription?: boolean;
}
export interface MeetingTranscriptionStatus {
  v: number; systemAvailable: boolean; systemReason: string;
}

export function emptyMeeting(): MeetingRecord {
  return { id: '', title: '', tags: [], status: 'created', draft: true,
    document: { revision: 0, source_hash: '', transcript: '', segments: [], speaker_names: {} } };
}
