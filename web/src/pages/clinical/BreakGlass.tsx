import { Alert, Button, Group, Modal, Paper, Text, Textarea } from '@mantine/core';
import { IconAlarm, IconShieldExclamation } from '@tabler/icons-react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { startBreakGlass } from '@/api/clinical';
import { useAuth } from '@/auth/useAuth';
import { ProblemAlert } from '@/components/ui';
import {
  formatRemaining,
  onBreakGlassExpired,
  rememberBreakGlass,
  restoreBreakGlass,
  useBreakGlass,
} from './breakGlassSessions';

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
      rememberBreakGlass(props.patientId, session.expiresAt);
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
 * Mounted once for the whole app. After a reload it restores the signed-in user's sessions; when a session expires it
 * removes every cached read and write result, so each screen needs a fresh authorized read before it shows anything.
 * Everything is dropped, not a list of keys: encounters, observations and lists are not all keyed by patient.
 */
export function BreakGlassGuard() {
  const sub = useAuth().user?.sub;
  const queryClient = useQueryClient();
  useEffect(
    () =>
      onBreakGlassExpired(() => {
        queryClient.getMutationCache().clear();
        void queryClient.resetQueries();
      }),
    [queryClient],
  );
  useEffect(() => {
    if (sub) restoreBreakGlass(sub);
  }, [sub]);
  return null;
}

/**
 * Shown on every screen of the patient while the emergency session lasts (WEB-24 "banner visible for whole session"):
 * read-only access, the time left, and that the access is audited.
 */
export function BreakGlassBanner(props: { readonly patientId: string }) {
  const { t } = useTranslation();
  const session = useBreakGlass(props.patientId);
  if (!session) return null;
  // A labelled region, not an Alert: Mantine's Alert is role="alert" (assertive live region), which would make a
  // screen reader announce the countdown every second.
  return (
    <Paper role="region" aria-label={t('breakGlass.bannerLabel')} bg="orange.7" c="white" p="sm" radius="sm" mb="md">
      <Group gap="sm" wrap="nowrap" align="flex-start">
        <IconAlarm size={20} aria-hidden />
        <div>
          <Text fw={700}>{t('breakGlass.bannerTitle', { time: formatRemaining(session.remainingMs) })}</Text>
          <Text size="sm">{t('breakGlass.bannerText')}</Text>
        </div>
      </Group>
    </Paper>
  );
}
