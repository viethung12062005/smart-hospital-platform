import { ActionIcon, Button, Text, Textarea } from '@mantine/core';
import {
  IconArrowsMaximize,
  IconArrowsMinimize,
  IconExternalLink,
  IconMessageChatbot,
  IconPlus,
  IconSend,
  IconSquare,
  IconX,
} from '@tabler/icons-react';
import { useId, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import type { Citation } from '@/api/ai';
import { TurnView } from '@/pages/staff/AssistantPage';
import { CLINICAL_STARTER_CARDS } from '@/pages/staff/assistantStarters';
import { KbDocumentModal } from '@/pages/staff/KbDocumentModal';
import { useAssistant } from '@/pages/staff/useAssistant';
import styles from './BookingChatbotWidget.module.css';

/**
 * Floating clinical protocol RAG assistant for Doctors and Nurses across clinical screens
 * (Queue, Patient Chart, Encounter, Schedule), expandable up to 700x840px with full citation modal.
 */
export function StaffAssistantWidget() {
  const { t } = useTranslation();
  const panelId = useId();
  const chat = useAssistant();
  const [open, setOpen] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const [question, setQuestion] = useState('');
  const [openedCite, setOpenedCite] = useState<Citation | undefined>();
  const launcherRef = useRef<HTMLButtonElement>(null);

  const busy = chat.turns.some((x) => x.status === 'streaming');
  const valid = question.trim().length >= 3;

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!valid || busy) return;
    const q = question.trim();
    setQuestion('');
    void chat.ask(q);
  };

  return (
    <div className={styles.root}>
      {open ? (
        <section
          id={panelId}
          className={`${styles.panel} ${expanded ? styles.panelExpanded : ''}`}
          role="region"
          aria-label="Trợ lý AI phác đồ lâm sàng"
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              e.stopPropagation();
              setOpen(false);
              queueMicrotask(() => launcherRef.current?.focus());
            }
          }}
        >
          <div className={styles.header}>
            <div>
              <h2 className={styles.headerTitle}>Trợ lý AI phác đồ lâm sàng</h2>
              <div className={styles.headerSub}>Tra cứu nhanh 107+ quy trình & phác đồ Bộ Y tế có trích dẫn</div>
            </div>
            <div className={styles.headerActions}>
              <ActionIcon
                component={Link}
                to="/assistant"
                variant="subtle"
                color="white"
                aria-label="Mở trang Trợ lý phác đồ toàn màn hình"
                title="Mở trang Trợ lý phác đồ toàn màn hình"
                onClick={() => setOpen(false)}
              >
                <IconExternalLink size={16} />
              </ActionIcon>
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
                aria-label={t('assistant.newConversation')}
                title={t('assistant.newConversation')}
                onClick={chat.newConversation}
                disabled={busy}
              >
                <IconPlus size={16} />
              </ActionIcon>
              <ActionIcon
                variant="subtle"
                color="white"
                aria-label="Đóng trợ lý phác đồ"
                title="Đóng trợ lý phác đồ"
                onClick={() => {
                  setOpen(false);
                  queueMicrotask(() => launcherRef.current?.focus());
                }}
              >
                <IconX size={16} />
              </ActionIcon>
            </div>
          </div>

          <div className={styles.thread} aria-live="polite">
            {chat.turns.length === 0 ? (
              <div className={styles.welcome}>
                <div>
                  Đặt câu hỏi về phác đồ chẩn đoán, ngưỡng chuyển tuyến, xử trí cấp cứu hoặc quy trình kiểm soát nhiễm
                  khuẩn ngay trong lúc đang xem hồ sơ bệnh nhân.
                </div>
                <div className={styles.starters}>
                  <Text size="xs" fw={600} c="dimmed">
                    Câu hỏi lâm sàng thường gặp:
                  </Text>
                  {CLINICAL_STARTER_CARDS.slice(0, 3).map((card) => (
                    <button
                      key={card.prompt}
                      type="button"
                      className={styles.starterBtn}
                      disabled={busy}
                      onClick={() => void chat.ask(card.prompt)}
                    >
                      <strong>{card.tag}:</strong> {card.prompt}
                    </button>
                  ))}
                </div>
              </div>
            ) : (
              chat.turns.map((turn) => <TurnView key={turn.key} turn={turn} onCitation={setOpenedCite} />)
            )}
          </div>

          <form onSubmit={submit} className={styles.composer}>
            <Textarea
              className={styles.input}
              aria-label="Nhập câu hỏi phác đồ lâm sàng"
              placeholder="Hỏi nhanh phác đồ, ngưỡng chỉ số, xử trí (Enter để gửi)…"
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
              maxLength={1000}
              autosize
              minRows={1}
              maxRows={4}
            />
            {busy ? (
              <Button variant="default" size="sm" leftSection={<IconSquare size={14} />} onClick={chat.stop}>
                {t('assistant.stop')}
              </Button>
            ) : (
              <Button type="submit" size="sm" leftSection={<IconSend size={14} />} disabled={!valid || busy}>
                {t('assistant.ask')}
              </Button>
            )}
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
          onClick={() => setOpen(true)}
        >
          Trợ lý AI phác đồ
        </Button>
      )}
      <KbDocumentModal
        documentId={openedCite?.documentId}
        fallbackTitle={openedCite?.title}
        citation={openedCite}
        onClose={() => setOpenedCite(undefined)}
      />
    </div>
  );
}
