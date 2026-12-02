interface AndroidEndpointDefaults {
  cloudApiKey: string;
  cloudDeciderApiKey: string;
  cloudDeciderBaseUrl: string;
  cloudDeciderModel: string;
  cloudPlannerApiKey: string;
  cloudPlannerBaseUrl: string;
  cloudPlannerModel: string;
  hdcServerUrl: string;
  voiceTtsApiKey: string;
  voiceTtsBaseUrl: string;
  voiceTtsModel: string;
  voiceTtsRolePreset: string;
  voiceTtsStreamingEnabled: boolean;
  voiceTtsStylePrompt: string;
  voiceTtsVoice: string;
  wirelessHdcTarget: string;
}
export const DEFAULT_ENDPOINT_CONFIG: AndroidEndpointDefaults = {
  cloudApiKey: '',
  cloudDeciderApiKey: '',
  cloudDeciderBaseUrl: '',
  cloudDeciderModel: '',
  cloudPlannerApiKey: '',
  cloudPlannerBaseUrl: '',
  cloudPlannerModel: '',
  hdcServerUrl: '',
  voiceTtsApiKey: '',
  voiceTtsBaseUrl: '',
  voiceTtsModel: '',
  voiceTtsRolePreset: '',
  voiceTtsStreamingEnabled: false,
  voiceTtsStylePrompt: '',
  voiceTtsVoice: '',
  wirelessHdcTarget: '',
};
export function configuredEndpointValueOrDefault(value: string, fallback: string = ''): string { return value.trim() || fallback; }
export function configuredEndpointSecretOrDefault(value: string, fallback: string = ''): string { return value.trim() || fallback; }
