import { apiRequest, type ApiResponse } from '@/api/client';

export const AI_PROCESSING_PURPOSE = 'ai-processing' as const;
export const CURRENT_TERMS_VERSION = '2026-12-v1' as const;

export type ConsentStatus = 'granted' | 'withdrawn';

export interface ConsentRecord {
  readonly consentId: string;
  readonly patientId: string;
  readonly purpose: typeof AI_PROCESSING_PURPOSE;
  readonly version: number;
  readonly status: ConsentStatus;
  readonly termsVersion: string;
  readonly actorFhirUser?: string | null;
  readonly onBehalfOf?: string | null;
  readonly relationship?: 'guardian' | null;
  readonly recordedAt: string;
}

export interface ConsentView {
  readonly patientId: string;
  readonly current: {
    readonly 'ai-processing': ConsentRecord | null;
  };
  readonly history: readonly ConsentRecord[];
}

export interface ConsentUpdateInput {
  readonly purpose: typeof AI_PROCESSING_PURPOSE;
  readonly status: ConsentStatus;
  readonly termsVersion: string;
}

/** C32: read current consent state and versioned consent history (with ETag). */
export function getPatientConsents(patientId: string): Promise<ApiResponse<ConsentView>> {
  return apiRequest<ConsentView>(`/api/v1/clinical/patients/${encodeURIComponent(patientId)}/consents`);
}

/** C33: append a new immutable consent version with optimistic concurrency (If-Match). */
export function recordPatientConsent(
  patientId: string,
  input: ConsentUpdateInput,
  ifMatch: string,
): Promise<ApiResponse<ConsentRecord>> {
  return apiRequest<ConsentRecord>(`/api/v1/clinical/patients/${encodeURIComponent(patientId)}/consents`, {
    method: 'POST',
    body: input,
    ifMatch,
  });
}
