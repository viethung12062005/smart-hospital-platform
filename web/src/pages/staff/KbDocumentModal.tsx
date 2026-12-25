import { Alert, Badge, Box, Button, Divider, Group, Modal, ScrollArea, Stack, Text, Title } from '@mantine/core';
import {
  IconAlertTriangle,
  IconBook,
  IconDownload,
  IconListDetails,
  IconQuote,
  IconSparkles,
} from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { Fragment, useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { getKbDocumentContent, type Citation, type KbDocumentBlock, type KbDocumentContent } from '@/api/ai';
import { specialtyName } from '@/api/terminology';
import { Loading, ProblemAlert } from '@/components/ui';
import styles from './Assistant.module.css';

const HOSPITAL_WIDE = 'hospital-wide';

function normalize(s: string): string {
  return s.toLowerCase().replace(/\s+/g, ' ').trim();
}

/** Strip redundant leading `<Document Title> > ` prefix produced by level-1 `# Title` headings in Markdown. */
function cleanSectionHeading(section: string, docTitle?: string): string {
  const raw = section.trim();
  if (!raw) return docTitle ?? '';
  if (docTitle) {
    const prefix = `${docTitle.trim()} > `;
    if (raw.toLowerCase().startsWith(prefix.toLowerCase())) {
      return raw.slice(prefix.length).trim() || docTitle;
    }
  }
  return raw;
}

function blockMatchesCitation(block: KbDocumentBlock, citation?: Citation): boolean {
  if (!citation) return false;
  const bText = normalize(block.text);
  const bSec = normalize(block.section);
  if (citation.quote) {
    const q = normalize(citation.quote.replace(/\*\*/g, ''));
    const plainBlock = normalize(block.text.replace(/\*\*/g, ''));
    if (
      q.length >= 12 &&
      (bText.includes(q.slice(0, Math.min(q.length, 80))) || plainBlock.includes(q.slice(0, Math.min(q.length, 80))))
    ) {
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

/** Render inline Markdown `**bold**` cleanly without exposing raw asterisks. */
function renderInlineBold(text: string): ReactNode {
  const parts = text.split(/(\*\*[^*]+\*\*)/g);
  if (parts.length === 1) return text;
  return parts.map((part, idx) =>
    part.startsWith('**') && part.endsWith('**') && part.length > 4 ? (
      <strong key={idx}>{part.slice(2, -2)}</strong>
    ) : (
      <Fragment key={idx}>{part}</Fragment>
    ),
  );
}

function renderHighlightedText(text: string, quote?: string): ReactNode {
  const cleanText = text.replace(/\*\*([^*]+)\*\*/g, '$1');
  if (!quote) return renderInlineBold(text);
  const trimmed = quote.replace(/\*\*([^*]+)\*\*/g, '$1').trim();
  if (trimmed.length < 8) return renderInlineBold(text);
  const candidates = [trimmed, trimmed.replace(/^…|…$/g, '').trim(), trimmed.slice(0, 60).trim()].filter(
    (c) => c.length >= 8,
  );
  const lower = cleanText.toLowerCase();
  for (const cand of candidates) {
    const idx = lower.indexOf(cand.toLowerCase());
    if (idx !== -1) {
      const before = cleanText.slice(0, idx);
      const match = cleanText.slice(idx, idx + cand.length);
      const after = cleanText.slice(idx + cand.length);
      return (
        <>
          {before}
          <mark
            style={{
              backgroundColor: '#FDE68A',
              color: '#0F172A',
              padding: '1px 4px',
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
  return renderInlineBold(text);
}

function formatBytes(bytes?: number | null): string | undefined {
  if (!bytes || bytes <= 0) return undefined;
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

interface SummaryTakeaway {
  readonly heading: string;
  readonly summary: string;
}

/** Extract concise clinical takeaways across sections so readers see both an executive summary and the full original text. */
function buildExecutiveSummary(blocks: readonly KbDocumentBlock[], docTitle?: string): SummaryTakeaway[] {
  const items: SummaryTakeaway[] = [];
  const seenHeadings = new Set<string>();
  for (const b of blocks) {
    if (items.length >= 5) break;
    const heading = cleanSectionHeading(b.section, docTitle);
    const key = heading.toLowerCase();
    if (seenHeadings.has(key)) continue;
    const firstLine = b.text
      .split(/\n+/)
      .map((l) => l.trim().replace(/^[-•*]\s+/, ''))
      .find((l) => l.length >= 16);
    if (!firstLine) continue;
    seenHeadings.add(key);
    const clipped = firstLine.length > 200 ? `${firstLine.slice(0, 197)}…` : firstLine;
    items.push({ heading, summary: clipped });
  }
  return items;
}

function downloadOriginalMarkdown(doc: KbDocumentContent, deptLabel: string): void {
  const header = [
    `# ${doc.title}`,
    '',
    `- **Nguồn ban hành:** ${doc.source}`,
    `- **Phạm vi chuyên môn:** ${deptLabel}`,
    `- **Phiên bản:** v${doc.version}`,
    '',
    '---',
    '',
  ].join('\n');
  const body = doc.blocks
    .map((b) => `## ${cleanSectionHeading(b.section, doc.title)}\n\n${b.text.trim()}`)
    .join('\n\n');
  const blob = new Blob([header + body + '\n'], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const slug =
    doc.title
      .normalize('NFD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/đ/gi, 'd')
      .replace(/[^a-zA-Z0-9]+/g, '-')
      .replace(/^-|-$/g, '')
      .toLowerCase()
      .slice(0, 64) || doc.id;
  const a = document.createElement('a');
  a.href = url;
  a.download = `${slug}-v${doc.version}.md`;
  a.rel = 'noopener';
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export interface KbDocumentModalProps {
  readonly documentId?: string;
  readonly fallbackTitle?: string;
  readonly citation?: Citation;
  readonly onClose: () => void;
}

/**
 * Full-document reader for Knowledge Base protocols (US-052, US-053).
 * Formats full clinical guideline sections, table-of-contents navigation, inline bold/bullet structure,
 * and highlights + auto-scrolls to cited passages when opened from RAG assistant answers.
 */
export function KbDocumentModal({ documentId, fallbackTitle, citation, onClose }: KbDocumentModalProps) {
  const { t } = useTranslation();
  const docKey = `${documentId ?? ''}:${citation?.index ?? 'full'}`;
  const [toggledKey, setToggledKey] = useState<string | undefined>();
  const summaryOpen = citation ? toggledKey === docKey : toggledKey !== docKey;
  const highlightedRef = useRef<HTMLDivElement | null>(null);
  const sectionRefs = useRef<Record<number, HTMLDivElement | null>>({});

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

  const sizeLabel = formatBytes(doc?.sizeBytes);

  return (
    <Modal
      opened={!!documentId}
      onClose={onClose}
      title={
        <Group gap="xs" wrap="nowrap">
          <IconBook size={18} color="var(--shp-teal)" />
          <Text fw={700} size="md">
            {titleText}
          </Text>
        </Group>
      }
      size="82rem"
      closeButtonProps={{ 'aria-label': t('common.close') }}
    >
      <Stack gap="sm">
        {citation && (
          <Box
            p="sm"
            style={{
              backgroundColor: '#FFFBEB',
              border: '1px solid #F59E0B',
              borderRadius: '8px',
            }}
          >
            <Group gap="xs" mb={4} wrap="wrap">
              <IconQuote size={15} color="#B45309" />
              <Text size="xs" fw={700} c="orange.9">
                {t('kb.citedBadge')} [{citation.index}]
              </Text>
              {citation.section && (
                <Badge size="xs" variant="light" color="orange">
                  {cleanSectionHeading(citation.section, doc?.title)}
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
                {citation.quote.replace(/\*\*([^*]+)\*\*/g, '$1')}
              </blockquote>
            )}
          </Box>
        )}

        {doc && (
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap">
              <Badge variant="light" color="teal">
                {doc.department === HOSPITAL_WIDE ? t('kb.hospitalWide') : specialtyName(doc.department)}
              </Badge>
              <Badge variant="outline" color="gray">
                v{doc.version}
              </Badge>
              {blocks.length > 0 && (
                <Badge variant="light" color="gray">
                  {blocks.length} chuyên mục
                </Badge>
              )}
              {sizeLabel && (
                <Badge variant="light" color="gray">
                  {sizeLabel}
                </Badge>
              )}
              <Text size="xs" c="dimmed">
                {t('kb.source')}: <strong>{doc.source}</strong>
              </Text>
            </Group>
            {blocks.length > 0 && (
              <Group gap={6}>
                <Button
                  size="xs"
                  variant={summaryOpen ? 'filled' : 'default'}
                  leftSection={<IconSparkles size={14} />}
                  onClick={() => setToggledKey((prev) => (prev === docKey ? undefined : docKey))}
                >
                  {summaryOpen ? 'Ẩn tóm tắt' : 'Xem tóm tắt trọng tâm'}
                </Button>
                <Button
                  size="xs"
                  variant="light"
                  leftSection={<IconDownload size={14} />}
                  onClick={() =>
                    downloadOriginalMarkdown(
                      doc,
                      doc.department === HOSPITAL_WIDE ? t('kb.hospitalWide') : specialtyName(doc.department),
                    )
                  }
                >
                  Tải văn bản gốc (.md)
                </Button>
              </Group>
            )}
          </Group>
        )}

        {doc &&
          summaryOpen &&
          blocks.length > 0 &&
          (() => {
            const takeaways = buildExecutiveSummary(blocks, doc.title);
            if (takeaways.length === 0) return null;
            return (
              <Box
                p="sm"
                style={{
                  backgroundColor: 'var(--shp-teal-soft)',
                  border: '1px solid var(--shp-hair)',
                  borderRadius: '8px',
                }}
              >
                <Group gap={6} mb={6} align="center">
                  <IconSparkles size={15} color="var(--shp-teal-d)" />
                  <Text size="xs" fw={700} c="teal.9">
                    Tóm tắt trọng tâm phác đồ
                  </Text>
                </Group>
                <Stack gap={4}>
                  {takeaways.map((item, idx) => (
                    <Text key={`sum-${idx}`} size="xs" style={{ lineHeight: 1.55 }}>
                      <strong style={{ color: 'var(--shp-teal-d)' }}>• {item.heading}:</strong>{' '}
                      {renderInlineBold(item.summary)}
                    </Text>
                  ))}
                </Stack>
              </Box>
            );
          })()}

        {doc && blocks.length >= 3 && (
          <Box
            p="xs"
            style={{
              backgroundColor: 'var(--shp-bg)',
              border: '1px solid var(--shp-hair)',
              borderRadius: '8px',
            }}
          >
            <Group gap={6} mb={6} align="center">
              <IconListDetails size={14} color="var(--shp-teal-d)" />
              <Text size="xs" fw={600} c="dimmed">
                Mục lục văn bản gốc ({blocks.length} phần)
              </Text>
            </Group>
            <Group gap={6} wrap="wrap">
              {blocks.map((b, idx) => {
                const heading = cleanSectionHeading(b.section, doc.title);
                const isCited = blockMatchesCitation(b, citation);
                return (
                  <Button
                    key={`toc-${idx}`}
                    size="compact-xs"
                    variant={isCited ? 'filled' : 'default'}
                    color={isCited ? 'orange' : undefined}
                    onClick={() => {
                      const el = sectionRefs.current[idx];
                      if (el && typeof el.scrollIntoView === 'function') {
                        el.scrollIntoView({ behavior: 'smooth', block: 'start' });
                      }
                    }}
                  >
                    {heading.length > 48 ? `${heading.slice(0, 46)}…` : heading}
                  </Button>
                );
              })}
            </Group>
          </Box>
        )}

        <Divider label="Văn bản gốc toàn văn" labelPosition="left" />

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
          <ScrollArea.Autosize mah="64vh" offsetScrollbars>
            <Stack gap="md" pr="xs">
              {blocks.map((block, i) => {
                const isCited = blockMatchesCitation(block, citation);
                const isFirstCited = i === firstMatchIdx;
                const heading = cleanSectionHeading(block.section, doc.title);
                const lines = block.text.split(/\n+/).filter((l) => l.trim().length > 0);
                return (
                  <Box
                    key={`${block.index}-${block.section}`}
                    ref={(el) => {
                      sectionRefs.current[i] = el;
                      if (isFirstCited) highlightedRef.current = el;
                    }}
                    data-cited={isCited ? 'true' : undefined}
                    p="md"
                    style={{
                      backgroundColor: isCited ? '#FFFBEB' : '#FFFFFF',
                      border: isCited ? '1.5px solid #F59E0B' : '1px solid var(--shp-hair)',
                      borderRadius: '8px',
                    }}
                  >
                    <Group justify="space-between" mb={8} gap="xs">
                      <Title order={5} size="sm" c={isCited ? 'orange.9' : 'teal.9'}>
                        {heading}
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
                      {lines.map((line, pIdx) => {
                        const trimmed = line.trim();
                        const isBullet = /^[-•*]\s+/.test(trimmed);
                        const content = isBullet ? trimmed.replace(/^[-•*]\s+/, '') : trimmed;
                        return isBullet ? (
                          <Group key={pIdx} gap={8} align="flex-start" wrap="nowrap" pl={6}>
                            <Text size="sm" c="teal.8" fw={700} style={{ lineHeight: 1.65 }}>
                              •
                            </Text>
                            <Text size="sm" style={{ lineHeight: 1.65, flex: 1 }}>
                              {isCited ? renderHighlightedText(content, citation?.quote) : renderInlineBold(content)}
                            </Text>
                          </Group>
                        ) : (
                          <Text key={pIdx} size="sm" style={{ lineHeight: 1.68, whiteSpace: 'pre-wrap' }}>
                            {isCited ? renderHighlightedText(content, citation?.quote) : renderInlineBold(content)}
                          </Text>
                        );
                      })}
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
