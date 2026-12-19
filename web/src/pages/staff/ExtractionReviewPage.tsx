import { Alert, Badge, Button, Group, Select, Stack, TextInput } from '@mantine/core';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router-dom';
import {
  getExtractionDetail,
  listExtractions,
  reviewExtraction,
  type ExtractionField,
  type ExtractionStatus,
  type ReviewExtractionInput,
} from '@/api/ai';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { fetchDocumentBlob, getDownloadLink, isSameOriginPath } from '@/api/documents';
import { PageHeader, ProblemAlert } from '@/components/ui';

const statuses: ExtractionStatus[] = ['needs-review', 'accepted', 'rejected', 'failed'];

function normalizeBbox(
  bbox: [number, number, number, number] | null,
  imgSize: { width: number; height: number } | undefined,
): [number, number, number, number] | undefined {
  if (!bbox) return undefined;
  if (bbox.every((v) => v >= 0 && v <= 1)) return bbox;
  if (imgSize && imgSize.width > 0 && imgSize.height > 0) {
    return [bbox[0] / imgSize.width, bbox[1] / imgSize.height, bbox[2] / imgSize.width, bbox[3] / imgSize.height];
  }
  return undefined;
}
export function ExtractionReviewPage() {
  const { t } = useTranslation();
  const { id } = useParams();
  const client = useQueryClient();
  const [status, setStatus] = useState<ExtractionStatus>('needs-review');
  const [patient, setPatient] = useState('');
  const [cursor, setCursor] = useState<string>();
  const queue = useQuery({
    queryKey: ['extractions', status, patient, cursor],
    queryFn: () => listExtractions({ status, patient: patient.trim() || undefined, cursor }),
  });
  return (
    <div className="shp-page">
      <PageHeader title={t('extraction.title')} />
      <Stack gap="md">
        <Group align="end">
          <Select
            label={t('extraction.status')}
            value={status}
            data={statuses.map((value) => ({ value, label: t(`extraction.${value}`) }))}
            onChange={(v) => {
              if (v) setStatus(v as ExtractionStatus);
              setCursor(undefined);
            }}
            allowDeselect={false}
          />
          <TextInput
            label={t('extraction.patient')}
            value={patient}
            onChange={(e) => {
              setPatient(e.currentTarget.value);
              setCursor(undefined);
            }}
          />
        </Group>
        <ProblemAlert error={queue.error} />
        <ul>
          {queue.data?.items.map((item) => (
            <li key={item.id}>
              <Link to={`/staff/extractions/${encodeURIComponent(item.id)}`}>
                {item.docType ?? item.id} · {item.patientId}
              </Link>{' '}
              <Badge>{Math.round(item.overallConfidence * 100)}%</Badge>{' '}
              <Badge color={item.overallConfidence < 0.85 || !item.suggestedAccept ? 'orange' : 'teal'}>
                {t(
                  item.overallConfidence < 0.85 || !item.suggestedAccept
                    ? 'extraction.careful'
                    : 'extraction.suggested',
                )}
              </Badge>
            </li>
          ))}
        </ul>
        {queue.data?.nextCursor && (
          <Button onClick={() => setCursor(queue.data.nextCursor ?? undefined)}>{t('extraction.more')}</Button>
        )}
        {id && <Detail key={id} id={id} onDone={() => void client.invalidateQueries({ queryKey: ['extractions'] })} />}
      </Stack>
    </div>
  );
}
function Detail({ id, onDone }: { id: string; onDone: () => void }) {
  const detail = useQuery({ queryKey: ['extraction', id], queryFn: () => getExtractionDetail(id) });
  return (
    <>
      <ProblemAlert error={detail.error} />
      {detail.data && <ReviewForm key={`${id}:${detail.data.status}`} detail={detail.data} onDone={onDone} />}
    </>
  );
}
function ReviewForm({
  detail,
  onDone,
}: {
  detail: Awaited<ReturnType<typeof getExtractionDetail>>;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const [fields, setFields] = useState<ExtractionField[]>(detail.fields);
  const [encounter, setEncounter] = useState('');
  const [active, setActive] = useState<number>();
  const [activePage, setActivePage] = useState(1);
  const [failedUrl, setFailedUrl] = useState<string>();
  const [blobPreview, setBlobPreview] = useState<{ sourceUrl: string; objectUrl?: string }>();
  const [imgSize, setImgSize] = useState<{ url: string; width: number; height: number }>();
  const [error, setError] = useState<unknown>();
  const [result, setResult] = useState(detail.status);
  const [pending, setPending] = useState(false);
  const lock = useRef(false);
  const attempt = useRef<{ body: string; key: string }>();
  const preview = useQuery({
    queryKey: ['extraction-document', detail.documentId],
    queryFn: () => getDownloadLink(detail.documentId),
    retry: false,
    staleTime: 240000,
  });
  const totalPages = Math.max(1, detail.ocr?.pages ?? 1, ...fields.map((f) => f.page));
  const downloadUrl = preview.data?.url;
  const contentType = preview.data?.contentType;
  const needsBlobFetch = Boolean(downloadUrl && (isSameOriginPath(downloadUrl) || /^https?:\/\//i.test(downloadUrl)));

  useEffect(() => {
    if (!downloadUrl || !needsBlobFetch) {
      return;
    }
    const controller = new AbortController();
    let createdObjectUrl: string | undefined;
    fetchDocumentBlob(downloadUrl, contentType || 'application/pdf', controller.signal)
      .then((blob) => {
        if (controller.signal.aborted) return;
        if (typeof URL.createObjectURL === 'function') {
          createdObjectUrl = URL.createObjectURL(blob);
          setBlobPreview({ sourceUrl: downloadUrl, objectUrl: createdObjectUrl });
        } else {
          setBlobPreview({ sourceUrl: downloadUrl, objectUrl: downloadUrl });
        }
      })
      .catch(() => {
        if (controller.signal.aborted) return;
        setFailedUrl(downloadUrl);
        setBlobPreview({ sourceUrl: downloadUrl });
      });
    return () => {
      controller.abort();
      if (createdObjectUrl && typeof URL.revokeObjectURL === 'function') {
        URL.revokeObjectURL(createdObjectUrl);
      }
    };
  }, [downloadUrl, contentType, needsBlobFetch]);

  const isImage = contentType?.toLowerCase().startsWith('image/') ?? false;
  const loadFailed = Boolean(downloadUrl && failedUrl === downloadUrl);
  const isBlobLoading = Boolean(needsBlobFetch && !loadFailed && blobPreview?.sourceUrl !== downloadUrl);
  const previewUrl = needsBlobFetch
    ? blobPreview && blobPreview.sourceUrl === downloadUrl
      ? blobPreview.objectUrl
      : undefined
    : downloadUrl?.startsWith('blob:')
      ? downloadUrl
      : undefined;
  const activeImgSize = imgSize && imgSize.url === previewUrl ? imgSize : undefined;
  const pdfSrc = previewUrl ? `${previewUrl.split('#')[0]}#page=${activePage}` : undefined;
  const previewTitle = preview.data?.fileName || t('extraction.preview');
  function update(index: number, patch: Partial<ExtractionField>) {
    setFields((previous) => previous.map((f, i) => (i === index ? { ...f, ...patch } : f)));
  }
  async function submit(decision: 'accepted' | 'rejected') {
    if (lock.current) return;
    lock.current = true;
    setPending(true);
    setError(undefined);
    const body: ReviewExtractionInput = {
      decision,
      fields: fields.map(({ name, value, unit }) => ({ name, value, unit })),
      ...(encounter.trim() ? { encounterId: encounter.trim() } : {}),
    };
    const serialized = JSON.stringify(body);
    if (!attempt.current || attempt.current.body !== serialized)
      attempt.current = { body: serialized, key: newIdempotencyKey() };
    try {
      const response = await reviewExtraction(detail.id, body, attempt.current.key);
      setResult(response.status);
      onDone();
    } catch (e) {
      setError(e);
      if (isClientError(e)) attempt.current = undefined;
    } finally {
      lock.current = false;
      setPending(false);
    }
  }
  return (
    <section>
      <h2>{detail.docType ?? detail.id}</h2>
      <p>{t(`extraction.${result}`)}</p>
      {error instanceof ApiError && error.status === 422 ? (
        <Alert color="red" role="alert">
          {error.code}: {error.message}
        </Alert>
      ) : error instanceof ApiError && error.status === 409 ? (
        <Alert color="orange" role="alert">
          {t('extraction.conflict')}
        </Alert>
      ) : (
        <ProblemAlert error={error} />
      )}
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: '1rem' }}>
        <section style={{ flex: '1 1 320px', minWidth: 0 }}>
          <h3>{t('extraction.preview')}</h3>
          <Group mb="xs">
            <Button
              size="xs"
              variant="default"
              disabled={activePage <= 1}
              onClick={() => setActivePage((current) => Math.max(1, current - 1))}
            >
              {t('extraction.prevPage')}
            </Button>
            <span>
              {t('extraction.page')} {activePage} / {totalPages}
            </span>
            <Button
              size="xs"
              variant="default"
              disabled={activePage >= totalPages}
              onClick={() => setActivePage((current) => Math.min(totalPages, current + 1))}
            >
              {t('extraction.nextPage')}
            </Button>
          </Group>
          <div style={{ position: 'relative', aspectRatio: '3 / 4', background: '#f1f3f5', overflow: 'hidden' }}>
            {preview.isPending || (isBlobLoading && !loadFailed) ? (
              <p>{t('common.loading')}</p>
            ) : previewUrl && !loadFailed ? (
              isImage ? (
                <img
                  src={previewUrl}
                  alt={previewTitle}
                  onLoad={(e) =>
                    setImgSize({
                      url: previewUrl,
                      width: e.currentTarget.naturalWidth,
                      height: e.currentTarget.naturalHeight,
                    })
                  }
                  onError={() => downloadUrl && setFailedUrl(downloadUrl)}
                  style={{ width: '100%', height: '100%', objectFit: 'fill', display: 'block' }}
                />
              ) : (
                <iframe
                  key={pdfSrc}
                  src={pdfSrc}
                  title={previewTitle}
                  sandbox="allow-same-origin"
                  onError={() => downloadUrl && setFailedUrl(downloadUrl)}
                  style={{ width: '100%', height: '100%', border: 0, display: 'block' }}
                />
              )
            ) : (
              <p>
                {t('extraction.fallback')}{' '}
                {downloadUrl && /^https?:\/\//i.test(downloadUrl) && (
                  <a href={downloadUrl} target="_blank" rel="noreferrer">
                    {t('extraction.preview')}
                  </a>
                )}
              </p>
            )}
            <div style={{ position: 'absolute', inset: 0, pointerEvents: 'none', zIndex: 1 }}>
              {fields.map((field, index) => {
                const box = field.page === activePage ? normalizeBbox(field.bbox, activeImgSize) : undefined;
                return (
                  box && (
                    <button
                      key={index}
                      type="button"
                      aria-label={`${t('extraction.highlight')} ${field.name}`}
                      aria-pressed={active === index}
                      onFocus={() => setActive(index)}
                      onMouseEnter={() => setActive(index)}
                      onClick={() => setActive(index)}
                      style={{
                        position: 'absolute',
                        left: `${box[0] * 100}%`,
                        top: `${box[1] * 100}%`,
                        width: `${box[2] * 100}%`,
                        height: `${box[3] * 100}%`,
                        border: `2px solid ${active === index ? '#d9480f' : '#1971c2'}`,
                        background: active === index ? '#ff922b66' : '#339af033',
                        pointerEvents: 'auto',
                      }}
                    />
                  )
                );
              })}
            </div>
          </div>
        </section>
        <section style={{ flex: '1 1 320px' }}>
          <h3>{t('extraction.field')}</h3>
          <Stack>
            {fields.map((field, index) => (
              <div
                key={index}
                onClick={() => {
                  setActive(index);
                  setActivePage(field.page);
                }}
                onMouseEnter={() => {
                  setActive(index);
                  setActivePage(field.page);
                }}
                onFocus={() => {
                  setActive(index);
                  setActivePage(field.page);
                }}
                style={{
                  padding: '1rem',
                  border: field.confidence < 0.85 ? '2px solid #d9480f' : '1px solid #ced4da',
                  borderRadius: 8,
                  background: field.confidence < 0.85 ? '#fff4e6' : undefined,
                }}
              >
                <strong>{field.name}</strong>{' '}
                <Badge color={field.confidence < 0.85 ? 'orange' : 'teal'}>{Math.round(field.confidence * 100)}%</Badge>{' '}
                {field.confidence < 0.85 && <Badge color="orange">{t('extraction.low')}</Badge>}
                {totalPages > 1 && (
                  <>
                    {' '}
                    <Badge variant="light" color="gray">
                      {t('extraction.page')} {field.page}
                    </Badge>
                  </>
                )}
                <TextInput
                  label={`${t('extraction.value')} ${field.name}`}
                  value={String(field.value ?? '')}
                  onChange={(e) => update(index, { value: e.currentTarget.value })}
                  disabled={result !== 'needs-review'}
                />
                <TextInput
                  label={`${t('extraction.unit')} ${field.name}`}
                  value={field.unit ?? ''}
                  onChange={(e) => update(index, { unit: e.currentTarget.value || null })}
                  disabled={result !== 'needs-review'}
                />
              </div>
            ))}
          </Stack>
          <TextInput
            label={t('extraction.encounter')}
            value={encounter}
            onChange={(e) => setEncounter(e.currentTarget.value)}
            disabled={result !== 'needs-review'}
          />
          <Group mt="md">
            <Button disabled={pending || result !== 'needs-review'} onClick={() => void submit('accepted')}>
              {t('extraction.accept')}
            </Button>
            <Button
              color="red"
              variant="outline"
              disabled={pending || result !== 'needs-review'}
              onClick={() => void submit('rejected')}
            >
              {t('extraction.reject')}
            </Button>
          </Group>
        </section>
      </div>
    </section>
  );
}
