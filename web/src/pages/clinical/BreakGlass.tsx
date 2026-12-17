import { Alert, Button, Group, Modal, Paper, Text, Textarea } from '@mantine/core';
import { IconAlarm, IconShieldExclamation } from '@tabler/icons-react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { startBreakGlass, type LiveBreakGlassSession } from '@/api/clinical';
import { ProblemAlert } from '@/components/ui';
import { BREAK_GLASS_KEY, formatRemaining, useBreakGlass, useBreakGlassSessions } from './breakGlassSessions';

/** C20 reason length (09 §3): long enough for the DPO to review. */
export const REASON_MIN = 20;
export const REASON_MAX = 500;

/** Reason dialog of the break-glass flow (US-034, C20): opens a 60-minute read-only session for this patient. */
export function BreakGlassDialog(props: {
  readonly patientId: string;
  readonly opened: boolean;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [reason, setReason] = useState('');
  const length = reason.trim().length;
  const valid = length >= REASON_MIN && length <= REASON_MAX;
  const start = useMutation({
    mutationFn: () => startBreakGlass(props.patientId, reason.trim()),
    onSuccess: async (session) => {
      // show the banner at once; the refetch below then takes the server's list
      await queryClient.cancelQueries({ queryKey: [BREAK_GLASS_KEY] });
      queryClient.setQueriesData<LiveBreakGlassSession[]>({ queryKey: [BREAK_GLASS_KEY] }, (current) => [
        ...(current ?? []),
        { patientId: props.patientId, expiresAt: session.expiresAt },
      ]);
      setReason('');
      props.onClose();
      // the reads that were refused now pass, inside the session
      await queryClient.invalidateQueries();
    },
  });

  return (
    <Modal opened={props.opened} onClose={props.onClose} title={t('breakGlass.title')} size="lg">
      <Alert color="orange" variant="light" icon={<IconShieldExclamation size={18} />} mb="md">
        {t('breakGlass.warning')}
      </Alert>
      <Textarea
        label={t('breakGlass.reason')}
        description={t('breakGlass.reasonHint', { min: REASON_MIN, max: REASON_MAX })}
        value={reason}
        onChange={(e) => setReason(e.currentTarget.value)}
        autosize
        minRows={3}
        maxLength={REASON_MAX}
        error={length > 0 && length < REASON_MIN ? t('breakGlass.reasonTooShort', { min: REASON_MIN }) : undefined}
        required
      />
      <Text size="xs" c="dimmed" ta="right" mt={4}>
        {t('breakGlass.counter', { count: length, max: REASON_MAX })}
      </Text>
      <ProblemAlert error={start.error} />
      <Group justify="flex-end" mt="md">
        <Button variant="default" onClick={props.onClose}>
          {t('common.close')}
        </Button>
        <Button color="orange" disabled={!valid} loading={start.isPending} onClick={() => start.mutate()}>
          {t('breakGlass.start')}
        </Button>
      </Group>
    </Modal>
  );
}

/**
 * Mounted once for the whole app. When a session ends (its time passes, or the server stops listing it) it removes
 * every cached read and write result, so each screen needs a fresh authorized read before it shows anything.
 * Everything is dropped, not a list of keys: encounters, observations and lists are not all keyed by patient.
 */
export function BreakGlassGuard() {
  const queryClient = useQueryClient();
  const { sessions } = useBreakGlassSessions();
  const live = useRef<readonly LiveBreakGlassSession[]>([]);
  useEffect(() => {
    if (!sessions) return undefined;
    const end = () => {
      live.current = [];
      queryClient.getMutationCache().clear();
      void queryClient.resetQueries();
    };
    const dropped = live.current.some((known) => !sessions.some((s) => s.patientId === known.patientId));
    live.current = sessions.filter((s) => Date.parse(s.expiresAt) > Date.now());
    if (dropped) {
      end();
      return undefined;
    }
    if (live.current.length === 0) return undefined;
    // watched here, not by a screen: a session also ends while no screen of the patient is open
    const first = Math.min(...live.current.map((s) => Date.parse(s.expiresAt)));
    const timer = setInterval(() => {
      if (Date.now() < first) return;
      clearInterval(timer);
      end();
    }, 500);
    return () => clearInterval(timer);
  }, [sessions, queryClient]);
  return null;
}

/**
 * Shown on every screen of the patient while the emergency session lasts (WEB-24 "banner visible for whole session"):
 * read-only access, the time left, and that the access is audited.
 */
export function BreakGlassBanner(props: { readonly patientId: string }) {
  const { t } = useTranslation();
  const { remainingMs, error } = useBreakGlass(props.patientId);
  if (remainingMs === undefined) return <ProblemAlert error={error} />;
  // A labelled region, not an Alert: Mantine's Alert is role="alert" (assertive live region), which would make a
  // screen reader announce the countdown every second.
  return (
    <Paper role="region" aria-label={t('breakGlass.bannerLabel')} bg="orange.7" c="white" p="sm" radius="sm" mb="md">
      <Group gap="sm" wrap="nowrap" align="flex-start">
        <IconAlarm size={20} aria-hidden />
        <div>
          <Text fw={700}>{t('breakGlass.bannerTitle', { time: formatRemaining(remainingMs) })}</Text>
          <Text size="sm">{t('breakGlass.bannerText')}</Text>
        </div>
      </Group>
    </Paper>
  );
}
