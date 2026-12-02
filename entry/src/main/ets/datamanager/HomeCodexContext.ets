export interface HomeCodexEvidence {
  label: string;
  summary: string;
  eventId?: string;
  profileDomain?: string;
}

export interface HomeCodexRequest {
  kind: string;
  id: string;
  title: string;
  description: string;
  goal: string;
  eventIds: string[];
  evidence: HomeCodexEvidence[];
  imageRefs?: string[];
  userGoal?: string;
}

export interface HomeCodexContext {
  title: string;
  prompt: string;
  message: string;
  imageRefs: string[];
  suppliedEventIds?: string[];
}

export function isHomeCodexExcludedId(id: string): boolean { return /^(calendar|mail):/.test(id); }

