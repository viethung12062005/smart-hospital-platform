import type { Bundle, OperationOutcome, Resource } from '@medplum/fhirtypes';
import { accessToken, onSessionExpired, renewAccessToken } from '@/auth/session';
import { getConfig } from '@/config';
import { currentLang } from '@/i18n';

/**
 * API errors per convention 07-api-conventions §5:
 * - /fhir/*  → OperationOutcome, code in issue[0].details.coding[0].code, message in diagnostics;
 * - everything else → Problem Details (RFC 9457) with `code` and `detail`.
 * The server has already translated the message per Accept-Language, so the UI displays `message` directly.
 */
export interface SuggestedSlot {
  readonly reference: string;
  readonly practitioner?: string;
  readonly start?: string;
  readonly end?: string;
}

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly traceId?: string;
  /** 409 slot-unavailable: the suggested free slot references (extension suggested-slots). */
  readonly suggestedSlots: string[];
  /** 409 slot-unavailable: full S11 suggested slot details (reference, practitioner, start, end). */
  readonly suggestedSlotDetails: readonly SuggestedSlot[];
  /** 429 Too Many Requests: parsed Retry-After header in milliseconds, when present. */
  readonly retryAfterMs?: number;

  constructor(
    status: number,
    code: string,
    message: string,
    traceId?: string,
    suggestedSlots: string[] = [],
    suggestedSlotDetails: readonly SuggestedSlot[] = [],
    retryAfterMs?: number,
  ) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.traceId = traceId;
    this.suggestedSlots = suggestedSlots;
    this.suggestedSlotDetails = suggestedSlotDetails;
    this.retryAfterMs = retryAfterMs;
  }
}

/** Network error (no HTTP response). */
export class NetworkError extends Error {
  constructor() {
    super('network');
    this.name = 'NetworkError';
  }
}

export interface RequestOptions {
  readonly method?: 'GET' | 'POST' | 'PUT' | 'DELETE';
  readonly body?: unknown;
  /** application/x-www-form-urlencoded body (FHIR _search). Do not use together with `body`. */
  readonly form?: URLSearchParams;
  /** Required for $book, $cancel, $reschedule. Use newIdempotencyKey() once per user click. */
  readonly idempotencyKey?: string;
  /** Required for PUT and status-changing operations: the ETag of the version that was read, for example W/"3". */
  readonly ifMatch?: string;
  /** Extra request headers named by an endpoint, for example X-Duplicate-Override-Reason (C3). */
  readonly headers?: Readonly<Record<string, string>>;
  readonly signal?: AbortSignal;
  /** Set to false to disable built-in 429 retries (for callers that manage rate limiting themselves). */
  readonly retry429?: boolean;
}

export interface ApiResponse<T> {
  readonly data: T;
  readonly etag?: string;
  readonly status: number;
}

export function newIdempotencyKey(): string {
  return crypto.randomUUID();
}

/**
 * True when the server answered with a 4xx: the request was processed and refused, so a new attempt is a new request
 * and needs a new Idempotency-Key. After a network error or a 5xx the outcome is unknown: keep the key, so that a
 * retry is recognised as the same request.
 */
export function isClientError(error: unknown): boolean {
  return error instanceof ApiError && error.status >= 400 && error.status < 500;
}

/** FHIR-style ETag from meta.versionId when the server does not return an ETag header. */
export function etagOf(resource: Resource | undefined): string | undefined {
  const v = resource?.meta?.versionId;
  return v ? `W/"${v}"` : undefined;
}

function parseRawRetryAfterMs(header: string | null): number | undefined {
  if (!header) return undefined;
  const trimmed = header.trim();
  const seconds = Number(trimmed);
  if (Number.isFinite(seconds) && seconds >= 0) {
    return Math.round(seconds * 1000);
  }
  const dateMs = Date.parse(trimmed);
  if (Number.isFinite(dateMs)) {
    return Math.max(0, dateMs - Date.now());
  }
  return undefined;
}

function parseRetryAfterMs(header: string | null): number {
  const raw = parseRawRetryAfterMs(header);
  if (raw === undefined) return 600;
  return Math.min(1500, Math.max(400, raw));
}

function sleepWithAbort(ms: number, signal?: AbortSignal): Promise<void> {
  if (signal?.aborted) {
    return Promise.reject(new DOMException('The operation was aborted.', 'AbortError'));
  }
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      clearTimeout(timer);
      reject(new DOMException('The operation was aborted.', 'AbortError'));
    };
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    signal?.addEventListener('abort', onAbort, { once: true });
  });
}

export async function apiRequest<T>(path: string, options: RequestOptions = {}): Promise<ApiResponse<T>> {
  const method = options.method ?? 'GET';
  const canRetry429 = options.retry429 !== false && (method === 'GET' || Boolean(options.idempotencyKey));
  let res = await send(path, options, await accessToken());
  // WEB-02: an expired session is renewed once and the request replayed (same Idempotency-Key, so a replayed
  // $book cannot create a second appointment). If the session cannot be renewed, the user signs in again.
  if (res.status === 401 && !options.signal?.aborted) {
    const renewed = await renewAccessToken();
    if (renewed) {
      res = await send(path, options, renewed);
    } else {
      await onSessionExpired();
      return finish<T>(res);
    }
  }
  for (let attempt = 0; attempt < 2 && res.status === 429 && canRetry429 && !options.signal?.aborted; attempt++) {
    const delayMs = parseRetryAfterMs(res.headers.get('Retry-After'));
    await sleepWithAbort(delayMs, options.signal);
    res = await send(path, options, await accessToken());
  }
  return finish<T>(res);
}

async function send(path: string, options: RequestOptions, token: string | undefined): Promise<Response> {
  const headers: Record<string, string> = {
    Accept: path.startsWith('/fhir') ? 'application/fhir+json' : 'application/json',
    'Accept-Language': currentLang(),
  };
  if (options.headers) Object.assign(headers, options.headers);
  if (token) headers['Authorization'] = `Bearer ${token}`;
  let body: string | undefined;
  if (options.form) {
    headers['Content-Type'] = 'application/x-www-form-urlencoded';
    body = options.form.toString();
  } else if (options.body !== undefined) {
    headers['Content-Type'] = path.startsWith('/fhir') ? 'application/fhir+json' : 'application/json';
    body = JSON.stringify(options.body);
  }
  if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey;
  if (options.ifMatch) headers['If-Match'] = options.ifMatch;
  try {
    return await fetch(`${getConfig().apiBase}${path}`, {
      method: options.method ?? 'GET',
      headers,
      body,
      signal: options.signal,
    });
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e;
    throw new NetworkError();
  }
}

async function finish<T>(res: Response): Promise<ApiResponse<T>> {
  const text = await res.text();
  const json: unknown = text ? safeJson(text) : undefined;
  if (!res.ok) {
    throw toApiError(res, json);
  }
  return { data: json as T, etag: res.headers.get('ETag') ?? undefined, status: res.status };
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

function toApiError(res: Response, body: unknown): ApiError {
  const traceId = res.headers.get('X-Request-Id') ?? undefined;
  const retryAfterMs = res.status === 429 ? parseRawRetryAfterMs(res.headers.get('Retry-After')) : undefined;
  if (isOperationOutcome(body)) {
    const issue = body.issue?.[0];
    const code = issue?.details?.coding?.[0]?.code ?? issue?.code ?? 'exception';
    const suggestedDetails: SuggestedSlot[] = [];
    for (const ext of body.extension?.filter((e) => e.url.endsWith('suggested-slots')) ?? []) {
      for (const item of ext.extension ?? []) {
        if (item.extension?.length) {
          const reference = item.extension.find((x) => x.url === 'reference')?.valueReference?.reference;
          if (!reference) continue;
          suggestedDetails.push({
            reference,
            practitioner: item.extension.find((x) => x.url === 'practitioner')?.valueReference?.reference,
            start: item.extension.find((x) => x.url === 'start')?.valueInstant,
            end: item.extension.find((x) => x.url === 'end')?.valueInstant,
          });
        } else if (item.valueReference?.reference) {
          suggestedDetails.push({ reference: item.valueReference.reference });
        }
      }
    }
    return new ApiError(
      res.status,
      code,
      issue?.diagnostics ?? res.statusText,
      traceId,
      suggestedDetails.map((s) => s.reference),
      suggestedDetails,
      retryAfterMs,
    );
  }
  if (body && typeof body === 'object' && 'code' in body) {
    const p = body as { code: string; detail?: string; title?: string };
    return new ApiError(res.status, p.code, p.detail ?? p.title ?? res.statusText, traceId, [], [], retryAfterMs);
  }
  return new ApiError(res.status, `http-${res.status}`, res.statusText, traceId, [], [], retryAfterMs);
}

function isOperationOutcome(body: unknown): body is OperationOutcome {
  return !!body && typeof body === 'object' && (body as Resource).resourceType === 'OperationOutcome';
}

/** Get the resources from a searchset Bundle. */
export function bundleEntries<T extends Resource>(bundle: Bundle | undefined): T[] {
  return (bundle?.entry ?? []).map((e) => e.resource as T).filter((r): r is T => !!r);
}
