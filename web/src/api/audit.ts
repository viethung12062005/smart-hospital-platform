import { accessToken, onSessionExpired, renewAccessToken } from '@/auth/session';
import { getConfig } from '@/config';
import { currentLang } from '@/i18n';
import { ApiError, NetworkError, apiRequest } from './client';

const BASE = '/api/v1/audit';

import type { AuditAction, AuditOutcome, AuditPurpose } from './auditConstants';

export { AUDIT_ACTIONS, AUDIT_OUTCOMES, AUDIT_PURPOSES } from './auditConstants';

export type { AuditAction, AuditOutcome, AuditPurpose } from './auditConstants';

export interface AuditRecord {
  readonly eventId: string;
  readonly occurredAt: string;
  readonly service: string;
  readonly action: AuditAction;
  readonly outcome: AuditOutcome;
  readonly actor: {
    readonly subject: string;
    readonly role: string;
    readonly fhirUser?: string;
  };
  readonly patientId: string | null;
  readonly resource: string;
  readonly purposeOfUse?: AuditPurpose;
  readonly reason?: string | null;
  readonly onBehalfOf?: string;
  readonly relationship?: 'guardian' | 'proxy';
  readonly traceId?: string;
  readonly client?: {
    readonly ip?: string;
    readonly userAgent?: string;
  };
}

export interface AuditQuery {
  readonly from: string;
  readonly to: string;
  readonly patientId?: string;
  readonly actor?: string;
  readonly action?: readonly AuditAction[];
  readonly outcome?: readonly AuditOutcome[];
  readonly purposeOfUse?: readonly AuditPurpose[];
  readonly limit?: number;
  readonly cursor?: string;
}

export interface AuditEventPage {
  readonly items: readonly AuditRecord[];
  readonly nextCursor: string | null;
}

export interface AuditExportRequest {
  readonly from: string;
  readonly to: string;
  readonly patientId?: string;
  readonly format: 'csv';
  readonly purpose: string;
}

export type AuditExportStatus = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'EXPIRED';

export interface AuditExportCreated {
  readonly exportId: string;
}

export interface AuditExport {
  readonly exportId: string;
  readonly status: AuditExportStatus;
  readonly expiresAt?: string | null;
  readonly rowCount?: number | null;
  readonly errorCode?: string | null;
}

export interface PendingBreakGlassReview {
  readonly id: string;
  readonly patientId?: string | null;
  readonly actorSubject?: string | null;
  readonly practitionerRef?: string | null;
  readonly occurredAt: string;
  readonly status: 'new';
  readonly version: number;
  readonly reason?: string | null;
}

export type BreakGlassDecision = 'justified' | 'unjustified';

export interface BreakGlassReviewRequest {
  readonly decision: BreakGlassDecision;
  readonly note: string;
}

export interface CompletedBreakGlassReview {
  readonly id: string;
  readonly status: 'acknowledged';
  readonly version: number;
  readonly decision: BreakGlassDecision;
  readonly note: string;
  readonly reviewedBy: string;
  readonly reviewedAt: string;
}

/** A1: search audit records using the server's opaque cursor. */
export async function searchAuditEvents(query: AuditQuery, signal?: AbortSignal): Promise<AuditEventPage> {
  const params = new URLSearchParams({
    from: query.from,
    to: query.to,
  });

  if (query.patientId) params.set('patientId', query.patientId);
  if (query.actor) params.set('actor', query.actor);
  if (query.action?.length) params.set('action', query.action.join(','));
  if (query.outcome?.length) params.set('outcome', query.outcome.join(','));
  if (query.purposeOfUse?.length) {
    params.set('purposeOfUse', query.purposeOfUse.join(','));
  }
  if (query.limit !== undefined) params.set('limit', String(query.limit));
  if (query.cursor) params.set('cursor', query.cursor);

  const { data } = await apiRequest<AuditEventPage>(`${BASE}/events?${params.toString()}`, { signal });

  return data;
}

/** A2: enqueue an asynchronous CSV export. */
export async function createAuditExport(request: AuditExportRequest): Promise<AuditExportCreated> {
  const { data } = await apiRequest<AuditExportCreated>(`${BASE}/exports`, {
    method: 'POST',
    body: request,
  });

  return data;
}

/** A3: retrieve the current state of an export owned by the caller. */
export async function getAuditExport(exportId: string, signal?: AbortSignal): Promise<AuditExport> {
  const { data } = await apiRequest<AuditExport>(`${BASE}/exports/${encodeURIComponent(exportId)}`, { signal });

  return data;
}

/** Retrieve the CSV for a completed export owned by the caller. */
export async function downloadAuditExport(exportId: string): Promise<Blob> {
  const url = `${getConfig().apiBase}${BASE}/exports/${encodeURIComponent(exportId)}/download`;
  async function send(token: string | undefined): Promise<Response> {
    const headers: Record<string, string> = {
      Accept: 'text/csv',
      'Accept-Language': currentLang(),
    };
    if (token) headers.Authorization = `Bearer ${token}`;
    try {
      return await fetch(url, { headers, cache: 'no-store' });
    } catch {
      throw new NetworkError();
    }
  }

  let response = await send(await accessToken());
  if (response.status === 401) {
    const renewed = await renewAccessToken();
    if (renewed) response = await send(renewed);
    else await onSessionExpired();
  }

  if (!response.ok) {
    const problem = (await response.json().catch(() => undefined)) as
      { code?: string; detail?: string; title?: string } | undefined;
    throw new ApiError(
      response.status,
      problem?.code ?? `http-${response.status}`,
      problem?.detail ?? problem?.title ?? response.statusText,
      response.headers.get('X-Request-Id') ?? undefined,
    );
  }
  return response.blob();
}

/** A5: list emergency access sessions awaiting review. */
export async function listBreakGlassReviews(
  limit = 100,
  signal?: AbortSignal,
): Promise<readonly PendingBreakGlassReview[]> {
  const { data } = await apiRequest<{
    items: PendingBreakGlassReview[];
  }>(`${BASE}/break-glass?limit=${limit}`, { signal });

  return data.items;
}

/** A6: acknowledge the displayed version of an emergency access session. */
export async function reviewBreakGlass(
  session: Pick<PendingBreakGlassReview, 'id' | 'version'>,
  request: BreakGlassReviewRequest,
): Promise<CompletedBreakGlassReview> {
  const { data } = await apiRequest<CompletedBreakGlassReview>(
    `${BASE}/break-glass/${encodeURIComponent(session.id)}`,
    {
      method: 'PUT',
      body: request,
      ifMatch: `W/"${session.version}"`,
    },
  );

  return data;
}

export type DpoReviewStatus = 'pending' | 'reviewed';

export interface PatientAccessLogItem {
  readonly occurredAt: string;
  readonly actorRole: 'doctor' | 'nurse' | string;
  readonly actorName: string | null;
  readonly department: string | null;
  readonly action: string;
  readonly purposeOfUse: 'TREAT' | 'ETREAT' | string;
  readonly emergencyAccess: boolean;
  readonly dpoReviewStatus: DpoReviewStatus | null;
}

export interface PatientAccessLogPage {
  readonly items: readonly PatientAccessLogItem[];
  readonly nextCursor: string | null;
}

export interface PatientAccessLogQuery {
  readonly limit?: number;
  readonly cursor?: string;
}

/** A7: patient views who accessed their own record in the last 12 months. */
export async function listMyAccessLog(
  query: PatientAccessLogQuery = {},
  signal?: AbortSignal,
): Promise<PatientAccessLogPage> {
  const params = new URLSearchParams();
  if (query.limit !== undefined) params.set('limit', String(query.limit));
  if (query.cursor) params.set('cursor', query.cursor);
  const qs = params.toString();
  const { data } = await apiRequest<PatientAccessLogPage>(`${BASE}/my-access-log${qs ? `?${qs}` : ''}`, { signal });
  return data;
}
