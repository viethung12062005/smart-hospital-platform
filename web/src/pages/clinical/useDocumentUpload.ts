import { useRef, useState } from 'react';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { completeUpload, putFile, sha256Hex, startUpload, StorageError, type UploadInput } from '@/api/documents';

export type UploadPhase = 'idle' | 'preparing' | 'uploading' | 'confirming';

interface Attempt {
  readonly input: UploadInput;
  readonly key: string;
  /** D2 was sent and its answer never arrived. */
  confirmUnknown: boolean;
}

/**
 * The two-step upload (D1, PUT to storage, D2). The upload link lives 10 minutes: when the storage refuses it, a new
 * link is asked for once with the same Idempotency-Key, which keeps the same document. Trying again after a lost
 * connection also keeps the key, so one click never creates two documents.
 */
export function useDocumentUpload(onDone: (documentId: string) => void) {
  const [phase, setPhase] = useState<UploadPhase>('idle');
  const [percent, setPercent] = useState(0);
  const [error, setError] = useState<unknown>(null);
  const attempt = useRef<Attempt | null>(null);
  const abort = useRef<AbortController | null>(null);

  async function run(input: UploadInput): Promise<void> {
    const controller = new AbortController();
    const { signal } = controller;
    abort.current = controller;
    const last = attempt.current;
    const same =
      last !== null &&
      last.input.file === input.file &&
      last.input.type === input.type &&
      last.input.title === input.title &&
      last.input.patientId === input.patientId;
    const current: Attempt = same ? last : { input, key: newIdempotencyKey(), confirmUnknown: false };
    attempt.current = current;
    setError(null);
    setPercent(0);
    setPhase('preparing');
    try {
      const sha256 = await sha256Hex(input.file);
      let signed = await startUpload(input, sha256, current.key, signal);
      const send = () => {
        setPercent(0);
        setPhase('uploading');
        return putFile(signed.upload, input.file, setPercent, signal);
      };
      // after a lost D2 answer the file is already there, and its link may no longer accept it
      if (!current.confirmUnknown) {
        try {
          await send();
        } catch (e) {
          if (!(e instanceof StorageError) || (e.status !== 401 && e.status !== 403)) throw e;
          signed = await startUpload(input, sha256, current.key, signal);
          await send();
        }
      }
      setPhase('confirming');
      await confirm(current, signed.uploadId, signal);
      attempt.current = null;
      onDone(signed.documentId);
    } catch (e) {
      if (signal.aborted) return;
      // refused: the next attempt is a new request
      if (isClientError(e)) attempt.current = null;
      setError(e);
    } finally {
      if (abort.current === controller) {
        abort.current = null;
        setPhase('idle');
      }
    }
  }

  return {
    phase,
    percent,
    error,
    busy: phase !== 'idle',
    upload: (input: UploadInput) => void run(input),
    /** Stop and forget this upload. The server removes an unfinished one by itself. */
    cancel: () => {
      abort.current?.abort();
      abort.current = null;
      attempt.current = null;
      setPhase('idle');
      setError(null);
    },
  };
}

async function confirm(current: Attempt, uploadId: string, signal: AbortSignal): Promise<void> {
  const retried = current.confirmUnknown;
  try {
    current.confirmUnknown = true;
    await completeUpload(uploadId, signal);
  } catch (e) {
    // the earlier D2 did arrive, so its session is closed: the document is being scanned
    if (retried && e instanceof ApiError && e.code === 'invalid-state-transition') return;
    if (isClientError(e)) current.confirmUnknown = false;
    throw e;
  }
}
