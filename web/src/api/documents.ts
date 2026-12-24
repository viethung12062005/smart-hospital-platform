import type { Bundle, DocumentReference } from '@medplum/fhirtypes';
import { accessToken, onSessionExpired, renewAccessToken } from '@/auth/session';
import { getConfig } from '@/config';
import { currentLang } from '@/i18n';
import { apiRequest, bundleEntries, NetworkError } from './client';

/** Documents (docs/03-architecture/detailed-design/10-api-document.md): D1–D6. Files never pass through the API. */

export const MAX_DOCUMENT_BYTES = 20 * 1024 * 1024;
export const DOCUMENT_MIME_TYPES: readonly string[] = ['application/pdf', 'image/jpeg', 'image/png'];

const RELEASED_URL = 'https://shp.example.org/fhir/StructureDefinition/released-to-patient';
const PAGE_SIZE = 100;
const MAX_PAGES = 5;

export interface UploadInput {
  readonly patientId: string;
  readonly type: string;
  readonly title: string;
  readonly file: File;
}

interface SignedUpload {
  readonly uploadId: string;
  readonly documentId: string;
  readonly upload: {
    readonly method: 'PUT';
    readonly url: string;
    readonly headers: Readonly<Record<string, string>>;
    readonly expiresAt: string;
  };
}

export interface DownloadLink {
  readonly url: string;
  readonly expiresAt: string;
  readonly fileName: string;
  readonly contentType: string;
}

/** The storage refused the file (not our API): the link expired, or the request did not match what was signed. */
export class StorageError extends Error {
  readonly status: number;

  constructor(status: number) {
    super(`storage-${status}`);
    this.name = 'StorageError';
    this.status = status;
  }
}

/** Why a file cannot be uploaded, checked before anything is sent (AC-05.1; the server checks again). */
export function fileProblem(file: File): 'type' | 'size' | 'empty' | undefined {
  if (!DOCUMENT_MIME_TYPES.includes(file.type)) return 'type';
  if (file.size === 0) return 'empty';
  if (file.size > MAX_DOCUMENT_BYTES) return 'size';
  return undefined;
}

export async function sha256Hex(file: Blob): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/** D1. The same key and input again return the same document with a fresh link. */
export async function startUpload(
  input: UploadInput,
  sha256: string,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<SignedUpload> {
  const { data } = await apiRequest<SignedUpload>('/api/v1/documents/uploads', {
    method: 'POST',
    body: {
      patientId: input.patientId,
      type: input.type,
      title: input.title,
      fileName: input.file.name,
      contentType: input.file.type,
      size: input.file.size,
      sha256,
    },
    idempotencyKey,
    signal,
  });
  return data;
}

/**
 * True only for same-origin path-absolute URLs (`/api/...`), never protocol-relative (`//...`)
 * or backslash-prefixed (`/\...`) URLs that browsers resolve to external origins.
 */
export function isSameOriginPath(url: string): boolean {
  return url.startsWith('/') && !url.startsWith('//') && !url.startsWith('/\\');
}

function isExternalHttpUrl(url: string): boolean {
  return /^https?:\/\//i.test(url);
}

function sameOriginTargetUrl(path: string): string {
  return `${getConfig().apiBase.replace(/\/+$/, '')}${path}`;
}

/**
 * PUT the file to the upload link. XMLHttpRequest is used because fetch reports no upload progress.
 * External presigned links carry no Authorization header; same-origin `/api/...` proxy links attach the Bearer token.
 */
export function putFile(
  upload: SignedUpload['upload'],
  file: File,
  onProgress: (percent: number) => void,
  signal?: AbortSignal,
): Promise<void> {
  const aborted = () => new DOMException('Aborted', 'AbortError');
  if (signal?.aborted) {
    return Promise.reject(aborted());
  }
  const sameOrigin = isSameOriginPath(upload.url);
  if (!sameOrigin && !isExternalHttpUrl(upload.url)) {
    return Promise.reject(new StorageError(400));
  }

  function sendOnce(targetUrl: string, token?: string): Promise<number> {
    return new Promise((resolve, reject) => {
      if (signal?.aborted) {
        reject(aborted());
        return;
      }
      const xhr = new XMLHttpRequest();
      xhr.open(upload.method, targetUrl);
      for (const [name, value] of Object.entries(upload.headers)) xhr.setRequestHeader(name, value);
      if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`);
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable && e.total > 0) onProgress(Math.round((e.loaded / e.total) * 100));
      };
      xhr.onload = () => resolve(xhr.status);
      xhr.onerror = () => reject(new NetworkError());
      xhr.onabort = () => reject(aborted());
      signal?.addEventListener('abort', () => xhr.abort(), { once: true });
      xhr.send(file);
    });
  }

  if (!sameOrigin) {
    return sendOnce(upload.url).then((status) => {
      if (status < 200 || status >= 300) throw new StorageError(status);
    });
  }

  return (async () => {
    const targetUrl = sameOriginTargetUrl(upload.url);
    let status = await sendOnce(targetUrl, await accessToken());
    if (status === 401 && !signal?.aborted) {
      const renewed = await renewAccessToken();
      if (renewed) status = await sendOnce(targetUrl, renewed);
      else await onSessionExpired();
    }
    if (status < 200 || status >= 300) throw new StorageError(status);
  })();
}

/**
 * Fetch document bytes into a typed Blob so same-origin `blob:` object URLs work under CSP + `COEP: require-corp`
 * and override `Content-Disposition: attachment` for inline preview. Same-origin `/...` paths send Bearer auth;
 * external `http(s)://` presigned URLs omit Authorization.
 */
export async function fetchDocumentBlob(url: string, contentType?: string, signal?: AbortSignal): Promise<Blob> {
  const aborted = () => new DOMException('Aborted', 'AbortError');
  if (signal?.aborted) {
    throw aborted();
  }
  const sameOrigin = isSameOriginPath(url);
  if (!sameOrigin && !isExternalHttpUrl(url)) {
    throw new StorageError(400);
  }
  const targetUrl = sameOrigin ? sameOriginTargetUrl(url) : url;

  async function send(token?: string): Promise<Response> {
    const headers: Record<string, string> = {};
    if (sameOrigin) {
      headers['Accept-Language'] = currentLang();
      if (token) headers['Authorization'] = `Bearer ${token}`;
    }
    try {
      return await fetch(targetUrl, {
        ...(Object.keys(headers).length > 0 ? { headers } : {}),
        cache: 'no-store',
        signal,
      });
    } catch (e) {
      if ((e as Error).name === 'AbortError') throw e;
      throw new NetworkError();
    }
  }

  let response: Response;
  if (sameOrigin) {
    response = await send(await accessToken());
    if (response.status === 401 && !signal?.aborted) {
      const renewed = await renewAccessToken();
      if (renewed) response = await send(renewed);
      else await onSessionExpired();
    }
  } else {
    response = await send();
  }

  if (!response.ok) {
    throw new StorageError(response.status);
  }

  const raw = await response.blob();
  if (signal?.aborted) {
    throw aborted();
  }
  const headerType = response.headers.get('content-type')?.split(';')[0]?.trim();
  const resolvedType = contentType || headerType || raw.type || 'application/pdf';
  return raw.type === resolvedType ? raw : raw.slice(0, raw.size, resolvedType);
}

/** D2: the file is there; the server checks size, hash and real type, then scans it. */
export async function completeUpload(uploadId: string, signal?: AbortSignal): Promise<void> {
  await apiRequest(`/api/v1/documents/uploads/${uploadId}/complete`, { method: 'POST', signal });
}

export interface DocumentList {
  readonly items: DocumentReference[];
  /** More documents exist than were read. */
  readonly truncated: boolean;
}

/**
 * D4, newest first. The server pages by id, oldest first, so every page is read before sorting. For a patient the
 * server ignores `patientId` and answers with their own released documents.
 */
export async function listDocuments(patientId: string): Promise<DocumentList> {
  const items: DocumentReference[] = [];
  let token: string | undefined;
  let pages = 0;
  do {
    const qs = new URLSearchParams({ patient: `Patient/${patientId}`, _count: String(PAGE_SIZE) });
    if (token) qs.set('_page_token', token);
    const { data } = await apiRequest<Bundle>(`/fhir/DocumentReference?${qs}`);
    items.push(...bundleEntries<DocumentReference>(data));
    const next = data.link?.find((l) => l.relation === 'next')?.url;
    token = next ? (new URL(next, window.location.origin).searchParams.get('_page_token') ?? undefined) : undefined;
    pages += 1;
  } while (token && pages < MAX_PAGES);
  items.sort((a, b) => (b.date ?? '').localeCompare(a.date ?? ''));
  return { items, truncated: token !== undefined };
}

/** D5: a link to this one file, valid for 5 minutes. Every call is audited, so ask only when the user wants the file. */
export async function getDownloadLink(documentId: string, signal?: AbortSignal): Promise<DownloadLink> {
  const { data } = await apiRequest<DownloadLink>(`/api/v1/documents/${documentId}/download-url`, {
    method: 'POST',
    signal,
  });
  return data;
}

/** D6: cannot be undone. */
export async function releaseDocument(documentId: string, note: string | undefined): Promise<void> {
  await apiRequest(`/api/v1/documents/${documentId}/release`, { method: 'POST', body: note ? { note } : {} });
}

export type DocumentState = 'scanning' | 'available' | 'entered-in-error';

/** No `content` until the scan has passed (10 §D2); the API does not say more than that. */
export function documentState(d: DocumentReference): DocumentState {
  if (d.status === 'entered-in-error') return 'entered-in-error';
  return d.content?.some((c) => c.attachment?.contentType) ? 'available' : 'scanning';
}

/** When the document was released to the patient (extension released-to-patient), if the server says so. */
export function isReleased(d: DocumentReference): boolean {
  return d.extension?.some((e) => e.url === RELEASED_URL) ?? false;
}
