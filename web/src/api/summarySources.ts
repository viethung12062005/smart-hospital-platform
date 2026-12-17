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

  if (source.type === 'AllergyIntolerance') {
    const qs = new URLSearchParams({
      patient: `Patient/${patientId}`,
      _count: '100',
    });
    let nextPath: string | undefined = `/fhir/AllergyIntolerance?${qs}`;
    const visited = new Set<string>();

    while (nextPath && !visited.has(nextPath)) {
      visited.add(nextPath);
      const { data }: { data: Bundle } = await apiRequest<Bundle>(nextPath, { signal });
      const record = bundleEntries<AllergyIntolerance>(data).find(
        (item) =>
          item.resourceType === 'AllergyIntolerance' &&
          item.id === source.id &&
          item.patient?.reference === `Patient/${patientId}`,
      );
      if (record) {
        return record;
      }

      const nextUrl: string | undefined = data.link?.find((l) => l.relation === 'next')?.url;
      if (!nextUrl) {
        break;
      }
      const parsed: URL = new URL(nextUrl, window.location.origin);
      nextPath = `${parsed.pathname}${parsed.search}`;
    }

    throw new ApiError(404, 'source-not-found', 'Source record not found');
  }

  const { data: record } = await apiRequest<Condition | Observation>(
    `/fhir/${source.type}/${encodeURIComponent(source.id)}`,
    { signal },
  );

  if (
    record.resourceType !== source.type ||
    record.id !== source.id ||
    record.subject?.reference !== `Patient/${patientId}`
  ) {
    throw new ApiError(404, 'source-not-found', 'Source record not found');
  }

  return record;
}
