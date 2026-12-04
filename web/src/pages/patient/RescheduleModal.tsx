import { Alert, Button, Group, Modal, Select, SimpleGrid, Stack, Text, Textarea } from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Appointment, Slot } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { formatName } from '@/api/fhir';
import { participantName, participantRef, rescheduleAppointment, searchDoctors, searchSlots } from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { VN_TIMEZONE, vnDay, vnTime } from '@/api/vnTime';
import { EmptyState, Loading, ProblemAlert } from '@/components/ui';

function formatVnDateTime(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('HH:mm · DD/MM/YYYY') : '';
}

function vnTodayDayjs(): dayjs.Dayjs {
  return dayjs(dayjs().tz(VN_TIMEZONE).format('YYYY-MM-DD'));
}

/**
 * S15 reschedule modal: keeps the old appointment intact if the new slot is taken (409) or < 2h remain (422).
 */
export function RescheduleModal(props: { readonly appointment: Appointment; readonly onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { appointment } = props;

  const today = vnTodayDayjs();
  const maxDay = today.add(30, 'day');
  const specialty = appointment.serviceType?.[0]?.coding?.[0]?.code;
  const initialPractitioner = participantRef(appointment, 'Practitioner')?.replace('Practitioner/', '') ?? null;
  const currentSlotRef = appointment.slot?.[0]?.reference;

  const [practitioner, setPractitioner] = useState<string | null>(initialPractitioner);
  const [date, setDate] = useState<Date | null>(() => {
    const apptDayStr = vnDay(appointment.start);
    if (!apptDayStr) return today.add(1, 'day').toDate();
    const apptDay = dayjs(apptDayStr);
    if (apptDay.isBefore(today)) return today.toDate();
    if (apptDay.isAfter(maxDay)) return maxDay.toDate();
    return apptDay.toDate();
  });
  const [selectedSlot, setSelectedSlot] = useState<Slot | undefined>();
  const [comment, setComment] = useState(appointment.description ?? '');
  const idemKey = useRef<string | undefined>(undefined);
  const submitting = useRef(false);

  const doctors = useQuery({
    queryKey: ['doctors', specialty],
    queryFn: () => searchDoctors(specialty),
    enabled: !!specialty,
  });
  const doctorOptions = useMemo(
    () => (doctors.data ?? []).map((d) => ({ value: d.practitioner.id!, label: formatName(d.practitioner.name) })),
    [doctors.data],
  );

  const day = date ? dayjs(date).startOf('day') : undefined;
  const slots = useQuery({
    queryKey: ['slots', 'reschedule', specialty, practitioner, day?.format('YYYY-MM-DD')],
    queryFn: () =>
      searchSlots({
        specialty,
        practitioner: practitioner ?? undefined,
        from: day!.format('YYYY-MM-DD'),
        to: day!.add(1, 'day').format('YYYY-MM-DD'),
        status: 'free',
      }),
    enabled: !!day && (!!specialty || !!practitioner),
  });
  const availableSlots = (slots.data ?? []).filter((s) => `Slot/${s.id}` !== currentSlotRef);

  const mut = useMutation({
    mutationFn: () => {
      idemKey.current ??= newIdempotencyKey();
      return rescheduleAppointment({
        appointment,
        slotId: selectedSlot!.id!,
        comment,
        idempotencyKey: idemKey.current,
      });
    },
    onSuccess: () => {
      idemKey.current = undefined;
      notifications.show({ color: 'teal', message: t('appt.rescheduled') });
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
      props.onClose();
    },
    onError: (e) => {
      if (isClientError(e)) idemKey.current = undefined;
      if (e instanceof ApiError && e.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      }
      if (e instanceof ApiError && e.code === 'slot-unavailable') {
        void slots.refetch();
      }
    },
    onSettled: () => {
      submitting.current = false;
    },
  });

  function choose(next: () => void): void {
    next();
    idemKey.current = undefined;
    mut.reset();
  }

  function handleConfirm(): void {
    if (submitting.current || mut.isPending || !selectedSlot?.id) return;
    submitting.current = true;
    mut.mutate();
  }

  const mutApiError = mut.error instanceof ApiError ? mut.error : undefined;
  const suggestedIds = useMemo(
    () =>
      mutApiError?.code === 'slot-unavailable' ? mutApiError.suggestedSlots.map((r) => r.replace('Slot/', '')) : [],
    [mutApiError],
  );

  const suggestedLookup = useQuery({
    queryKey: ['slots-reschedule-suggested', specialty, practitioner, suggestedIds.join(',')],
    queryFn: () =>
      searchSlots({
        specialty,
        practitioner: specialty ? undefined : (practitioner ?? undefined),
        from: today.format('YYYY-MM-DD'),
        to: maxDay.add(1, 'day').format('YYYY-MM-DD'),
        status: 'free',
      }),
    enabled: suggestedIds.length > 0 && (!!specialty || !!practitioner),
  });
  const suggestedSlots = (suggestedLookup.data ?? []).filter((s) => suggestedIds.includes(s.id ?? ''));

  const isWithinTwoHours = dayjs(appointment.start).diff(dayjs(), 'minute') < 120;

  return (
    <Modal opened onClose={props.onClose} title={t('appt.rescheduleTitle')} size="lg">
      <Stack gap="sm">
        <div>
          <Text size="xs" c="dimmed">
            {t('appt.rescheduleCurrent')}
          </Text>
          <Text fw={600}>{formatVnDateTime(appointment.start)}</Text>
          <Text size="sm" c="dimmed">
            {participantName(appointment, 'Practitioner')}
            {specialty ? ` · ${specialtyName(specialty)}` : ''}
          </Text>
        </div>

        {isWithinTwoHours ? (
          <Alert color="orange" title={t('appt.cancelTooLateWarnTitle')}>
            {t('appt.rescheduleTooLateWarn')}
          </Alert>
        ) : (
          <Alert color="gray" variant="light">
            {t('appt.rescheduleHint')}
          </Alert>
        )}

        <SimpleGrid cols={{ base: 1, sm: 2 }}>
          <Select
            label={t('appt.doctor')}
            data={doctorOptions}
            value={practitioner}
            onChange={(v) => choose(() => (setPractitioner(v), setSelectedSlot(undefined)))}
            disabled={doctorOptions.length === 0}
          />
          <DatePickerInput
            label={t('book.date')}
            value={date}
            onChange={(v) => choose(() => (setDate(v), setSelectedSlot(undefined)))}
            minDate={today.toDate()}
            maxDate={maxDay.toDate()}
            valueFormat="DD/MM/YYYY"
          />
        </SimpleGrid>

        <Text fw={600} size="sm">
          {t('appt.rescheduleNewSlot')}
        </Text>
        <ProblemAlert error={slots.error} />
        {slots.isLoading ? (
          <Loading />
        ) : availableSlots.length === 0 ? (
          <EmptyState title={t('book.noSlots')} />
        ) : (
          <div className="shp-slots" role="listbox" aria-label={t('appt.rescheduleNewSlot')}>
            {availableSlots.map((s) => (
              <button
                key={s.id}
                type="button"
                role="option"
                aria-selected={selectedSlot?.id === s.id}
                className={`shp-slot ${selectedSlot?.id === s.id ? 'is-on' : ''}`}
                onClick={() => choose(() => setSelectedSlot(s))}
              >
                {vnTime(s.start)}
              </button>
            ))}
          </div>
        )}

        <Textarea
          label={t('book.comment')}
          maxLength={500}
          autosize
          minRows={2}
          value={comment}
          onChange={(e) => {
            const v = e.currentTarget.value;
            choose(() => setComment(v));
          }}
        />

        <ProblemAlert error={mut.error} />

        {mutApiError?.code === 'cancellation-too-late' && (
          <Alert color="orange">{t('appt.rescheduleTooLateDetail')}</Alert>
        )}

        {mutApiError?.code === 'slot-unavailable' &&
          (suggestedSlots.length > 0 ? (
            <Alert color="orange" title={t('appt.rescheduleSlotTaken')}>
              <Group gap="xs">
                {suggestedSlots.map((s) => (
                  <Button
                    key={s.id}
                    size="xs"
                    variant="light"
                    onClick={() =>
                      choose(() => {
                        const slotPid = s.schedule.reference?.replace('Schedule/sch-', '');
                        if (slotPid) setPractitioner(slotPid);
                        const slotDay = vnDay(s.start);
                        if (slotDay) setDate(dayjs(slotDay).toDate());
                        setSelectedSlot(s);
                      })
                    }
                  >
                    {formatVnDateTime(s.start)}
                    {s.schedule.display ? ` · ${s.schedule.display}` : ''}
                  </Button>
                ))}
              </Group>
            </Alert>
          ) : (
            !suggestedLookup.isLoading && <Alert color="orange">{t('appt.rescheduleNoSuggestions')}</Alert>
          ))}

        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={props.onClose} disabled={mut.isPending}>
            {t('common.close')}
          </Button>
          <Button onClick={handleConfirm} loading={mut.isPending} disabled={!selectedSlot || mut.isPending}>
            {t('appt.rescheduleConfirm')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
