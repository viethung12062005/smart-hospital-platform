import { Box, Button, Divider, Group, Modal, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import type { Appointment, Slot } from '@medplum/fhirtypes';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { ApiError, newIdempotencyKey } from '@/api/client';
import { refId } from '@/api/fhir';
import { blockSlot, generateSlots, participantRef, unblockSlot } from '@/api/scheduling';
import { VN_TIMEZONE, vnTime } from '@/api/vnTime';
import { ProblemAlert, StatusChip } from '@/components/ui';
import { resolveParticipantName } from '@/hooks/useDirectoryNames';

export const MAX_REASON_LENGTH = 200;

/** S7: generate slots for a date range of the selected doctor's active schedule. */
export function GenerateSlotsModal(props: { scheduleId: string; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // The server checks `from >= today` in Vietnam time, so the defaults use the Vietnam day.
  const today = dayjs().tz(VN_TIMEZONE).startOf('day');
  const [from, setFrom] = useState(today.format('YYYY-MM-DD'));
  const [to, setTo] = useState(today.add(30, 'day').format('YYYY-MM-DD'));

  const mut = useMutation({
    mutationFn: () => generateSlots(props.scheduleId, from, to),
    onSuccess: (r) => {
      notifications.show({
        color: 'teal',
        message: t('schedule.generated', { created: r.created, skipped: r.skippedExisting }),
      });
      void queryClient.invalidateQueries({ queryKey: ['schedule'] });
      props.onClose();
    },
  });

  return (
    <Modal opened onClose={props.onClose} title={t('schedule.generateTitle')} centered>
      <form
        noValidate
        onSubmit={(e: FormEvent) => {
          e.preventDefault();
          mut.mutate();
        }}
      >
        <Stack gap="sm">
          <ProblemAlert error={mut.error} />
          <Text size="sm" c="dimmed">
            {t('schedule.generateHint')}
          </Text>
          <TextInput
            type="date"
            label={t('schedule.generateFrom')}
            value={from}
            onChange={(e) => setFrom(e.currentTarget.value)}
          />
          <TextInput
            type="date"
            label={t('schedule.generateTo')}
            value={to}
            onChange={(e) => setTo(e.currentTarget.value)}
          />
          <Group justify="flex-end">
            <Button variant="default" onClick={props.onClose}>
              {t('common.cancel')}
            </Button>
            <Button type="submit" loading={mut.isPending}>
              {t('schedule.generateSubmit')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}

/** S9 / S10: view booked appointment details + patient record link, or (nurse/admin) block/unblock a slot. */
export function SlotModal(props: {
  slot: Slot;
  canManage?: boolean;
  appointment?: Appointment;
  patientNames?: ReadonlyMap<string, string>;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { slot, canManage = true, appointment, patientNames } = props;
  const patientId = appointment ? refId(participantRef(appointment, 'Patient')) : undefined;
  const [reason, setReason] = useState('');
  const [submitted, setSubmitted] = useState(false);
  // One key per user click, reused when the same click is retried.
  const key = useRef(newIdempotencyKey());
  const blocked = slot.status === 'busy-unavailable';

  const done = (message: string) => {
    notifications.show({ color: 'teal', message });
    void queryClient.invalidateQueries({ queryKey: ['schedule'] });
    props.onClose();
  };
  // 412: the slot changed since the calendar loaded it. Show the error, reload the calendar and close,
  // so the next attempt starts from the fresh slot and its new version.
  const onError = (e: Error) => {
    if (e instanceof ApiError && e.status === 412) {
      notifications.show({ color: 'red', message: e.message });
      void queryClient.invalidateQueries({ queryKey: ['schedule'] });
      props.onClose();
    }
  };
  const blockMut = useMutation({
    mutationFn: () => blockSlot(slot, reason.trim(), key.current),
    onSuccess: () => done(t('schedule.slotBlocked')),
    onError,
    onSettled: () => {
      key.current = newIdempotencyKey();
    },
  });
  const unblockMut = useMutation({
    mutationFn: () => unblockSlot(slot, key.current),
    onSuccess: () => done(t('schedule.slotUnblocked')),
    onError,
    onSettled: () => {
      key.current = newIdempotencyKey();
    },
  });

  const trimmed = reason.trim();
  const reasonInvalid = trimmed.length < 1 || trimmed.length > MAX_REASON_LENGTH;

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (blocked) {
      unblockMut.mutate();
      return;
    }
    setSubmitted(true);
    if (!reasonInvalid) blockMut.mutate();
  };

  return (
    <Modal
      opened
      onClose={props.onClose}
      centered
      title={t('schedule.slotDialogTitle', {
        time: `${vnTime(slot.start)}–${vnTime(slot.end)}`,
        date: slot.start ? dayjs(slot.start).tz(VN_TIMEZONE).format('DD/MM/YYYY') : '',
      })}
    >
      <form noValidate onSubmit={submit}>
        <Stack gap="sm">
          <ProblemAlert error={blockMut.error ?? unblockMut.error} />
          <Text size="sm">
            {t('schedule.slotStatus')}: {t(`status.${slot.status}`)}
          </Text>
          {appointment && (
            <Box
              p="sm"
              style={{
                backgroundColor: '#F8FAFC',
                border: '1px solid #CBD5E1',
                borderRadius: '6px',
              }}
            >
              <Stack gap={6}>
                <Group justify="space-between" gap="xs">
                  <Text size="sm" fw={600}>
                    {t('appt.patient')}: {resolveParticipantName(appointment, 'Patient', patientNames)}
                  </Text>
                  <StatusChip status={appointment.status} />
                </Group>
                {appointment.description && (
                  <Text size="xs" c="dimmed">
                    {t('queue.slotReasonNote')}: {appointment.description}
                  </Text>
                )}
                {patientId && (
                  <Group gap="xs" mt={4}>
                    <Button size="xs" component={Link} to={`/patients/${patientId}`} onClick={props.onClose}>
                      {t('queue.viewPatient')}
                    </Button>
                    <Button size="xs" variant="light" component={Link} to="/queue" onClick={props.onClose}>
                      {t('queue.openQueue')}
                    </Button>
                  </Group>
                )}
              </Stack>
            </Box>
          )}
          {canManage ? (
            <>
              {appointment && <Divider />}
              {blocked ? (
                slot.comment && <Text size="sm">{slot.comment}</Text>
              ) : (
                <Textarea
                  label={t('schedule.slotReason')}
                  placeholder={t('schedule.slotReasonPlaceholder')}
                  value={reason}
                  onChange={(e) => setReason(e.currentTarget.value)}
                  error={submitted && reasonInvalid ? t('schedule.errReasonRequired') : undefined}
                  autosize
                  minRows={2}
                />
              )}
              <Group justify="flex-end">
                <Button variant="default" onClick={props.onClose}>
                  {t('common.cancel')}
                </Button>
                <Button type="submit" loading={blockMut.isPending || unblockMut.isPending}>
                  {blocked ? t('schedule.unblock') : t('schedule.block')}
                </Button>
              </Group>
            </>
          ) : (
            <Group justify="flex-end">
              <Button variant="default" onClick={props.onClose}>
                {t('common.close')}
              </Button>
            </Group>
          )}
        </Stack>
      </form>
    </Modal>
  );
}
