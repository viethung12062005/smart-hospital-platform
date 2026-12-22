import { ActionIcon, Alert, Button, Group, Loader, Stack, Text, TextInput } from '@mantine/core';
import {
  IconAlertTriangle,
  IconArrowsMaximize,
  IconArrowsMinimize,
  IconCalendarEvent,
  IconCheck,
  IconCircleCheck,
  IconMessageChatbot,
  IconPlus,
  IconSend,
  IconX,
} from '@tabler/icons-react';
import { useQueryClient } from '@tanstack/react-query';
import {
  Fragment,
  useEffect,
  useId,
  useRef,
  useState,
  type FormEvent,
  type KeyboardEvent,
  type ReactNode,
} from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import {
  AiProblem,
  confirmBookingAction,
  sendBookingChat,
  type BookingPendingAction,
  type BookingSlotOption,
} from '@/api/ai';
import { ApiError, isClientError, NetworkError, newIdempotencyKey } from '@/api/client';
import { vnDateTime } from '@/api/vnTime';
import styles from './BookingChatbotWidget.module.css';

const MAX_MESSAGE_LENGTH = 1000;
const DEFAULT_FALLBACK_URL = '/booking';

const BOOKING_STARTER_PROMPTS = [
  'Tôi muốn đặt lịch khám Tim mạch vào sáng thứ Năm',
  'Khám Tim mạch sáng thứ Sáu tuần sau có những bác sĩ nào?',
  'Ngày 23/12/2026 có lịch khám Tim mạch không?',
] as const;

/** Render bold `**...**` spans cleanly inside assistant replies without stripping plain text matching. */
function renderFormattedBubble(text: string): ReactNode {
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

function sanitizeFallbackUrl(url: string | undefined): string {
  if (typeof url === 'string' && url.startsWith('/') && !url.startsWith('//')) {
    return url;
  }
  return DEFAULT_FALLBACK_URL;
}

interface ChatMessageItem {
  readonly id: string;
  readonly role: 'user' | 'assistant';
  readonly content: string;
  readonly options?: readonly BookingSlotOption[];
  readonly confirmedSummary?: string;
}

export interface BookingChatbotWidgetProps {
  /** Open the widget initially (useful for tests or embedded views). */
  readonly defaultOpen?: boolean;
}

/**
 * Patient booking chatbot widget (US-062, AI7/AI8, 12-api-ai.md §5).
 * - Never auto-confirms: every proposed booking/cancel renders an explicit confirmation card (AC-14.1).
 * - Sends a stable Idempotency-Key on AI8 confirm; handles 409 slot conflict and 422 confirmation-expired.
 * - Falls back to the standard booking form when AI7 returns 503 ai-unavailable (AC-14.3).
 */
export function BookingChatbotWidget({ defaultOpen = false }: BookingChatbotWidgetProps) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const panelId = useId();
  const [open, setOpen] = useState(defaultOpen);
  const [expanded, setExpanded] = useState(false);
  const [conversationId, setConversationId] = useState<string | null>(null);
  const [messages, setMessages] = useState<readonly ChatMessageItem[]>([]);
  const [pendingAction, setPendingAction] = useState<BookingPendingAction | null>(null);
  const [input, setInput] = useState('');
  const [sending, setSending] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [unavailableUrl, setUnavailableUrl] = useState<string | null>(null);
  const [expiredNotice, setExpiredNotice] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  const msgSeq = useRef(0);
  const confirmIdemKey = useRef<string | undefined>(undefined);
  const confirmingRef = useRef(false);
  const sendingRef = useRef(false);
  const launcherRef = useRef<HTMLButtonElement>(null);
  const threadEndRef = useRef<HTMLDivElement>(null);

  const nextId = () => `m-${++msgSeq.current}`;

  useEffect(() => {
    if (open) {
      threadEndRef.current?.scrollIntoView?.({ block: 'end' });
    }
  }, [open, messages.length, pendingAction, unavailableUrl, expiredNotice]);

  function resetConversation(): void {
    setConversationId(null);
    setMessages([]);
    setPendingAction(null);
    setInput('');
    setUnavailableUrl(null);
    setExpiredNotice(false);
    setErrorMessage(null);
    confirmIdemKey.current = undefined;
  }

  function closePanel(): void {
    setOpen(false);
    queueMicrotask(() => launcherRef.current?.focus());
  }

  function handleKeyDown(e: KeyboardEvent<HTMLElement>): void {
    if (e.key === 'Escape') {
      e.stopPropagation();
      closePanel();
    }
  }

  async function sendMessage(text: string): Promise<void> {
    const trimmed = text.trim();
    if (!trimmed || sendingRef.current || confirmingRef.current) return;
    sendingRef.current = true;
    setSending(true);
    setUnavailableUrl(null);
    setExpiredNotice(false);
    setErrorMessage(null);
    setMessages((prev) => [...prev, { id: nextId(), role: 'user', content: trimmed }]);

    try {
      const res = await sendBookingChat({ conversationId, message: trimmed });
      setConversationId(res.conversationId);
      setMessages((prev) => [
        ...prev,
        {
          id: nextId(),
          role: 'assistant',
          content: res.reply,
          options: res.options.length > 0 ? res.options : undefined,
        },
      ]);
      if (res.pendingAction) {
        confirmIdemKey.current = undefined;
        setPendingAction(res.pendingAction);
      } else {
        confirmIdemKey.current = undefined;
        setPendingAction(null);
      }
    } catch (err) {
      if (err instanceof ApiError && (err.status === 503 || err.code === 'ai-unavailable')) {
        const fallback = err instanceof AiProblem ? err.fallback?.url : undefined;
        setUnavailableUrl(sanitizeFallbackUrl(fallback));
      } else if (err instanceof ApiError) {
        setErrorMessage(err.message);
      } else if (err instanceof NetworkError) {
        setErrorMessage(t('error.network'));
      } else {
        setErrorMessage(t('error.title'));
      }
    } finally {
      sendingRef.current = false;
      setSending(false);
    }
  }

  function handleSubmit(e: FormEvent): void {
    e.preventDefault();
    const text = input.trim();
    if (!text) return;
    setInput('');
    void sendMessage(text);
  }

  function handleSelectOption(option: BookingSlotOption): void {
    void sendMessage(option.label);
  }

  function handleDismissPending(): void {
    if (confirmingRef.current) return;
    setPendingAction(null);
    confirmIdemKey.current = undefined;
    setMessages((prev) => [...prev, { id: nextId(), role: 'assistant', content: t('bookingBot.dismissed') }]);
  }

  function handleConflict(options: readonly BookingSlotOption[]): void {
    setPendingAction(null);
    confirmIdemKey.current = undefined;
    setMessages((prev) => [
      ...prev,
      {
        id: nextId(),
        role: 'assistant',
        content: options.length > 0 ? t('bookingBot.slotConflict') : t('bookingBot.slotConflictNoOptions'),
        options: options.length > 0 ? options : undefined,
      },
    ]);
  }

  async function handleConfirm(): Promise<void> {
    if (!pendingAction || confirmingRef.current || sendingRef.current) return;
    confirmingRef.current = true;
    setConfirming(true);
    setExpiredNotice(false);
    setErrorMessage(null);

    const action = pendingAction;
    confirmIdemKey.current ??= newIdempotencyKey();

    try {
      const res = await confirmBookingAction(action.actionId, confirmIdemKey.current);
      if (res.status === 'conflict') {
        handleConflict(res.options ?? []);
        return;
      }
      confirmIdemKey.current = undefined;
      setPendingAction(null);
      setMessages((prev) => [
        ...prev,
        {
          id: nextId(),
          role: 'assistant',
          content: t('bookingBot.confirmedBody', { summary: action.summary }),
          confirmedSummary: action.summary,
        },
      ]);
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
    } catch (err) {
      if (isClientError(err)) {
        confirmIdemKey.current = undefined;
      }
      if (err instanceof ApiError && err.status === 409) {
        const conflictOptions = err instanceof AiProblem ? (err.options ?? []) : [];
        handleConflict(conflictOptions);
      } else if (err instanceof ApiError && err.code === 'confirmation-expired') {
        setPendingAction(null);
        setExpiredNotice(true);
      } else if (err instanceof ApiError && err.status === 422) {
        setPendingAction(null);
        setErrorMessage(err.message);
      } else if (err instanceof ApiError) {
        setErrorMessage(err.message);
      } else if (err instanceof NetworkError) {
        setErrorMessage(t('error.network'));
      } else {
        setErrorMessage(t('error.title'));
      }
    } finally {
      confirmingRef.current = false;
      setConfirming(false);
    }
  }

  const busy = sending || confirming;

  return (
    <div className={styles.root}>
      {open ? (
        <section
          id={panelId}
          className={`${styles.panel} ${expanded ? styles.panelExpanded : ''}`}
          role="region"
          aria-label={t('bookingBot.title')}
          onKeyDown={handleKeyDown}
        >
          <div className={styles.header}>
            <div>
              <h2 className={styles.headerTitle}>{t('bookingBot.title')}</h2>
              <div className={styles.headerSub}>{t('bookingBot.subtitle')}</div>
            </div>
            <div className={styles.headerActions}>
              <ActionIcon
                variant="subtle"
                color="white"
                aria-label={expanded ? 'Thu gọn khung chat' : 'Mở rộng khung chat'}
                title={expanded ? 'Thu gọn khung chat' : 'Mở rộng khung chat'}
                onClick={() => setExpanded((v) => !v)}
              >
                {expanded ? <IconArrowsMinimize size={16} /> : <IconArrowsMaximize size={16} />}
              </ActionIcon>
              <ActionIcon
                variant="subtle"
                color="white"
                aria-label={t('bookingBot.newChat')}
                title={t('bookingBot.newChat')}
                onClick={resetConversation}
                disabled={busy}
              >
                <IconPlus size={16} />
              </ActionIcon>
              <ActionIcon
                variant="subtle"
                color="white"
                aria-label={t('bookingBot.close')}
                title={t('bookingBot.close')}
                onClick={closePanel}
              >
                <IconX size={16} />
              </ActionIcon>
            </div>
          </div>

          <div
            className={styles.thread}
            role="log"
            aria-live="polite"
            aria-relevant="additions text"
            aria-label={t('bookingBot.messagesLabel')}
          >
            {messages.length === 0 && (
              <div className={styles.welcome}>
                <div>{t('bookingBot.welcome')}</div>
                <div className={styles.starters}>
                  <Text size="xs" fw={600} c="dimmed">
                    Gợi ý hỏi nhanh:
                  </Text>
                  {BOOKING_STARTER_PROMPTS.map((prompt) => (
                    <button
                      key={prompt}
                      type="button"
                      className={styles.starterBtn}
                      disabled={busy}
                      onClick={() => void sendMessage(prompt)}
                    >
                      {prompt}
                    </button>
                  ))}
                </div>
              </div>
            )}

            {messages.map((m) => (
              <div key={m.id} className={`${styles.msg} ${m.role === 'user' ? styles.msgUser : styles.msgAssistant}`}>
                {m.confirmedSummary ? (
                  <Alert icon={<IconCircleCheck size={16} />} title={t('bookingBot.confirmedTitle')} w="100%">
                    <Stack gap="xs">
                      <Text size="xs">{m.content}</Text>
                      <Button
                        component={Link}
                        to="/appointments"
                        size="xs"
                        variant="light"
                        onClick={() => setOpen(false)}
                      >
                        {t('bookingBot.viewAppointments')}
                      </Button>
                    </Stack>
                  </Alert>
                ) : (
                  <div className={`${styles.bubble} ${m.role === 'user' ? styles.bubbleUser : styles.bubbleAssistant}`}>
                    {m.role === 'assistant' ? renderFormattedBubble(m.content) : m.content}
                  </div>
                )}

                {m.options && m.options.length > 0 && (
                  <div className={styles.options} role="group" aria-label={t('book.slots')}>
                    {m.options.map((opt) => (
                      <button
                        key={opt.slotId}
                        type="button"
                        className={styles.optionBtn}
                        disabled={busy}
                        onClick={() => handleSelectOption(opt)}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>
                )}
              </div>
            ))}

            {sending && (
              <Group gap="xs" aria-busy="true">
                <Loader size="xs" />
                <Text size="xs" c="dimmed">
                  {t('bookingBot.sending')}
                </Text>
              </Group>
            )}

            {pendingAction && (
              <div className={styles.confirmCard} role="region" aria-label={t('bookingBot.confirmTitle')}>
                <h3 className={styles.confirmTitle}>{t('bookingBot.confirmTitle')}</h3>
                <div className={styles.confirmSummary}>{pendingAction.summary}</div>
                <div className={styles.confirmMeta}>
                  {t('bookingBot.expiresAt', { time: vnDateTime(pendingAction.expiresAt) })}
                </div>
                <div className={styles.confirmMeta}>{t('bookingBot.confirmNote')}</div>
                <Group gap="xs">
                  <Button
                    size="xs"
                    leftSection={<IconCheck size={14} />}
                    loading={confirming}
                    disabled={busy}
                    onClick={() => void handleConfirm()}
                  >
                    {t('bookingBot.confirm')}
                  </Button>
                  <Button size="xs" variant="default" disabled={busy} onClick={handleDismissPending}>
                    {t('bookingBot.dismiss')}
                  </Button>
                </Group>
              </div>
            )}

            {expiredNotice && (
              <Alert color="orange" icon={<IconAlertTriangle size={16} />} title={t('bookingBot.expiredTitle')}>
                <Text size="xs">{t('bookingBot.expiredBody')}</Text>
              </Alert>
            )}

            {unavailableUrl && (
              <Alert color="orange" icon={<IconAlertTriangle size={16} />} title={t('bookingBot.unavailableTitle')}>
                <Stack gap="xs">
                  <Text size="xs">{t('bookingBot.unavailableBody')}</Text>
                  <Button
                    component={Link}
                    to={unavailableUrl}
                    size="xs"
                    variant="filled"
                    leftSection={<IconCalendarEvent size={14} />}
                    onClick={() => setOpen(false)}
                  >
                    {t('bookingBot.openBookingForm')}
                  </Button>
                </Stack>
              </Alert>
            )}

            {errorMessage && (
              <Alert color="red" icon={<IconAlertTriangle size={16} />} title={t('error.title')}>
                <Text size="xs">{errorMessage}</Text>
              </Alert>
            )}

            <div ref={threadEndRef} />
          </div>

          <form className={styles.composer} onSubmit={handleSubmit}>
            <TextInput
              className={styles.input}
              aria-label={t('bookingBot.inputLabel')}
              placeholder={t('bookingBot.placeholder')}
              value={input}
              maxLength={MAX_MESSAGE_LENGTH}
              disabled={busy}
              onChange={(e) => setInput(e.currentTarget.value)}
            />
            <Button
              type="submit"
              size="sm"
              leftSection={<IconSend size={14} />}
              disabled={busy || input.trim().length === 0}
            >
              {t('bookingBot.send')}
            </Button>
          </form>
        </section>
      ) : (
        <Button
          ref={launcherRef}
          size="md"
          className={styles.launcher}
          leftSection={<IconMessageChatbot size={20} />}
          aria-expanded={false}
          aria-controls={panelId}
          aria-label={t('bookingBot.open')}
          onClick={() => setOpen(true)}
        >
          {t('bookingBot.launcher')}
        </Button>
      )}
    </div>
  );
}
