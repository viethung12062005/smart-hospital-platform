import { Alert, Anchor, Button, Group, Stack, Text } from '@mantine/core';
import type { DocumentReference } from '@medplum/fhirtypes';
import { IconDownload, IconFileText, IconSend } from '@tabler/icons-react';
import { useMutation } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { documentState, getDownloadLink, type DownloadLink } from '@/api/documents';
import { conceptText } from '@/api/fhir';
import { vnDateTime, vnTime } from '@/api/vnTime';
import { ProblemAlert } from './ui';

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
      <Stack component="ul" gap="md" p={0} m={0} style={{ listStyle: 'none' }}>
        {props.items.map((d) => (
          <DocumentRow
            key={d.id}
            document={d}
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
    <li>
      <Group justify="space-between" align="flex-start" gap="sm">
        <Group gap="sm" align="flex-start" wrap="nowrap">
          <IconFileText size={20} aria-hidden style={{ flex: 'none', marginTop: 2 }} />
          <div>
            <Text size="sm" fw={600}>
              {name}
            </Text>
            <Text size="xs" style={{ color: 'var(--shp-muted)' }}>
              {[typeName, vnDateTime(d.date)].filter(Boolean).join(' · ')}
            </Text>
            <Group gap={6} mt={4}>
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
          <Group gap="xs">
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
 * starts the download with it. The link stays usable until it expires; after that the storage would answer with a bare
 * 403 page, so the screen offers a new link instead.
 */
function DocumentLink({ documentId, name }: { readonly documentId: string; readonly name: string }) {
  const { t } = useTranslation();
  const [expired, setExpired] = useState(false);
  const link = useMutation({
    mutationFn: () => getDownloadLink(documentId),
    onSuccess: (l) => {
      setExpired(false);
      openLink(l);
    },
  });
  const expiresAt = link.data?.expiresAt;

  useEffect(() => {
    if (!expiresAt) return;
    const timer = setTimeout(() => setExpired(true), Math.max(0, Date.parse(expiresAt) - Date.now()));
    return () => clearTimeout(timer);
  }, [expiresAt]);

  if (link.data && !expired) {
    const current = link.data;
    return (
      <div>
        <Anchor
          size="sm"
          href={current.url}
          target="_blank"
          rel="noopener noreferrer"
          aria-label={t('documents.openAgainOf', { name })}
          onClick={(e) => {
            // the timer of a sleeping tab runs late
            if (!isLive(current)) {
              e.preventDefault();
              setExpired(true);
            }
          }}
        >
          {t('documents.openAgain')}
        </Anchor>
        <Text size="xs" style={{ color: 'var(--shp-muted)' }}>
          {t('documents.linkUntil', { time: vnTime(current.expiresAt) })}
        </Text>
      </div>
    );
  }
  return (
    <div>
      <Button
        size="xs"
        leftSection={<IconDownload size={14} />}
        loading={link.isPending}
        aria-label={t(expired ? 'documents.newLinkOf' : 'documents.openOf', { name })}
        onClick={() => link.mutate()}
      >
        {t(expired ? 'documents.newLink' : 'documents.open')}
      </Button>
      {expired && (
        <Text size="xs" mt={4} role="status">
          {t('documents.linkExpired')}
        </Text>
      )}
      <ProblemAlert error={link.error} messages={{ 'invalid-state-transition': t('documents.notAvailable') }} />
    </div>
  );
}

/** The link answers with Content-Disposition: attachment, so the new tab only starts the download. */
function openLink(link: DownloadLink): void {
  const a = document.createElement('a');
  a.href = link.url;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  a.click();
}
