import type { AllergyIntolerance, Bundle, Condition, Observation } from '@medplum/fhirtypes';
import { ApiError, apiRequest, bundleEntries } from './client';

export type SummarySourceType = 'Encounter' | 'Condition' | 'AllergyIntolerance' | 'Observation';

export interface SummarySource {
  readonly type: SummarySourceType;
  readonly id: string;
}

export type SummarySourceRecord = Condition | AllergyIntolerance | Observation;

/** Only allow the relative FHIR references returned by AI4. */
export function parseSummarySource(reference: string): SummarySource | undefined {
  const match = /^(Encounter|Condition|AllergyIntolerance|Observation)\/([A-Za-z0-9.-]{1,64})$/.exec(reference);

  if (!match || match[2] === '.' || match[2] === '..') {
    return undefined;
  }

  return {
    type: match[1] as SummarySourceType,
    id: match[2]!,
  };
}

/** Read a source using the current user's clinical permissions. */
export async function readSummarySource(
  patientId: string,
  source: SummarySource,
  signal?: AbortSignal,
): Promise<SummarySourceRecord> {
  if (source.type === 'Encounter') {
    throw new ApiError(400, 'invalid-source', 'Invalid source');
  }

  const qs = new URLSearchParams({
    patient: `Patient/${patientId}`,
    _count: '100',
  });

  const { data } = await apiRequest<Bundle>(`/fhir/${source.type}?${qs}`, { signal });

  const record = bundleEntries<SummarySourceRecord>(data).find(
    (item) =>
      item.resourceType === source.type &&
      item.id === source.id &&
      (item.resourceType === 'AllergyIntolerance' ? item.patient.reference : item.subject?.reference) ===
        `Patient/${patientId}`,
  );

  if (!record) {
    throw new ApiError(404, 'source-not-found', 'Source record not found');
  }

  return record;
}
