import { onSessionExpired, accessToken, renewAccessToken } from '@/auth/session';
import { getConfig } from '@/config';
import { currentLang } from '@/i18n';
import { ApiError, NetworkError, apiRequest } from './client';

/**
 * AI service API (/api/v1/ai, docs/03-architecture/detailed-design/12-api-ai.md).
 *
 * `apiRequest` only sends JSON and always buffers the body, so the two calls that need more (AI1 as a Server-Sent
 * Events stream over POST with an Authorization header, which EventSource cannot do, and the AI9 multipart upload)
 * go through `aiFetch` below. It follows the same rules as the shared client: Bearer token, Accept-Language, one
 * silent token renewal on 401, Problem Details mapped to `ApiError`.
 */

// ---------------------------------------------------------------------------------------------------------------
// Types (12-api-ai.md)
// ---------------------------------------------------------------------------------------------------------------

export interface Citation {
  readonly index: number;
  readonly documentId: string;
  readonly title: string;
  readonly section?: string;
  readonly page?: number | null;
  readonly chunkId?: string;
  readonly quote?: string;
}

export type AskMode = 'answer' | 'retrieval-only' | 'no-context' | 'guardrail';

/** The final `done` event of AI1 (everything of the JSON response except `answer` and `citations`). */
export interface AskDone {
  readonly conversationId: string;
  readonly messageId: string;
  readonly answered: boolean;
  readonly mode?: AskMode;
  readonly guardrail?: string;
  readonly model?: { readonly provider: string; readonly name: string; readonly fallbackLevel: number };
  readonly usage?: { readonly inputTokens: number; readonly outputTokens: number; readonly costUsd: number };
  readonly disclaimer?: string;
}

export interface AskRequest {
  readonly conversationId?: string | null;
  readonly question: string;
  readonly department?: string;
}

export type AskEvent =
  | { readonly type: 'token'; readonly text: string }
  /** The model failed after streaming started: discard everything streamed so far, the next model re-streams. */
  | { readonly type: 'reset' }
  | { readonly type: 'citations'; readonly citations: readonly Citation[] }
  | ({ readonly type: 'done' } & AskDone);

export interface ConversationSummary {
  readonly id: string;
  readonly kind: 'assistant' | 'booking-bot';
  readonly createdAt: string;
  readonly lastMessageAt: string;
}

export interface ConversationMessage {
  readonly id: string;
  readonly role: 'user' | 'assistant';
  readonly content: string;
  readonly citations: readonly Citation[];
  readonly createdAt: string;
}

export interface Conversation {
  readonly id: string;
  readonly kind: string;
  readonly messages: readonly ConversationMessage[];
}

/** Fallback target returned by 503 ai-unavailable on the booking chatbot (12 §5, AC-14.3). */
export interface BookingFallback {
  readonly type: string;
  readonly url: string;
}

export interface BookingSlotOption {
  readonly slotId: string;
  readonly label: string;
}

export interface BookingPendingAction {
  readonly actionId: string;
  readonly summary: string;
  readonly expiresAt: string;
}

export interface BookingChatRequest {
  readonly conversationId: string | null;
  readonly message: string;
}

export interface BookingChatResponse {
  readonly conversationId: string;
  readonly reply: string;
  readonly options: readonly BookingSlotOption[];
  readonly pendingAction: BookingPendingAction | null;
}

export type BookingConfirmResponse =
  | { readonly status: 'done'; readonly result: Record<string, unknown> }
  | { readonly status: 'conflict'; readonly options: readonly BookingSlotOption[] };

/** A Problem Details error that also carries AI extensions (retrieval-only citations, booking fallback, or conflict options). */
export class AiProblem extends ApiError {
  readonly mode?: string;
  readonly citations: readonly Citation[];
  readonly fallback?: BookingFallback;
  readonly options?: readonly BookingSlotOption[];

  constructor(
    base: ApiError,
    mode: string | undefined,
    citations: readonly Citation[],
    fallback?: BookingFallback,
    options?: readonly BookingSlotOption[],
  ) {
    super(base.status, base.code, base.message, base.traceId);
    this.mode = mode;
    this.citations = citations;
    this.fallback = fallback;
    this.options = options;
  }
}

// ---------------------------------------------------------------------------------------------------------------
// Transport
// ---------------------------------------------------------------------------------------------------------------

export interface AiFetchOptions {
  readonly method?: 'GET' | 'POST' | 'PUT';
  readonly accept?: string;
  /** JSON body, or FormData for an upload (the browser sets the multipart boundary itself). */
  readonly body?: unknown;
  /** Extra request headers such as Idempotency-Key. */
  readonly headers?: Readonly<Record<string, string>>;
  readonly signal?: AbortSignal;
}

async function aiSend(path: string, o: AiFetchOptions, token: string | undefined): Promise<Response> {
  const headers: Record<string, string> = {
    Accept: o.accept ?? 'application/json',
    'Accept-Language': currentLang(),
  };
  if (o.headers) Object.assign(headers, o.headers);
  if (token) headers['Authorization'] = `Bearer ${token}`;
  let body: BodyInit | undefined;
  if (o.body instanceof FormData) {
    body = o.body;
  } else if (o.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(o.body);
  }
  try {
    return await fetch(`${getConfig().apiBase}${path}`, { method: o.method ?? 'GET', headers, body, signal: o.signal });
  } catch (e) {
    if ((e as Error).name === 'AbortError') throw e;
    throw new NetworkError();
  }
}

/** Send a request and return the successful Response (body not yet read); throws `ApiError` otherwise. */
export async function aiFetch(path: string, o: AiFetchOptions = {}): Promise<Response> {
  let res = await aiSend(path, o, await accessToken());
  if (res.status === 401 && !o.signal?.aborted) {
    const renewed = await renewAccessToken();
    if (renewed) res = await aiSend(path, o, renewed);
    else await onSessionExpired();
  }
  if (!res.ok) throw await problemOf(res);
  return res;
}

async function problemOf(res: Response): Promise<ApiError> {
  const traceId = res.headers.get('X-Request-Id') ?? undefined;
  let json: unknown;
  try {
    json = JSON.parse(await res.text());
  } catch {
    json = undefined;
  }
  const p = (json && typeof json === 'object' ? json : {}) as {
    code?: string;
    detail?: string;
    title?: string;
    mode?: string;
    citations?: Citation[];
    fallback?: BookingFallback;
    options?: BookingSlotOption[];
  };
  const err = new ApiError(res.status, p.code ?? `http-${res.status}`, p.detail ?? p.title ?? res.statusText, traceId);
  return p.mode || p.citations || p.fallback || p.options
    ? new AiProblem(err, p.mode, p.citations ?? [], p.fallback, p.options)
    : err;
}

// ---------------------------------------------------------------------------------------------------------------
// SSE
// ---------------------------------------------------------------------------------------------------------------

export interface SseMessage {
  readonly event: string;
  readonly data: string;
}

/** Parse a `text/event-stream` body into messages (handles chunk boundaries, CRLF, multi-line data, comments). */
export async function* readSse(body: ReadableStream<Uint8Array>): AsyncGenerator<SseMessage> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const parse = (block: string): SseMessage | undefined => {
    let event = 'message';
    const data: string[] = [];
    for (const line of block.split('\n')) {
      if (line.startsWith(':')) continue;
      const i = line.indexOf(':');
      const field = i < 0 ? line : line.slice(0, i);
      const value = i < 0 ? '' : line.slice(i + 1).replace(/^ /, '');
      if (field === 'event') event = value;
      else if (field === 'data') data.push(value);
    }
    return data.length > 0 ? { event, data: data.join('\n') } : undefined;
  };
  try {
    for (;;) {
      const { value, done } = await reader.read();
      buffer += decoder.decode(value, { stream: !done }).replace(/\r\n?/g, '\n');
      let cut = buffer.indexOf('\n\n');
      while (cut >= 0) {
        const msg = parse(buffer.slice(0, cut));
        buffer = buffer.slice(cut + 2);
        if (msg) yield msg;
        cut = buffer.indexOf('\n\n');
      }
      if (done) break;
    }
    const rest = parse(buffer);
    if (rest) yield rest;
  } finally {
    reader.releaseLock();
  }
}

function json<T>(text: string): T | undefined {
  try {
    return JSON.parse(text) as T;
  } catch {
    return undefined;
  }
}

/**
 * AI1: ask the knowledge assistant and stream the answer. Yields `token`, `reset`, `citations` and `done` events in
 * the order the server sends them. An `error` event (or an HTTP error before the stream starts) throws an `ApiError`
 * with the Problem Details `code`, so ai-unavailable and ai-budget-exceeded reach `ProblemAlert` like any other error.
 * If the server answers with plain JSON instead of a stream, the same events are produced from it.
 * A stream that closes without `done` or `error` throws a `NetworkError`, unless `signal` was aborted (the user stopped it).
 */
export async function* askStream(req: AskRequest, signal?: AbortSignal): AsyncGenerator<AskEvent> {
  const res = await aiFetch('/api/v1/ai/assistant/ask', {
    method: 'POST',
    accept: 'text/event-stream',
    body: req,
    signal,
  });
  const type = res.headers.get('Content-Type') ?? '';
  if (!type.includes('text/event-stream') || !res.body) {
    const full = json<AskDone & { answer: string; citations: Citation[] }>(await res.text());
    if (!full) throw new ApiError(res.status, 'invalid-response', res.statusText);
    const { answer, citations, ...done } = full;
    if (answer) yield { type: 'token', text: answer };
    yield { type: 'citations', citations: citations ?? [] };
    yield { type: 'done', ...done };
    return;
  }
  try {
    for await (const m of readSse(res.body)) {
      if (m.event === 'token') {
        const d = json<{ text?: string }>(m.data);
        if (d?.text) yield { type: 'token', text: d.text };
      } else if (m.event === 'reset') {
        yield { type: 'reset' };
      } else if (m.event === 'citations') {
        yield { type: 'citations', citations: json<Citation[]>(m.data) ?? [] };
      } else if (m.event === 'done') {
        yield { type: 'done', ...(json<AskDone>(m.data) as AskDone) };
        return;
      } else if (m.event === 'error') {
        const d = json<{ code?: string; detail?: string; title?: string }>(m.data) ?? {};
        throw new ApiError(res.status, d.code ?? 'ai-unavailable', d.detail ?? d.title ?? 'error');
      }
    }
  } catch (e) {
    if (e instanceof ApiError || (e as Error).name === 'AbortError') throw e;
    throw new NetworkError(); // the connection broke in the middle of the stream
  }
  // The stream closed without `done` or `error`. The server ends every answer with one of them (api_assistant.py), so
  // this is a broken connection (for example a pod that stopped mid-answer), not an answer. Only the user's stop may end
  // it quietly: the caller then shows the stopped state.
  if (!signal?.aborted) throw new NetworkError();
}

// ---------------------------------------------------------------------------------------------------------------
// AI2, AI3
// ---------------------------------------------------------------------------------------------------------------

/**
 * AI2: rate an answer. The first rating is a POST (409 when the message was already rated); `replace` sends the PUT
 * that changes an existing rating.
 */
export async function sendFeedback(
  messageId: string,
  rating: 'up' | 'down',
  replace = false,
  comment?: string,
): Promise<void> {
  await apiRequest<void>(`/api/v1/ai/messages/${encodeURIComponent(messageId)}/feedback`, {
    method: replace ? 'PUT' : 'POST',
    body: comment ? { rating, comment } : { rating },
  });
}

export async function listConversations(): Promise<ConversationSummary[]> {
  const { data } = await apiRequest<{ items: ConversationSummary[] }>('/api/v1/ai/conversations?kind=assistant');
  return data.items;
}

export async function getConversation(id: string): Promise<Conversation> {
  const { data } = await apiRequest<Conversation>(`/api/v1/ai/conversations/${encodeURIComponent(id)}`);
  return data;
}

// ---------------------------------------------------------------------------------------------------------------
// AI4: patient record summary
// ---------------------------------------------------------------------------------------------------------------

export const SUMMARY_SECTIONS = ['chronicConditions', 'allergies', 'recentVisits', 'abnormalResults'] as const;

export type SummarySection = (typeof SUMMARY_SECTIONS)[number];

export interface PatientSummaryItem {
  readonly text: string;
  readonly sources: readonly string[];
  readonly time?: string;
}

export interface PatientAiSummaryResult {
  readonly generatedAt: string;
  readonly label: string;
  readonly mode?: 'ai' | 'structured-timeline';
  readonly sections: Readonly<Record<SummarySection, readonly PatientSummaryItem[]>>;
  readonly model?: {
    readonly provider: string;
    readonly name: string;
    readonly fallbackLevel: number;
  };
  readonly dataVersion?: string;
  readonly droppedItems?: number;
  readonly promptVersion?: string;
}

export interface PatientAiSummaryRequest {
  readonly scope?: {
    readonly from?: string;
  };
}

/** AI4: summarize a patient record using the doctor's current permissions. */
export async function summarizePatient(
  patientId: string,
  idempotencyKey: string,
  body: PatientAiSummaryRequest = {},
  signal?: AbortSignal,
): Promise<PatientAiSummaryResult> {
  const { data } = await apiRequest<PatientAiSummaryResult>(
    `/api/v1/ai/patients/${encodeURIComponent(patientId)}/summary`,
    {
      method: 'POST',
      body,
      idempotencyKey,
      signal,
    },
  );
  return data;
}

// ---------------------------------------------------------------------------------------------------------------
// AI7, AI8: booking chatbot (12 §5, US-062)
// ---------------------------------------------------------------------------------------------------------------

/** AI7: send a turn to the patient booking chatbot. Throws AiProblem with `fallback` on 503 ai-unavailable. */
export async function sendBookingChat(body: BookingChatRequest, signal?: AbortSignal): Promise<BookingChatResponse> {
  const res = await aiFetch('/api/v1/ai/booking/chat', {
    method: 'POST',
    body,
    signal,
  });
  return (await res.json()) as BookingChatResponse;
}

/**
 * AI8: confirm a pending booking or cancellation proposed by AI7.
 * Sends `Idempotency-Key` so retries never create duplicate bookings.
 */
export async function confirmBookingAction(
  actionId: string,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<BookingConfirmResponse> {
  const res = await aiFetch(`/api/v1/ai/booking/actions/${encodeURIComponent(actionId)}/confirm`, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    signal,
  });
  return (await res.json()) as BookingConfirmResponse;
}

// ---------------------------------------------------------------------------------------------------------------
// AI9: knowledge base management
// ---------------------------------------------------------------------------------------------------------------

/** Lifecycle of a document: draft → approved → indexed → retired (replacing the file goes back to draft). */
export type KbStatus = 'draft' | 'approved' | 'indexed' | 'retired';

export interface KbDocument {
  readonly id: string;
  readonly title: string;
  readonly source: string;
  readonly department: string;
  readonly allowedRoles: readonly string[];
  readonly version: number;
  readonly status: KbStatus;
  readonly indexedVersion?: number | null;
  readonly contentType?: string;
  readonly sizeBytes?: number;
  readonly chunkCount?: number | null;
  /** Set when indexing failed; the document stays `approved` and the service raises an alert. */
  readonly indexError?: string | null;
  readonly createdAt?: string;
  readonly updatedAt?: string;
  readonly approvedAt?: string;
  readonly indexedAt?: string;
}

export interface NewKbDocument {
  readonly title: string;
  readonly source: string;
  readonly department: string;
  readonly allowedRoles: readonly string[];
  readonly file: File;
}

/** File limit of AI9 (PDF, DOCX or Markdown, at most 30 MB). */
export const KB_MAX_BYTES = 30 * 1024 * 1024;
export const KB_ACCEPT = '.pdf,.docx,.md,application/pdf,text/markdown';

export async function listKbDocuments(status?: KbStatus): Promise<KbDocument[]> {
  const { data } = await apiRequest<{ items: KbDocument[] }>(
    `/api/v1/ai/kb/documents${status ? `?status=${status}` : ''}`,
  );
  return data.items;
}

export async function uploadKbDocument(doc: NewKbDocument): Promise<KbDocument> {
  const form = new FormData();
  form.set('title', doc.title);
  form.set('source', doc.source);
  form.set('department', doc.department);
  doc.allowedRoles.forEach((r) => form.append('allowedRoles', r));
  form.set('file', doc.file, doc.file.name);
  const res = await aiFetch('/api/v1/ai/kb/documents', { method: 'POST', body: form });
  return (await res.json()) as KbDocument;
}

/** Replace the file: version + 1, the document goes back to `draft` and needs a new approval. */
export async function replaceKbFile(id: string, file: File): Promise<KbDocument> {
  const form = new FormData();
  form.set('file', file, file.name);
  const res = await aiFetch(`/api/v1/ai/kb/documents/${encodeURIComponent(id)}`, { method: 'PUT', body: form });
  return (await res.json()) as KbDocument;
}

export async function approveKbDocument(id: string): Promise<KbDocument> {
  const { data } = await apiRequest<KbDocument>(`/api/v1/ai/kb/documents/${encodeURIComponent(id)}/approve`, {
    method: 'POST',
  });
  return data;
}

/** "Remove": takes the document out of the index and keeps the record (status `retired`). */
export async function retireKbDocument(id: string): Promise<KbDocument> {
  const { data } = await apiRequest<KbDocument>(`/api/v1/ai/kb/documents/${encodeURIComponent(id)}/retire`, {
    method: 'POST',
  });
  return data;
}

export interface KbDocumentBlock {
  readonly index: number;
  readonly section: string;
  readonly page: number;
  readonly text: string;
}

export interface KbDocumentContent extends KbDocument {
  readonly blocks: readonly KbDocumentBlock[];
}

export async function getKbDocumentContent(id: string): Promise<KbDocumentContent> {
  const { data } = await apiRequest<KbDocumentContent>(`/api/v1/ai/kb/documents/${encodeURIComponent(id)}/content`);
  return data;
}

// ---------------------------------------------------------------------------------------------------------------
// AI10: usage and cost
// ---------------------------------------------------------------------------------------------------------------

export type UsageGroup = 'task' | 'model' | 'day';

export interface UsageRow {
  readonly key: string;
  readonly requests: number;
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly costUsd: number;
  readonly fallbackRate: number;
}

export async function getUsage(params: { from?: string; to?: string; groupBy: UsageGroup }): Promise<UsageRow[]> {
  const qs = new URLSearchParams({ groupBy: params.groupBy });
  if (params.from) qs.set('from', params.from);
  if (params.to) qs.set('to', params.to);
  const { data } = await apiRequest<{ items: UsageRow[] }>(`/api/v1/ai/usage?${qs.toString()}`);
  return data.items;
}

/**
 * The daily token budget and its alert threshold. AI10 does not return them, so they mirror the documented defaults
 * (06-data-ai.md: `budget: { dailyTokenLimit: 2000000, alertAtPercent: 80 }`); change here if the environment differs.
 */
export const DAILY_TOKEN_LIMIT = 2_000_000;
export const BUDGET_ALERT_AT = 0.8;

export type ExtractionStatus = 'needs-review' | 'accepted' | 'rejected' | 'failed';
export interface ExtractionSummary {
  id: string;
  documentId: string;
  patientId: string;
  status: ExtractionStatus;
  docType: string | null;
  /** null when no score was measured (not extracted yet, or nothing could be read). */
  overallConfidence: number | null;
  suggestedAccept: boolean;
  createdAt: string | null;
}
export interface ExtractionField {
  name: string;
  value: unknown;
  unit: string | null;
  confidence: number;
  page: number;
  bbox: [number, number, number, number] | null;
}
export interface ExtractionReview {
  reviewedBy: string | null;
  reviewedAt: string | null;
  decision: string;
  editedFields: string[];
  createdObservationIds: string[];
}
export interface ExtractionDetail extends ExtractionSummary {
  fields: ExtractionField[];
  ocr: { engine: string | null; pages: number | null } | null;
  review: ExtractionReview | null;
}
export interface ReviewExtractionInput {
  decision: 'accepted' | 'rejected';
  fields: { name: string; value: unknown; unit: string | null }[];
  encounterId?: string;
}
export async function listExtractions(params: {
  status: ExtractionStatus;
  patient?: string;
  cursor?: string;
  limit?: number;
}) {
  const qs = new URLSearchParams({ status: params.status, limit: String(params.limit ?? 20) });
  if (params.patient) qs.set('patient', params.patient);
  if (params.cursor) qs.set('cursor', params.cursor);
  return (await apiRequest<{ items: ExtractionSummary[]; nextCursor: string | null }>(`/api/v1/ai/extractions?${qs}`))
    .data;
}
export async function getExtractionDetail(id: string) {
  return (await apiRequest<ExtractionDetail>(`/api/v1/ai/extractions/${encodeURIComponent(id)}`)).data;
}
export async function reviewExtraction(id: string, body: ReviewExtractionInput, idempotencyKey: string) {
  return (
    await apiRequest<{ id: string; status: ExtractionStatus; review: ExtractionReview }>(
      `/api/v1/ai/extractions/${encodeURIComponent(id)}/review`,
      { method: 'POST', body, idempotencyKey },
    )
  ).data;
}
