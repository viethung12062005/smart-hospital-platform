import { ActionIcon, Alert, Button, Group, Loader, Text, Textarea } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { IconInfoCircle, IconPlus, IconSend, IconSquare, IconThumbDown, IconThumbUp } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { Fragment, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { listConversations, sendFeedback, type Citation } from '@/api/ai';
import { ApiError } from '@/api/client';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import styles from './Assistant.module.css';
import { CLINICAL_STARTER_CARDS } from './assistantStarters';
import { KbDocumentModal } from './KbDocumentModal';
import { useAssistant, type Turn } from './useAssistant';

const MIN_LENGTH = 3;
const MAX_LENGTH = 1000;

/** Render bold `**...**` spans cleanly inside text segments while preserving plain text readability. */
function renderBoldSegments(segment: string): ReactNode {
  const chunks = segment.split(/(\*\*[^*]+\*\*)/g);
  if (chunks.length === 1) return segment;
  return chunks.map((chunk, j) =>
    chunk.startsWith('**') && chunk.endsWith('**') && chunk.length > 4 ? (
      <strong key={j}>{chunk.slice(2, -2)}</strong>
    ) : (
      <Fragment key={j}>{chunk}</Fragment>
    ),
  );
}

/** Knowledge assistant (US-053, US-056): ask, streamed answer with clickable citations, rating and history. */
export function AssistantPage() {
  const { t } = useTranslation();
  const chat = useAssistant();
  const [question, setQuestion] = useState('');
  const [opened, setOpened] = useState<Citation | undefined>();
  const busy = chat.turns.some((x) => x.status === 'streaming');
  const valid = question.trim().length >= MIN_LENGTH;

  const history = useQuery({ queryKey: ['ai', 'conversations'], queryFn: listConversations });

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!valid || busy) return;
    const q = question.trim();
    setQuestion('');
    void chat.ask(q);
  };

  const rate = async (turn: Turn, rating: 'up' | 'down') => {
    if (!turn.messageId) return;
    try {
      await sendFeedback(turn.messageId, rating, turn.rated === true);
      chat.patch(turn.key, { rating, rated: true });
      notifications.show({ color: 'teal', message: t('assistant.rated') });
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        // Already rated: the next click changes the rating (PUT).
        chat.patch(turn.key, { rated: true });
        notifications.show({ color: 'yellow', message: t('assistant.alreadyRated') });
      } else {
        notifications.show({ color: 'red', message: e instanceof ApiError ? e.message : t('error.title') });
      }
    }
  };

  return (
    <div className="shp-page">
      <PageHeader
        title={t('assistant.title')}
        sub={t('assistant.sub')}
        actions={
          <Button variant="default" size="sm" leftSection={<IconPlus size={15} />} onClick={chat.newConversation}>
            {t('assistant.newConversation')}
          </Button>
        }
      />
      <div className={styles.layout}>
        <div className={styles.main}>
          <ProblemAlert error={chat.loadError} />
          <Card flush>
            <div className={styles.thread} aria-live="polite">
              {chat.turns.length === 0 ? (
                <EmptyState title={t('assistant.empty')}>
                  <div>{t('assistant.emptyHint')}</div>
                  <div className={styles.starterGrid}>
                    {CLINICAL_STARTER_CARDS.map((card) => (
                      <button
                        key={card.prompt}
                        type="button"
                        className={styles.starterCard}
                        disabled={busy}
                        onClick={() => void chat.ask(card.prompt)}
                      >
                        <span className={styles.starterTag}>{card.tag}</span>
                        <span className={styles.starterText}>{card.prompt}</span>
                      </button>
                    ))}
                  </div>
                </EmptyState>
              ) : (
                chat.turns.map((turn) => (
                  <TurnView key={turn.key} turn={turn} onCitation={setOpened} onRate={(r) => void rate(turn, r)} />
                ))
              )}
            </div>
            <form onSubmit={submit} className={styles.form}>
              <Textarea
                label={t('assistant.question')}
                placeholder={t('assistant.placeholder')}
                value={question}
                onChange={(e) => setQuestion(e.currentTarget.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && !e.shiftKey && valid && !busy) {
                    e.preventDefault();
                    const q = question.trim();
                    setQuestion('');
                    void chat.ask(q);
                  }
                }}
                maxLength={MAX_LENGTH}
                autosize
                minRows={2}
                maxRows={6}
                description={`${t('assistant.limit', { min: MIN_LENGTH, max: MAX_LENGTH })} · Nhấn Enter để gửi, Shift+Enter để xuống dòng`}
              />
              <Group justify="flex-end" mt="xs">
                {busy && (
                  <Button variant="default" leftSection={<IconSquare size={14} />} onClick={chat.stop}>
                    {t('assistant.stop')}
                  </Button>
                )}
                <Button type="submit" leftSection={<IconSend size={14} />} disabled={!valid || busy}>
                  {t('assistant.ask')}
                </Button>
              </Group>
            </form>
          </Card>
        </div>
        <Card title={t('assistant.history')} count={history.data?.length} flush>
          {history.isLoading ? (
            <Loading />
          ) : (history.data ?? []).length === 0 ? (
            <EmptyState title={t('assistant.noHistory')} />
          ) : (
            <ul className={styles.history}>
              {(history.data ?? []).map((c, idx) => (
                <li key={c.id}>
                  <Button
                    variant={c.id === chat.conversationId ? 'light' : 'subtle'}
                    size="xs"
                    fullWidth
                    justify="flex-start"
                    onClick={() => void chat.open(c.id)}
                  >
                    Phiên #{(history.data?.length ?? 0) - idx} · {dayjs(c.lastMessageAt).format('DD/MM/YYYY HH:mm')}
                  </Button>
                </li>
              ))}
            </ul>
          )}
          <Text size="xs" c="dimmed" p="sm">
            {t('assistant.retention')}
          </Text>
        </Card>
      </div>
      <KbDocumentModal
        documentId={opened?.documentId}
        fallbackTitle={opened?.title}
        citation={opened}
        onClose={() => setOpened(undefined)}
      />
    </div>
  );
}

/** Render the answer with `[n]` markers turned into buttons that open the cited section. */
export function AnswerText(props: {
  readonly text: string;
  readonly citations: readonly Citation[];
  readonly onCitation: (c: Citation) => void;
}) {
  const { t } = useTranslation();
  const parts = props.text.split(/(\[\d+\])/g);
  return (
    <p className={styles.answer}>
      {parts.map((part, i) => {
        const n = /^\[(\d+)\]$/.exec(part)?.[1];
        const cite = n ? props.citations.find((c) => c.index === Number(n)) : undefined;
        return cite ? (
          <button
            key={i}
            type="button"
            className={styles.ref}
            aria-label={t('assistant.openCitation', { n: cite.index, title: cite.title })}
            onClick={() => props.onCitation(cite)}
          >
            {part}
          </button>
        ) : (
          <Fragment key={i}>{renderBoldSegments(part)}</Fragment>
        );
      })}
    </p>
  );
}

export function TurnView(props: {
  readonly turn: Turn;
  readonly onCitation: (c: Citation) => void;
  readonly onRate?: (r: 'up' | 'down') => void;
}) {
  const { t } = useTranslation();
  const { turn } = props;
  const retrievalOnly = turn.done?.mode === 'retrieval-only' || (turn.status === 'error' && turn.citations.length > 0);
  const unanswered = turn.done && !turn.done.answered && !retrievalOnly;
  return (
    <div className={styles.turn}>
      <div className={styles.q}>{turn.question}</div>
      {turn.status === 'streaming' && !turn.answer && (
        <Group gap="xs" aria-busy="true">
          <Loader size="xs" />
          <Text size="sm" c="dimmed">
            {t('assistant.thinking')}
          </Text>
        </Group>
      )}
      {turn.answer && !retrievalOnly && (
        <div className={`${styles.answerBox} ${unanswered ? styles.none : ''}`}>
          <AnswerText text={turn.answer} citations={turn.citations} onCitation={props.onCitation} />
        </div>
      )}
      {retrievalOnly && (
        <Alert color="yellow" icon={<IconInfoCircle size={18} />} title={t('assistant.retrievalOnly')} mb="xs">
          {t('assistant.retrievalOnlyHint')}
        </Alert>
      )}
      {turn.status === 'stopped' && (
        <Text size="xs" c="dimmed">
          {t('assistant.stopped')}
        </Text>
      )}
      <ProblemAlert error={turn.error} />
      {turn.citations.length > 0 && (
        <div>
          <Text size="xs" fw={600} c="dimmed" mb={4}>
            {retrievalOnly ? t('assistant.relatedSections') : t('assistant.sources')}
          </Text>
          <ul className={styles.sources}>
            {turn.citations.map((c) => (
              <li key={c.index}>
                <Button
                  variant="light"
                  size="compact-sm"
                  styles={{
                    root: { height: 'auto', maxWidth: '100%', padding: '5px 9px' },
                    label: { whiteSpace: 'normal', textAlign: 'left', lineHeight: 1.35 },
                  }}
                  onClick={() => props.onCitation(c)}
                >
                  [{c.index}] {c.title}
                  {c.section ? ` - ${c.section}` : ''}
                </Button>
              </li>
            ))}
          </ul>
        </div>
      )}
      {turn.status === 'done' && turn.messageId && props.onRate && (
        <Group gap="xs" mt={4} role="group" aria-label={t('assistant.rate')}>
          <ActionIcon
            variant={turn.rating === 'up' ? 'filled' : 'default'}
            aria-label={t('assistant.helpful')}
            aria-pressed={turn.rating === 'up'}
            onClick={() => props.onRate?.('up')}
          >
            <IconThumbUp size={16} />
          </ActionIcon>
          <ActionIcon
            variant={turn.rating === 'down' ? 'filled' : 'default'}
            aria-label={t('assistant.notHelpful')}
            aria-pressed={turn.rating === 'down'}
            onClick={() => props.onRate?.('down')}
          >
            <IconThumbDown size={16} />
          </ActionIcon>
          {turn.done?.disclaimer && (
            <Text size="xs" c="dimmed">
              {turn.done.disclaimer}
            </Text>
          )}
        </Group>
      )}
    </div>
  );
}
