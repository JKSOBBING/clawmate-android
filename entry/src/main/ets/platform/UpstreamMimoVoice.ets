import { parseJsonCompat } from '../utils/JsonCompat';
import { normalizeVoiceTtsPreset } from '../utils/voice/VoiceTtsPresets';
export type MimoAudioFormat = 'wav' | 'pcm16';
export type MimoAsrAudioFormat = 'wav' | 'mp3';
export type MimoAsrLanguage = 'auto' | 'zh' | 'en';

export interface MimoVoiceMessage {
  role: string;
  content: string;
}

export interface MimoTtsAudioOptions {
  format: MimoAudioFormat;
  voice: string;
}

export interface MimoTtsRequest {
  model: string;
  messages: MimoVoiceMessage[];
  audio: MimoTtsAudioOptions;
  stream: boolean;
}

export interface MimoTtsBuildOptions {
  model: string;
  voice: string;
  format: MimoAudioFormat;
  stylePrompt?: string;
  stream?: boolean;
}

// MiMO V2.5 TTS 流式请求入参。目标文本固定放 assistant message，user message 仅用于可选风格控制。
export interface MimoTtsStreamBuildOptions {
  model?: string;
  voice?: string;
  selectedVoice?: string;
  stylePrompt?: string;
}

export interface MimoAsrInputAudio {
  data: string;
}

export interface MimoAsrContentPart {
  type: string;
  input_audio: MimoAsrInputAudio;
}

export interface MimoAsrMessage {
  role: string;
  content: MimoAsrContentPart[];
}

export interface MimoAsrOptions {
  language: MimoAsrLanguage;
}

export interface MimoAsrRequest {
  model: string;
  messages: MimoAsrMessage[];
  asr_options: MimoAsrOptions;
  stream: boolean;
}

export interface MimoVoiceConfig {
  baseUrl: string;
  apiKey: string;
  model: string;
  voice: string;
  stylePrompt?: string;
  readTimeoutMs?: number;
}

export interface MimoTtsSynthesisResult {
  audioBase64: string;
  model: string;
  voice: string;
  format: MimoAudioFormat;
}

// 单个 SSE data 行解析结果；audioBase64 为空表示本行没有可播放音频增量。
export interface MimoTtsStreamDelta {
  audioBase64: string;
  done: boolean;
}

// 流式合成回调。PCM chunk 为 MiMO 文档约定的 24kHz PCM16LE mono 裸音频片段。
export interface MimoTtsStreamCallbacks {
  onPcmChunk?: (chunk: Uint8Array) => void;
  onDone?: () => void;
  onRequest?: (control: MimoTtsStreamRequestControl) => void;
}

export interface MimoTtsStreamRequestControl {
  cancel: () => void;
}

export interface MimoTtsStreamResult {
  model: string;
  voice: string;
  format: 'pcm16';
  chunkCount: number;
  byteLength: number;
}

export interface MimoTtsStreamConfig extends MimoVoiceConfig {
  stylePrompt?: string;
}

interface MimoTtsAudioResponse {
  data?: string;
}

interface MimoTtsMessageResponse {
  role?: string;
  content?: string | null;
  audio?: MimoTtsAudioResponse | null;
}

interface MimoTtsChoice {
  message?: MimoTtsMessageResponse;
}

interface MimoTtsResponse {
  choices?: MimoTtsChoice[];
}

interface MimoTtsStreamAudio {
  data?: string | null;
}

interface MimoTtsStreamDeltaPayload {
  audio?: MimoTtsStreamAudio | null;
}

interface MimoTtsStreamChoice {
  delta?: MimoTtsStreamDeltaPayload | null;
}

interface MimoTtsStreamResponse {
  choices?: MimoTtsStreamChoice[];
}

interface MimoAsrMessageResponse {
  role?: string;
  content?: string | null;
}

interface MimoAsrChoice {
  message?: MimoAsrMessageResponse;
}

interface MimoAsrOpenAiResponse {
  choices?: MimoAsrChoice[];
}

interface MimoTextContentPart {
  type?: string;
  text?: string;
}

interface MimoAsrContentResponse {
  content?: MimoTextContentPart[];
  role?: string;
}

export class MimoVoiceClient {
  private static readonly DEFAULT_TTS_MODEL: string = 'mimo-v2.5-tts';
  static buildTtsRequest(text: string, options: MimoTtsBuildOptions): MimoTtsRequest {
    let messages: MimoVoiceMessage[] = [];
    if (options.stylePrompt !== undefined && options.stylePrompt.trim().length > 0) {
      messages.push({
        role: 'user',
        content: options.stylePrompt.trim()
      });
    }
    messages.push({
      role: 'assistant',
      content: text
    });
    return {
      model: options.model,
      messages: messages,
      audio: {
        format: options.format,
        voice: normalizeVoiceTtsPreset(options.voice)
      },
      stream: options.stream === true
    };
  }
  static buildStreamingTtsRequest(text: string, options: MimoTtsStreamBuildOptions): MimoTtsRequest {
    let selectedVoice = 'mimo_default';
    if (options.selectedVoice !== undefined && options.selectedVoice.trim().length > 0) {
      selectedVoice = options.selectedVoice.trim();
    } else if (options.voice !== undefined && options.voice.trim().length > 0) {
      selectedVoice = options.voice.trim();
    }
    let model = MimoVoiceClient.DEFAULT_TTS_MODEL;
    if (options.model !== undefined && options.model.trim().length > 0) {
      model = options.model.trim();
    }
    return MimoVoiceClient.buildTtsRequest(text, {
      model: model,
      voice: selectedVoice,
      format: 'pcm16',
      stylePrompt: options.stylePrompt,
      stream: true
    });
  }
  static parseTtsAudioBase64(payload: string): string {
    let parsed = parseJsonCompat<MimoTtsResponse>(payload);
    let choices = parsed.choices === undefined ? [] : parsed.choices;
    if (choices.length === 0 || choices[0].message === undefined || choices[0].message?.audio === undefined ||
      choices[0].message?.audio === null) {
      throw new Error('MiMO TTS response has no audio data');
    }
    let audio = choices[0].message?.audio;
    let data = audio === undefined || audio.data === undefined ? '' : audio.data.trim();
    if (data.length === 0) {
      throw new Error('MiMO TTS response audio data is empty');
    }
    return data;
  }
  static parseTtsStreamDeltaLine(line: string): MimoTtsStreamDelta {
    let emptyDelta: MimoTtsStreamDelta = {
      audioBase64: '',
      done: false
    };
    let trimmed = line.trim();
    if (trimmed.length === 0 || !trimmed.startsWith('data:')) {
      return emptyDelta;
    }
    let payload = trimmed.substring(5).trim();
    if (payload === '[DONE]') {
      return {
        audioBase64: '',
        done: true
      };
    }
    let parsed: MimoTtsStreamResponse;
    try {
      parsed = parseJsonCompat<MimoTtsStreamResponse>(payload);
    } catch (e) {
      let err = e as Error;
      throw new Error('MiMO TTS stream JSON parse failed: ' + err.message);
    }
    let choices = parsed.choices === undefined ? [] : parsed.choices;
    if (choices.length === 0) {
      return emptyDelta;
    }
    let delta = choices[0].delta;
    if (delta === undefined || delta === null || delta.audio === undefined || delta.audio === null) {
      return emptyDelta;
    }
    let audioData = delta.audio.data;
    return {
      audioBase64: typeof audioData === 'string' ? audioData.trim() : '',
      done: false
    };
  }
  static parseTtsStreamDeltaEvent(lines: string[]): MimoTtsStreamDelta {
    let dataParts: string[] = [];
    for (let index = 0; index < lines.length; index++) {
      let trimmed = lines[index].trim();
      if (trimmed.startsWith('data:')) {
        dataParts.push(trimmed.substring(5).trim());
      }
    }
    if (dataParts.length === 0) {
      return {
        audioBase64: '',
        done: false
      };
    }
    return MimoVoiceClient.parseTtsStreamDeltaLine('data: ' + dataParts.join('\n'));
  }
  static normalizeChatUrl(baseUrl: string): string {
    let url = baseUrl.trim();
    while (url.endsWith('/')) {
      url = url.substring(0, url.length - 1);
    }
    if (url.endsWith('/chat/completions')) {
      return url;
    }
    if (url.endsWith('/v1')) {
      return url + '/chat/completions';
    }
    return url + '/v1/chat/completions';
  }
}
