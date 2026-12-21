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
import { IconAlertTriangle, IconCalendarOff, IconClock, IconSend } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { ApiError, newIdempotencyKey } from '@/api/client';
import { refId } from '@/api/fhir';
import {
  blockSlot,
  generateSlots,
  participantRef,
  searchSlots,
  submitLeaveRequest,
  unblockSlot,
  type LeaveShift,
} from '@/api/scheduling';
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
  const todayIso = today.format('YYYY-MM-DD');
  const maxToIso = today.add(30, 'day').format('YYYY-MM-DD');
  const [from, setFrom] = useState(todayIso);
  const [to, setTo] = useState(maxToIso);
  const [rangeError, setRangeError] = useState(false);

  const fromValid = Boolean(from && from >= todayIso && from <= maxToIso);
  const toValid = Boolean(to && to >= from && to <= maxToIso);
  const rangeOk = fromValid && toValid;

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
          if (!rangeOk) {
            setRangeError(true);
            return;
          }
          setRangeError(false);
          mut.mutate();
        }}
      >
        <Stack gap="sm">
          <ProblemAlert error={mut.error} />
          {rangeError && !rangeOk && (
            <Alert color="red" title="Dữ liệu không hợp lệ.">
              Khoảng ngày sinh slot phải bắt đầu từ hôm nay ({today.format('DD/MM/YYYY')}) và kết thúc không quá 30 ngày
              tới ({today.add(30, 'day').format('DD/MM/YYYY')}).
            </Alert>
          )}
          <Text size="sm" c="dimmed">
            {t('schedule.generateHint')}
          </Text>
          <TextInput
            type="date"
            label={t('schedule.generateFrom')}
            min={todayIso}
            max={maxToIso}
            value={from}
            onChange={(e) => {
              setFrom(e.currentTarget.value);
              setRangeError(false);
            }}
          />
          <TextInput
            type="date"
            label={t('schedule.generateTo')}
            min={from || todayIso}
            max={maxToIso}
            value={to}
            onChange={(e) => {
              setTo(e.currentTarget.value);
              setRangeError(false);
            }}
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

/** S9 / S10: view booked appointment details + patient record link, or block/unblock a single slot. */
export function SlotModal(props: {
  slot: Slot;
  canManage?: boolean;
  isDoctor?: boolean;
  appointment?: Appointment;
  patientNames?: ReadonlyMap<string, string>;
  onRequestLeave?: (dateStr: string) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { slot, canManage = true, isDoctor = false, appointment, patientNames, onRequestLeave } = props;
  const patientId = appointment ? refId(participantRef(appointment, 'Patient')) : undefined;
  const [reason, setReason] = useState('');
  const [submitted, setSubmitted] = useState(false);
  // One key per user click, reused when the same click is retried.
  const key = useRef(newIdempotencyKey());
  const blocked = slot.status === 'busy-unavailable';
  const isBusy = slot.status === 'busy';

  const slotDateVn = slot.start ? dayjs(slot.start).tz(VN_TIMEZONE).format('YYYY-MM-DD') : '';
  const tomorrowVn = dayjs().tz(VN_TIMEZONE).add(1, 'day').format('YYYY-MM-DD');
  const minutesUntilStart = slot.start ? dayjs(slot.start).diff(dayjs(), 'minute') : -1;
  const doctorTooLate = isDoctor && minutesUntilStart < 240;
  const doctorApprovedLeaveLocked =
    isDoctor && blocked && Boolean((slot.comment ?? '').startsWith('Nghỉ phép đã duyệt:'));
  const doctorCannotMutate = doctorTooLate || doctorApprovedLeaveLocked || isBusy;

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
          <ProblemAlert
            error={blockMut.error ?? unblockMut.error}
            messages={{
              'cancellation-too-late': 'Bác sĩ chỉ được tự chặn hoặc mở lại slot lẻ trước giờ khám ít nhất 4 giờ.',
              'outside-booking-window':
                'Bác sĩ chỉ được tự chặn nhanh tối đa 2 slot lẻ mỗi ngày. Để nghỉ theo ca hoặc nhiều ngày, vui lòng gửi Đơn xin nghỉ phép.',
            }}
          />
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
          {isBusy && (
            <Alert color="blue" variant="light">
              Khung giờ này đã có bệnh nhân đặt lịch khám. Không thể chặn trực tiếp; nếu cần nghỉ vào giờ này vui lòng
              đổi hoặc hủy lịch hẹn cho bệnh nhân tại mục Hàng đợi trước.
            </Alert>
          )}
          {canManage && !isBusy ? (
            <>
              {appointment && <Divider />}
              {isDoctor && (
                <Alert
                  color={doctorApprovedLeaveLocked ? 'gray' : doctorTooLate ? 'orange' : undefined}
                  variant="light"
                  icon={<IconClock size={16} />}
                  title={
                    doctorApprovedLeaveLocked
                      ? 'Thuộc đơn nghỉ phép đã phê duyệt'
                      : doctorTooLate
                        ? 'Đã qua thời hạn tự chặn nhanh (< 4 giờ trước giờ khám)'
                        : 'Chặn nhanh 1 slot lẻ (trước ≥ 4 giờ · tối đa 2 slot lẻ/ngày)'
                  }
                >
                  <Stack gap={6}>
                    <Text size="xs">
                      {doctorApprovedLeaveLocked
                        ? 'Khung giờ này đã được khóa theo Đơn xin nghỉ phép được duyệt. Nếu cần đi làm lại, vui lòng báo Điều dưỡng điều phối hoặc Quản trị viên mở lại.'
                        : doctorTooLate
                          ? 'Bác sĩ chỉ được tự chặn hoặc mở nhanh 1 slot lẻ khi còn trước giờ khám ít nhất 4 giờ. Với thay đổi sát giờ, vui lòng báo trực tiếp Điều dưỡng điều phối.'
                          : 'Nếu cần nghỉ cả buổi sáng, buổi chiều hoặc nhiều ngày, vui lòng gửi Đơn xin nghỉ phép để Điều dưỡng điều phối / Quản trị viên phê duyệt và khóa lịch đồng bộ.'}
                    </Text>
                    {!doctorApprovedLeaveLocked && onRequestLeave && slotDateVn >= tomorrowVn && (
                      <Group>
                        <Button
                          type="button"
                          size="compact-xs"
                          variant="light"
                          leftSection={<IconSend size={13} />}
                          onClick={() => {
                            props.onClose();
                            onRequestLeave(slotDateVn);
                          }}
                        >
                          Gửi đơn xin nghỉ phép ngày này
                        </Button>
                      </Group>
                    )}
                  </Stack>
                </Alert>
              )}
              {blocked
                ? slot.comment && <Text size="sm">{slot.comment}</Text>
                : !doctorCannotMutate && (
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
                <Button
                  type="submit"
                  loading={blockMut.isPending || unblockMut.isPending}
                  disabled={doctorCannotMutate}
                >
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

export type BatchShift = 'all' | 'morning' | 'afternoon' | 'evening';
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
  if (shift === 'morning') return hour < 12;
  if (shift === 'afternoon') return hour >= 12 && hour < 17;
  return hour >= 17;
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
                { value: 'afternoon', label: 'Ca chiều (12:00–17:00)' },
                { value: 'evening', label: 'Ca tối (≥ 17:00)' },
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

const LEAVE_REQUEST_PRESETS = [
  'Nghỉ phép năm',
  'Đi công tác / Hội thảo',
  'Họp chuyên môn',
  'Hội chẩn liên viện',
  'Việc gia đình cá nhân',
] as const;

export const MAX_LEAVE_REASON_LENGTH = 300;

/**
 * S20: Doctor submits a timebound shift or multi-day leave request (>= 1 day advance notice)
 * for Nurse Coordinator or Administrator review & automatic batch slot blocking.
 */
export function LeaveRequestModal(props: {
  readonly scheduleId: string;
  readonly practitionerId: string;
  readonly initialFrom?: string;
  readonly initialTo?: string;
  readonly initialShift?: LeaveShift;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const tomorrowVn = dayjs().tz(VN_TIMEZONE).add(1, 'day').format('YYYY-MM-DD');
  const maxHorizonVn = dayjs().tz(VN_TIMEZONE).add(90, 'day').format('YYYY-MM-DD');

  const defaultFrom = props.initialFrom && props.initialFrom >= tomorrowVn ? props.initialFrom : tomorrowVn;
  const defaultTo = props.initialTo && props.initialTo >= defaultFrom ? props.initialTo : defaultFrom;

  const [from, setFrom] = useState(defaultFrom);
  const [to, setTo] = useState(defaultTo);
  const [shift, setShift] = useState<LeaveShift>(props.initialShift ?? 'all');
  const [reason, setReason] = useState('');
  const [submitted, setSubmitted] = useState(false);

  const beforeTomorrow = Boolean(from && from < tomorrowVn);
  const beyondHorizon = Boolean(to && to > maxHorizonVn);
  const rangeValid = Boolean(from && to && !dayjs(to).isBefore(dayjs(from), 'day'));
  const rangeDays = rangeValid ? dayjs(to).diff(dayjs(from), 'day') + 1 : 0;
  const rangeTooLong = rangeDays > 30;
  const datesOk = !beforeTomorrow && !beyondHorizon && rangeValid && !rangeTooLong;

  const rangeSlots = useQuery({
    queryKey: ['leave-request-preview', props.practitionerId, from, to],
    queryFn: () =>
      searchSlots({
        practitioner: props.practitionerId,
        from,
        to: dayjs(to).add(1, 'day').format('YYYY-MM-DD'),
        status: 'free,busy,busy-unavailable',
      }),
    enabled: datesOk && Boolean(props.practitionerId),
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
  const bookedSlots = useMemo(() => matchingInShift.filter((s) => s.status === 'busy'), [matchingInShift]);
  const blockedSlots = useMemo(() => matchingInShift.filter((s) => s.status === 'busy-unavailable'), [matchingInShift]);

  const trimmedReason = reason.trim();
  const reasonInvalid = trimmedReason.length < 1 || trimmedReason.length > MAX_LEAVE_REASON_LENGTH;

  const submitMut = useMutation({
    mutationFn: () =>
      submitLeaveRequest(props.scheduleId, {
        fromDate: from,
        toDate: to,
        shift,
        reason: trimmedReason,
      }),
    onSuccess: () => {
      notifications.show({
        color: 'teal',
        message: 'Đã gửi đơn xin nghỉ phép chờ Điều dưỡng điều phối / Quản trị viên phê duyệt.',
      });
      void queryClient.invalidateQueries({ queryKey: ['leave-requests'] });
      void queryClient.invalidateQueries({ queryKey: ['schedule'] });
      props.onClose();
    },
  });

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    setSubmitted(true);
    if (!datesOk || reasonInvalid) return;
    submitMut.mutate();
  };

  return (
    <Modal
      opened
      onClose={props.onClose}
      centered
      size="lg"
      title={
        <Group gap="xs">
          <IconSend size={18} color="var(--shp-teal)" />
          <Text fw={700}>Gửi đơn xin nghỉ phép theo ca / nhiều ngày</Text>
        </Group>
      }
    >
      <form noValidate onSubmit={handleSubmit}>
        <Stack gap="sm">
          <ProblemAlert
            error={rangeSlots.error ?? submitMut.error}
            messages={{
              'invalid-state-transition': 'Đã có đơn xin nghỉ phép đang chờ duyệt trùng với khoảng ngày này.',
            }}
          />

          <Alert variant="light" icon={<IconClock size={16} />} title="Quy trình phê duyệt & thời hạn báo trước">
            Đơn xin nghỉ theo ca hoặc cả ngày phải gửi <strong>trước ít nhất 1 ngày</strong> (từ ngày mai trở đi, tối đa
            30 ngày/đơn). Sau khi <strong>Điều dưỡng điều phối</strong> hoặc <strong>Quản trị viên</strong> phê duyệt,
            hệ thống sẽ tự động khóa toàn bộ khung giờ trống tương ứng.
          </Alert>

          <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
            <TextInput
              type="date"
              label="Nghỉ từ ngày"
              min={tomorrowVn}
              max={maxHorizonVn}
              value={from}
              onChange={(e) => {
                const next = e.currentTarget.value;
                setFrom(next);
                if (to && next && to < next) setTo(next);
              }}
              error={
                beforeTomorrow ? 'Đơn xin nghỉ phép phải gửi trước ít nhất 1 ngày (từ ngày mai trở đi).' : undefined
              }
            />
            <TextInput
              type="date"
              label="Đến hết ngày"
              min={from || tomorrowVn}
              max={maxHorizonVn}
              value={to}
              onChange={(e) => setTo(e.currentTarget.value)}
              error={
                !rangeValid
                  ? 'Ngày kết thúc phải từ ngày bắt đầu trở đi.'
                  : rangeTooLong
                    ? 'Mỗi đơn xin nghỉ tối đa 30 ngày.'
                    : beyondHorizon
                      ? 'Chỉ đăng ký nghỉ trước tối đa 90 ngày.'
                      : undefined
              }
            />
          </SimpleGrid>

          <div>
            <Text size="sm" fw={500} mb={4}>
              Buổi / Ca xin nghỉ
            </Text>
            <SegmentedControl
              fullWidth
              value={shift}
              onChange={(v) => setShift(v as LeaveShift)}
              data={[
                { value: 'all', label: 'Cả ngày' },
                { value: 'morning', label: 'Ca sáng (< 12:00)' },
                { value: 'afternoon', label: 'Ca chiều (12:00–17:00)' },
                { value: 'evening', label: 'Ca tối (≥ 17:00)' },
              ]}
            />
          </div>

          <Stack gap={6}>
            <Group gap={6} wrap="wrap">
              <Text size="xs" c="dimmed">
                Chọn nhanh lý do:
              </Text>
              {LEAVE_REQUEST_PRESETS.map((preset) => (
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
              label="Lý do xin nghỉ"
              placeholder="Ví dụ: Tham dự Hội thảo Tim mạch Quốc gia / Nghỉ phép năm"
              value={reason}
              onChange={(e) => setReason(e.currentTarget.value)}
              error={submitted && reasonInvalid ? 'Vui lòng nhập lý do xin nghỉ (1–300 ký tự).' : undefined}
              autosize
              minRows={2}
            />
          </Stack>

          <Box
            p="sm"
            style={{
              backgroundColor: 'var(--shp-bg)',
              border: '1px solid var(--shp-hair)',
              borderRadius: '8px',
            }}
          >
            {!datesOk ? (
              <Text size="xs" c="dimmed">
                Chọn khoảng ngày hợp lệ (từ ngày mai trở đi) để xem trước số khung giờ bị ảnh hưởng.
              </Text>
            ) : rangeSlots.isLoading ? (
              <Loading />
            ) : (
              <Group justify="space-between" wrap="wrap" gap="xs">
                <Text size="sm" fw={600}>
                  Dự kiến tự động khóa khi được duyệt: {freeSlots.length} slot trống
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
            )}
          </Box>

          {datesOk && bookedSlots.length > 0 && (
            <Alert
              color="orange"
              variant="light"
              icon={<IconAlertTriangle size={16} />}
              title={`Có ${bookedSlots.length} lịch hẹn bệnh nhân đã đặt trong khoảng nghỉ`}
            >
              Hệ thống không tự hủy lịch của bệnh nhân. Khi đơn nghỉ được duyệt, Điều dưỡng điều phối sẽ thấy cảnh báo
              này để chủ động liên hệ dời lịch cho bệnh nhân.
            </Alert>
          )}

          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={props.onClose} disabled={submitMut.isPending}>
              {t('common.cancel')}
            </Button>
            <Button type="submit" leftSection={<IconSend size={15} />} loading={submitMut.isPending}>
              Gửi đơn chờ phê duyệt
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
