import {
  Alert,
  Badge,
  Box,
  Button,
  Divider,
  Group,
  Modal,
  SegmentedControl,
  SimpleGrid,
  Stack,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import type { Appointment, Slot } from '@medplum/fhirtypes';
import { IconAlertTriangle, IconCalendarOff } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { ApiError, newIdempotencyKey } from '@/api/client';
import { refId } from '@/api/fhir';
import { blockSlot, generateSlots, participantRef, searchSlots, unblockSlot } from '@/api/scheduling';
import { VN_TIMEZONE, vnTime } from '@/api/vnTime';
import { Loading, ProblemAlert, StatusChip } from '@/components/ui';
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

export type BatchShift = 'all' | 'morning' | 'afternoon';
export type BatchActionMode = 'block' | 'unblock';

const QUICK_LEAVE_REASONS = [
  'Nghỉ phép',
  'Họp chuyên môn',
  'Hội chẩn liên khoa',
  'Đi công tác / Hội thảo',
  'Bận công tác đột xuất',
] as const;

function matchesShift(slot: Slot, shift: BatchShift): boolean {
  if (shift === 'all' || !slot.start) return true;
  const hour = dayjs(slot.start).tz(VN_TIMEZONE).hour();
  return shift === 'morning' ? hour < 12 : hour >= 12;
}

async function runInBatches<T>(items: readonly T[], concurrency: number, worker: (item: T) => Promise<void>) {
  let cursor = 0;
  const runners = Array.from({ length: Math.min(concurrency, items.length) }, async () => {
    while (cursor < items.length) {
      const idx = cursor++;
      const item = items[idx];
      if (item !== undefined) await worker(item);
    }
  });
  await Promise.all(runners);
}

/**
 * Batch block / unblock slots by shift (full day / morning / afternoon) and date range (S9 / S10),
 * so doctors and nurses never have to click 15-minute slots one by one when taking leave.
 */
export function BatchBlockModal(props: {
  readonly practitionerId: string;
  readonly initialFrom: string;
  readonly initialTo: string;
  readonly initialMode?: BatchActionMode;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [mode, setMode] = useState<BatchActionMode>(props.initialMode ?? 'block');
  const [from, setFrom] = useState(props.initialFrom);
  const [to, setTo] = useState(props.initialTo);
  const [shift, setShift] = useState<BatchShift>('all');
  const [reason, setReason] = useState('');
  const [submitted, setSubmitted] = useState(false);

  const rangeValid = Boolean(from && to && !dayjs(to).isBefore(dayjs(from), 'day'));
  const rangeDays = rangeValid ? dayjs(to).diff(dayjs(from), 'day') + 1 : 0;
  const rangeTooLong = rangeDays > 31;

  const rangeSlots = useQuery({
    queryKey: ['schedule-batch-preview', props.practitionerId, from, to],
    queryFn: () =>
      searchSlots({
        practitioner: props.practitionerId,
        from,
        to: dayjs(to).add(1, 'day').format('YYYY-MM-DD'),
        status: 'free,busy,busy-unavailable',
      }),
    enabled: rangeValid && !rangeTooLong && Boolean(props.practitionerId),
  });

  const matchingInShift = useMemo(
    () =>
      (rangeSlots.data ?? []).filter((s) => {
        if (!s.start) return false;
        const d = dayjs(s.start).tz(VN_TIMEZONE).format('YYYY-MM-DD');
        return d >= from && d <= to && matchesShift(s, shift);
      }),
    [rangeSlots.data, from, to, shift],
  );

  const freeSlots = useMemo(() => matchingInShift.filter((s) => s.status === 'free'), [matchingInShift]);
  const blockedSlots = useMemo(() => matchingInShift.filter((s) => s.status === 'busy-unavailable'), [matchingInShift]);
  const bookedSlots = useMemo(() => matchingInShift.filter((s) => s.status === 'busy'), [matchingInShift]);

  const targets = mode === 'block' ? freeSlots : blockedSlots;
  const trimmedReason = reason.trim();
  const reasonInvalid = mode === 'block' && (trimmedReason.length < 1 || trimmedReason.length > MAX_REASON_LENGTH);

  const batchMut = useMutation({
    mutationFn: async () => {
      let succeeded = 0;
      let skipped = 0;
      await runInBatches(targets, 6, async (slot) => {
        try {
          if (mode === 'block') {
            await blockSlot(slot, trimmedReason, newIdempotencyKey());
          } else {
            await unblockSlot(slot, newIdempotencyKey());
          }
          succeeded += 1;
        } catch (err) {
          if (err instanceof ApiError && (err.status === 409 || err.status === 412)) {
            skipped += 1;
            return;
          }
          throw err;
        }
      });
      return { succeeded, skipped };
    },
    onSuccess: ({ succeeded, skipped }) => {
      const actionText =
        mode === 'block' ? `Đã chặn ${succeeded} khung giờ khám` : `Đã mở lại ${succeeded} khung giờ khám`;
      const suffix = skipped > 0 ? ` (${skipped} khung giờ vừa thay đổi được bỏ qua)` : '';
      notifications.show({ color: 'teal', message: `${actionText}${suffix}.` });
      void queryClient.invalidateQueries({ queryKey: ['schedule'] });
      props.onClose();
    },
  });

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    setSubmitted(true);
    if (!rangeValid || rangeTooLong || reasonInvalid || targets.length === 0) return;
    batchMut.mutate();
  };

  return (
    <Modal
      opened
      onClose={props.onClose}
      centered
      size="lg"
      title={
        <Group gap="xs">
          <IconCalendarOff size={18} color="var(--shp-teal)" />
          <Text fw={700}>Báo nghỉ / Chặn hoặc mở lịch nhanh theo ca</Text>
        </Group>
      }
    >
      <form noValidate onSubmit={handleSubmit}>
        <Stack gap="sm">
          <ProblemAlert error={rangeSlots.error ?? batchMut.error} />

          <SegmentedControl
            fullWidth
            value={mode}
            onChange={(v) => setMode(v as BatchActionMode)}
            data={[
              { value: 'block', label: 'Chặn lịch nghỉ' },
              { value: 'unblock', label: 'Mở lại lịch đã chặn' },
            ]}
          />

          <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
            <TextInput
              type="date"
              label="Từ ngày"
              value={from}
              onChange={(e) => setFrom(e.currentTarget.value)}
              error={!rangeValid ? 'Ngày kết thúc phải từ ngày bắt đầu trở đi.' : undefined}
            />
            <TextInput
              type="date"
              label="Đến ngày"
              value={to}
              onChange={(e) => setTo(e.currentTarget.value)}
              error={rangeTooLong ? 'Chọn tối đa 31 ngày mỗi lần thao tác.' : undefined}
            />
          </SimpleGrid>

          <div>
            <Text size="sm" fw={500} mb={4}>
              Ca làm việc trong ngày
            </Text>
            <SegmentedControl
              fullWidth
              value={shift}
              onChange={(v) => setShift(v as BatchShift)}
              data={[
                { value: 'all', label: 'Cả ngày' },
                { value: 'morning', label: 'Ca sáng (< 12:00)' },
                { value: 'afternoon', label: 'Ca chiều (≥ 12:00)' },
              ]}
            />
          </div>

          {mode === 'block' && (
            <Stack gap={6}>
              <Group gap={6} wrap="wrap">
                <Text size="xs" c="dimmed">
                  Chọn nhanh lý do:
                </Text>
                {QUICK_LEAVE_REASONS.map((preset) => (
                  <Button
                    key={preset}
                    type="button"
                    size="compact-xs"
                    variant={reason === preset ? 'filled' : 'light'}
                    onClick={() => setReason(preset)}
                  >
                    {preset}
                  </Button>
                ))}
              </Group>
              <Textarea
                label={t('schedule.slotReason')}
                placeholder="Ví dụ: Họp hội đồng chuyên môn / Nghỉ phép"
                value={reason}
                onChange={(e) => setReason(e.currentTarget.value)}
                error={submitted && reasonInvalid ? t('schedule.errReasonRequired') : undefined}
                autosize
                minRows={2}
              />
            </Stack>
          )}

          <Box
            p="sm"
            style={{
              backgroundColor: 'var(--shp-bg)',
              border: '1px solid var(--shp-hair)',
              borderRadius: '8px',
            }}
          >
            {rangeSlots.isLoading ? (
              <Loading />
            ) : (
              <Stack gap={6}>
                <Group justify="space-between" wrap="wrap" gap="xs">
                  <Text size="sm" fw={600}>
                    {mode === 'block'
                      ? `Khung giờ trống sẽ được chặn: ${freeSlots.length} slot`
                      : `Khung giờ đang chặn sẽ được mở lại: ${blockedSlots.length} slot`}
                  </Text>
                  <Group gap={6}>
                    <Badge variant="light">{freeSlots.length} trống</Badge>
                    <Badge variant="light" color="blue">
                      {bookedSlots.length} đã đặt
                    </Badge>
                    <Badge variant="light" color="gray">
                      {blockedSlots.length} đã chặn
                    </Badge>
                  </Group>
                </Group>
                {targets.length === 0 && rangeValid && !rangeTooLong && (
                  <Text size="xs" c="dimmed">
                    {mode === 'block'
                      ? 'Không có khung giờ trống nào trong khoảng ngày / ca đã chọn để chặn.'
                      : 'Không có khung giờ đang bị chặn nào trong khoảng ngày / ca đã chọn để mở lại.'}
                  </Text>
                )}
              </Stack>
            )}
          </Box>

          {mode === 'block' && bookedSlots.length > 0 && (
            <Alert
              color="orange"
              variant="light"
              icon={<IconAlertTriangle size={16} />}
              title={`Giữ nguyên ${bookedSlots.length} khung giờ đã có bệnh nhân đặt`}
            >
              Hệ thống chỉ chặn các khung giờ còn trống và không tự hủy lịch của bệnh nhân đã đặt. Nếu cần nghỉ vào giờ
              đã có hẹn, vui lòng báo điều dưỡng đổi lịch cho bệnh nhân trước.
            </Alert>
          )}

          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={props.onClose} disabled={batchMut.isPending}>
              {t('common.cancel')}
            </Button>
            <Button
              type="submit"
              loading={batchMut.isPending}
              disabled={!rangeValid || rangeTooLong || rangeSlots.isLoading || targets.length === 0}
            >
              {mode === 'block' ? `Chặn ${freeSlots.length} khung giờ` : `Mở lại ${blockedSlots.length} khung giờ`}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
