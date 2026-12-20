import { Alert, Badge, Box, Divider, Group, Modal, ScrollArea, Stack, Text, Title } from '@mantine/core';
import { IconAlertTriangle, IconBook, IconQuote } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { Fragment, useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { getKbDocumentContent, type Citation, type KbDocumentBlock } from '@/api/ai';
import { specialtyName } from '@/api/terminology';
import { Loading, ProblemAlert } from '@/components/ui';
import styles from './Assistant.module.css';

const HOSPITAL_WIDE = 'hospital-wide';

function normalize(s: string): string {
  return s.toLowerCase().replace(/\s+/g, ' ').trim();
}

function blockMatchesCitation(block: KbDocumentBlock, citation?: Citation): boolean {
  if (!citation) return false;
  const bText = normalize(block.text);
  const bSec = normalize(block.section);
  if (citation.quote) {
    const q = normalize(citation.quote);
    if (q.length >= 12 && bText.includes(q.slice(0, Math.min(q.length, 80)))) {
      return true;
    }
  }
  if (citation.section) {
    const cSec = normalize(citation.section);
    if (cSec && (bSec === cSec || bSec.includes(cSec) || cSec.includes(bSec))) {
      return true;
    }
  }
  return false;
}

function renderHighlightedText(text: string, quote?: string) {
  if (!quote) return text;
  const trimmed = quote.trim();
  if (trimmed.length < 8) return text;
  // Try exact match first, then first 60 chars snippet for partial/ellipsis quotes
  const candidates = [trimmed, trimmed.replace(/^…|…$/g, '').trim(), trimmed.slice(0, 60).trim()].filter(
    (c) => c.length >= 8,
  );
  const lower = text.toLowerCase();
  for (const cand of candidates) {
    const idx = lower.indexOf(cand.toLowerCase());
    if (idx !== -1) {
      const before = text.slice(0, idx);
      const match = text.slice(idx, idx + cand.length);
      const after = text.slice(idx + cand.length);
      return (
        <>
          {before}
          <mark
            style={{
              backgroundColor: '#FDE68A',
              color: '#0F172A',
              padding: '1px 3px',
              borderRadius: '3px',
              fontWeight: 600,
            }}
          >
            {match}
          </mark>
          {after}
        </>
      );
    }
  }
  return text;
}

export interface KbDocumentModalProps {
  readonly documentId?: string;
  readonly fallbackTitle?: string;
  readonly citation?: Citation;
  readonly onClose: () => void;
}

/**
 * Full-document reader for Knowledge Base protocols (US-052, US-053).
 * When opened from a RAG citation, highlights and auto-scrolls to the cited section and passage.
 */
export function KbDocumentModal({ documentId, fallbackTitle, citation, onClose }: KbDocumentModalProps) {
  const { t } = useTranslation();
  const highlightedRef = useRef<HTMLDivElement | null>(null);

  const query = useQuery({
    queryKey: ['ai', 'kb', 'content', documentId],
    queryFn: () => getKbDocumentContent(documentId!),
    enabled: !!documentId,
    retry: false,
  });

  const doc = query.data;
  const blocks = doc?.blocks ?? [];
  const firstMatchIdx = citation ? blocks.findIndex((b) => blockMatchesCitation(b, citation)) : -1;

  useEffect(() => {
    if (firstMatchIdx >= 0 && highlightedRef.current && typeof highlightedRef.current.scrollIntoView === 'function') {
      highlightedRef.current.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }
  }, [firstMatchIdx, doc?.id]);

  const titleText = citation
    ? `[${citation.index}] ${doc?.title ?? citation.title}`
    : (doc?.title ?? fallbackTitle ?? '');

  return (
    <Modal
      opened={!!documentId}
      onClose={onClose}
      title={
        <Group gap="xs" wrap="nowrap">
          <IconBook size={18} />
          <Text fw={700} size="md">
            {titleText}
          </Text>
        </Group>
      }
      size="xl"
      closeButtonProps={{ 'aria-label': t('common.close') }}
    >
      <Stack gap="sm">
        {citation && (
          <Box
            p="sm"
            style={{
              backgroundColor: '#FFFBEB',
              border: '1px solid #F59E0B',
              borderLeft: '4px solid #D97706',
              borderRadius: '6px',
            }}
          >
            <Group gap="xs" mb={4}>
              <IconQuote size={15} color="#B45309" />
              <Text size="xs" fw={700} c="orange.9">
                {t('kb.citedBadge')} [{citation.index}]
              </Text>
              {citation.section && (
                <Badge size="xs" variant="light" color="orange">
                  {citation.section}
                </Badge>
              )}
              {citation.page != null && (
                <Badge size="xs" variant="outline" color="orange">
                  {t('kb.pageLabel', { page: citation.page })}
                </Badge>
              )}
            </Group>
            {citation.quote && (
              <blockquote className={styles.quote} aria-label={t('assistant.quote')} style={{ margin: '4px 0 0' }}>
                {citation.quote}
              </blockquote>
            )}
          </Box>
        )}

        {doc && (
          <Group gap="xs" wrap="wrap">
            <Badge variant="light" color="blue">
              {doc.department === HOSPITAL_WIDE ? t('kb.hospitalWide') : specialtyName(doc.department)}
            </Badge>
            <Badge variant="outline" color="gray">
              v{doc.version}
            </Badge>
            <Text size="xs" c="dimmed">
              {t('kb.source')}: {doc.source}
            </Text>
          </Group>
        )}

        <Divider label={t('kb.fullDocument')} labelPosition="left" />

        {query.isLoading && <Loading />}
        {query.error && <ProblemAlert error={query.error} />}

        {doc && doc.status === 'retired' && (
          <Alert color="red" variant="light" icon={<IconAlertTriangle size={18} />} title={t('kb.retiredTitle')}>
            {t('kb.retiredWarning')}
          </Alert>
        )}

        {doc && blocks.length === 0 && doc.status !== 'retired' && (
          <Text size="sm" c="dimmed">
            {t('kb.noContent')}
          </Text>
        )}

        {doc && blocks.length > 0 && (
          <ScrollArea.Autosize mah="60vh" offsetScrollbars>
            <Stack gap="sm" pr="xs">
              {blocks.map((block, i) => {
                const isCited = blockMatchesCitation(block, citation);
                const isFirstCited = i === firstMatchIdx;
                return (
                  <Box
                    key={`${block.index}-${block.section}`}
                    ref={isFirstCited ? highlightedRef : undefined}
                    data-cited={isCited ? 'true' : undefined}
                    p="sm"
                    style={{
                      backgroundColor: isCited ? '#FFFBEB' : '#F8FAFC',
                      border: isCited ? '1.5px solid #F59E0B' : '1px solid #E2E8F0',
                      borderLeft: isCited ? '4px solid #D97706' : '3px solid #CBD5E1',
                      borderRadius: '6px',
                    }}
                  >
                    <Group justify="space-between" mb={6} gap="xs">
                      <Title order={6} size="sm" c={isCited ? 'orange.9' : 'dark.7'}>
                        {block.section || doc.title}
                      </Title>
                      <Group gap={6}>
                        {isCited && citation && (
                          <Badge size="xs" color="orange" variant="filled">
                            {t('kb.citedBadge')} [{citation.index}]
                          </Badge>
                        )}
                        {block.page > 1 && (
                          <Badge size="xs" color="gray" variant="light">
                            {t('kb.pageLabel', { page: block.page })}
                          </Badge>
                        )}
                      </Group>
                    </Group>
                    <Stack gap={6}>
                      {block.text.split(/\n+/).map((para, pIdx) => (
                        <Fragment key={pIdx}>
                          <Text size="sm" style={{ lineHeight: 1.65, whiteSpace: 'pre-wrap' }}>
                            {isCited ? renderHighlightedText(para, citation?.quote) : para}
                          </Text>
                        </Fragment>
                      ))}
                    </Stack>
                  </Box>
                );
              })}
            </Stack>
          </ScrollArea.Autosize>
        )}

        <Text size="xs" c="dimmed">
          {t('assistant.document')}: {documentId}
        </Text>
      </Stack>
    </Modal>
  );
}
