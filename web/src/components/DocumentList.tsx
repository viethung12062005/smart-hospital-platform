import { Alert, Anchor, Button, Group, Modal, Stack, Text } from '@mantine/core';
import type { DocumentReference } from '@medplum/fhirtypes';
import { IconDownload, IconExternalLink, IconEye, IconFileText, IconSend } from '@tabler/icons-react';
import { useMutation } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  documentState,
  fetchDocumentBlob,
  getDownloadLink,
  isSameOriginPath,
  StorageError,
  type DownloadLink,
} from '@/api/documents';
import { conceptText } from '@/api/fhir';
import { vnDateTime, vnTime } from '@/api/vnTime';
import { Loading, ProblemAlert } from './ui';

const CHIP = { scanning: 'info', available: 'ok', 'entered-in-error': 'muted' } as const;

/** Documents, newest first, each with its state and, once it may be opened, a 5-minute link (D5). */
export function DocumentList(props: {
  readonly items: readonly DocumentReference[];
  readonly truncated?: boolean;
  /** Staff only: whether the patient can already see it. */
  readonly released?: (d: DocumentReference) => boolean;
  readonly onRelease?: (d: DocumentReference) => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      {props.truncated && (
        <Alert color="orange" mb="sm" styles={{ message: { color: 'var(--mantine-color-text)' } }}>
          {t('documents.truncated', { count: props.items.length })}
        </Alert>
      )}
      <Stack component="ul" gap={0} p={0} m={0} style={{ listStyle: 'none' }}>
        {props.items.map((d, index) => (
          <DocumentRow
            key={d.id}
            document={d}
            isLast={index === props.items.length - 1}
            released={props.released?.(d)}
            onRelease={props.onRelease && (() => props.onRelease?.(d))}
          />
        ))}
      </Stack>
    </>
  );
}

function DocumentRow(props: {
  readonly document: DocumentReference;
  readonly isLast?: boolean;
  readonly released: boolean | undefined;
  readonly onRelease: (() => void) | undefined;
}) {
  const { t } = useTranslation();
  const d = props.document;
  const state = documentState(d);
  const code = d.type?.coding?.[0]?.code;
  const typeName = code ? t(`documents.types.${code}`, { defaultValue: conceptText(d.type) }) : conceptText(d.type);
  const name = d.description ?? typeName;
  return (
    <li
      style={{
        padding: '12px 0',
        borderBottom: props.isLast ? 'none' : '1px solid var(--shp-hair)',
      }}
    >
      <Group justify="space-between" align="center" gap="sm" wrap="wrap">
        <Group gap="sm" align="flex-start" wrap="nowrap">
          <div
            aria-hidden
            style={{
              width: 36,
              height: 36,
              borderRadius: 8,
              background: 'var(--shp-teal-soft)',
              color: 'var(--shp-teal-d)',
              display: 'grid',
              placeItems: 'center',
              flex: 'none',
            }}
          >
            <IconFileText size={18} />
          </div>
          <div>
            <Text size="sm" fw={600}>
              {name}
            </Text>
            <Text size="xs" style={{ color: 'var(--shp-muted)', marginTop: 2 }}>
              {[typeName, vnDateTime(d.date)].filter(Boolean).join(' · ')}
            </Text>
            <Group gap={6} mt={6}>
              {/* a patient's list only holds documents they may open, so "available" would say nothing */}
              {(props.released !== undefined || state !== 'available') && (
                <span className={`shp-chip shp-chip--${CHIP[state]}`}>
                  <span className="dot" />
                  {t(`documents.state.${state}`)}
                </span>
              )}
              {props.released && state === 'available' && (
                <span className="shp-chip shp-chip--info">
                  <span className="dot" />
                  {t('documents.released')}
                </span>
              )}
            </Group>
          </div>
        </Group>
        {state === 'available' && (
          <Group gap="xs" align="flex-start">
            {props.onRelease && !props.released && (
              <Button
                size="xs"
                variant="default"
                leftSection={<IconSend size={14} />}
                aria-label={t('documents.releaseOf', { name })}
                onClick={props.onRelease}
              >
                {t('documents.release')}
              </Button>
            )}
            <DocumentLink documentId={d.id ?? ''} name={name} />
          </Group>
        )}
      </Group>
    </li>
  );
}

const isLive = (link: DownloadLink) => Date.parse(link.expiresAt) > Date.now();

/**
 * Opens a document (AC-05.2): asks for a link only when the user wants the file, because every link is audited, and
 * views it directly without forcing a download to disk, plus offers an inline preview modal right on the page.
 */
function DocumentLink({ documentId, name }: { readonly documentId: string; readonly name: string }) {
  const { t } = useTranslation();
  const [expired, setExpired] = useState(false);
  const [previewOpen, setPreviewOpen] = useState(false);
  const mountedRef = useRef(true);
  const abortRef = useRef<AbortController>();
  const blobUrlRef = useRef<string>();
  const revokeCurrentBlob = () => {
    if (blobUrlRef.current && typeof URL.revokeObjectURL === 'function') {
      URL.revokeObjectURL(blobUrlRef.current);
    }
    blobUrlRef.current = undefined;
  };
  const link = useMutation({
    mutationFn: async (_mode: 'tab' | 'inline') => {
      abortRef.current?.abort();
      const controller = new AbortController();
      abortRef.current = controller;
      const throwIfInactive = () => {
        if (!mountedRef.current || controller.signal.aborted || abortRef.current !== controller) {
          throw new DOMException('Aborted', 'AbortError');
        }
      };

      throwIfInactive();
      const l = await getDownloadLink(documentId, controller.signal);
      throwIfInactive();
      if (!isSameOriginPath(l.url)) {
        if (!/^https?:\/\//i.test(l.url) && !l.url.startsWith('blob:')) {
          throw new StorageError(400);
        }
        revokeCurrentBlob();
        return l;
      }
      const blob = await fetchDocumentBlob(l.url, l.contentType, controller.signal);
      throwIfInactive();
      revokeCurrentBlob();
      if (typeof URL.createObjectURL === 'function') {
        const objectUrl = URL.createObjectURL(blob);
        blobUrlRef.current = objectUrl;
        return { ...l, url: objectUrl };
      }
      return l;
    },
    onSuccess: (l, mode) => {
      if (!mountedRef.current) return;
      setExpired(false);
      if (mode === 'inline') {
        setPreviewOpen(true);
      } else {
        openLink(l);
      }
    },
  });
  const currentUrl = link.data?.url;
  const expiresAt = link.data?.expiresAt;
  const displayError = (link.error as Error | null)?.name === 'AbortError' ? null : link.error;

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      abortRef.current?.abort();
      abortRef.current = undefined;
      revokeCurrentBlob();
    };
  }, []);

  useEffect(() => {
    if (!expiresAt) return;
    const parsed = Date.parse(expiresAt);
    const remainingMs = Number.isFinite(parsed) ? Math.min(2_147_483_647, Math.max(0, parsed - Date.now())) : 300_000;
    const timer = setTimeout(() => {
      revokeCurrentBlob();
      if (mountedRef.current) {
        setExpired(true);
        setPreviewOpen(false);
      }
    }, remainingMs);
    return () => clearTimeout(timer);
  }, [currentUrl, expiresAt]);

  const activeLink = link.data && !expired ? link.data : undefined;
  const isImage = activeLink?.contentType?.toLowerCase().startsWith('image/') ?? false;

  function handleInlineView() {
    if (activeLink && isLive(activeLink)) {
      setPreviewOpen(true);
      return;
    }
    link.mutate('inline');
  }

  return (
    <div>
      {activeLink ? (
        <Group gap={6} align="center" wrap="wrap">
          <Button size="xs" variant="light" leftSection={<IconEye size={14} />} onClick={handleInlineView}>
            Xem trực tiếp
          </Button>
          <Anchor
            size="sm"
            href={activeLink.url}
            target="_blank"
            rel="noopener noreferrer"
            aria-label={t('documents.openAgainOf', { name })}
            onClick={(e) => {
              if (!isLive(activeLink)) {
                e.preventDefault();
                revokeCurrentBlob();
                setExpired(true);
              }
            }}
          >
            {t('documents.openAgain')}
          </Anchor>
          <Text size="xs" style={{ color: 'var(--shp-muted)' }}>
            ({t('documents.linkUntil', { time: vnTime(activeLink.expiresAt) })})
          </Text>
        </Group>
      ) : (
        <Group gap={6} wrap="nowrap">
          <Button
            size="xs"
            variant="light"
            leftSection={<IconEye size={14} />}
            loading={link.isPending && link.variables === 'inline'}
            onClick={handleInlineView}
          >
            Xem trực tiếp
          </Button>
          <Button
            size="xs"
            leftSection={<IconExternalLink size={14} />}
            loading={link.isPending && link.variables === 'tab'}
            aria-label={t(expired ? 'documents.newLinkOf' : 'documents.openOf', { name })}
            onClick={() => link.mutate('tab')}
          >
            {t(expired ? 'documents.newLink' : 'documents.open')}
          </Button>
        </Group>
      )}
      {expired && (
        <Text size="xs" mt={4} role="status">
          {t('documents.linkExpired')}
        </Text>
      )}
      <ProblemAlert error={displayError} messages={{ 'invalid-state-transition': t('documents.notAvailable') }} />

      <Modal
        opened={previewOpen && Boolean(activeLink)}
        onClose={() => setPreviewOpen(false)}
        title={
          <Text fw={700} size="md">
            {name}
          </Text>
        }
        size="80rem"
        closeButtonProps={{ 'aria-label': t('common.close') }}
      >
        {!activeLink ? (
          <Loading />
        ) : (
          <Stack gap="sm">
            <Group justify="flex-end" gap="xs">
              <Button
                component="a"
                href={activeLink.url}
                target="_blank"
                rel="noopener noreferrer"
                size="xs"
                variant="light"
                leftSection={<IconExternalLink size={14} />}
              >
                Mở trong tab mới
              </Button>
              <Button
                component="a"
                href={activeLink.url}
                download={activeLink.fileName || 'tai-lieu-y-te'}
                size="xs"
                variant="default"
                leftSection={<IconDownload size={14} />}
              >
                Tải xuống máy
              </Button>
            </Group>
            <div
              style={{
                border: '1px solid var(--shp-hair)',
                borderRadius: 8,
                background: '#f3f5f6',
                overflow: 'auto',
                maxHeight: '74vh',
                display: 'flex',
                justifyContent: 'center',
              }}
            >
              {isImage ? (
                <img src={activeLink.url} alt={name} style={{ maxWidth: '100%', height: 'auto', display: 'block' }} />
              ) : (
                <iframe
                  src={activeLink.url}
                  title={name}
                  style={{ width: '100%', height: '72vh', border: 0, display: 'block' }}
                />
              )}
            </div>
          </Stack>
        )}
      </Modal>
    </div>
  );
}

/** Opens the document directly in a new browser tab for viewing (never forces a disk download). */
function openLink(link: DownloadLink): void {
  const a = document.createElement('a');
  a.href = link.url;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  a.click();
}
