import { Alert, Button, Group, Modal, Select, SimpleGrid, Stack, Text, Textarea } from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Appointment, Slot } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { formatName, refId } from '@/api/fhir';
import {
  appointmentComment,
  appointmentSpecialty,
  participantName,
  participantRef,
  rescheduleAppointment,
  searchDoctors,
  searchSlots,
} from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { vnDateTime, vnDay, vnTime, vnToday } from '@/api/vnTime';
import { EmptyState, Loading, ProblemAlert } from '@/components/ui';
import {
  resolveParticipantName,
  resolvePractitionerLabel,
  usePatientNames,
  usePractitionerDirectory,
} from '@/hooks/useDirectoryNames';
import { type ConflictReload, isRefreshedAfterConflict } from './appointmentConflict';
import { ConflictReloadAlert } from './ConflictReloadAlert';

/**
 * S15 reschedule modal: keeps the old appointment intact if the new slot is taken (409) or < 2h remain (422).
 */
export function RescheduleModal(props: {
  readonly appointment: Appointment;
  /** Page-scoped conflict state shared with cancel: a 412 stays guarded after this dialog is closed. */
  readonly conflict: ConflictReload;
  readonly staff?: boolean;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { appointment } = props;
  const practitionerDirectory = usePractitionerDirectory();
  const patientNames = usePatientNames([appointment], Boolean(props.staff));
  const resolvedPatient = resolveParticipantName(appointment, 'Patient', patientNames);
  const doctorId = refId(participantRef(appointment, 'Practitioner'));
  const resolvedDoctor = resolvePractitionerLabel(
    participantName(appointment, 'Practitioner'),
    doctorId,
    practitionerDirectory,
    { loading: t('appt.loadingDoctor'), unknown: t('appt.unknownDoctor') },
  );

  const today = vnToday();
  const maxDay = today.add(30, 'day');
  const specialty = appointmentSpecialty(appointment);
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
  // Until the patient types, the note follows the displayed version (it may change after a 412).
  const [editedComment, setComment] = useState<string>();
  const comment = editedComment ?? appointmentComment(appointment) ?? '';
  const idemKey = useRef<string | undefined>(undefined);
  const submitting = useRef(false);
  const { conflict } = props;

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
    mutationFn: (target: Appointment) => {
      idemKey.current ??= newIdempotencyKey();
      return rescheduleAppointment({
        appointment: target,
        slotId: selectedSlot!.id!,
        comment,
        idempotencyKey: idemKey.current,
      });
    },
    onSuccess: (_created, target) => {
      // The response is the new appointment; the cached S12 copy of the old one (now cancelled) must go.
      void queryClient.resetQueries({ queryKey: ['appointment', target.id], exact: true });
      idemKey.current = undefined;
      notifications.show({ color: 'teal', message: t('appt.rescheduled') });
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
      props.onClose();
    },
    onError: async (e, target) => {
      if (isClientError(e)) idemKey.current = undefined;
      if (e instanceof ApiError && e.code === 'slot-unavailable') {
        void slots.refetch();
      }
      await conflict.onError(e, target);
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
    if (submitting.current || mut.isPending || conflict.isStale(appointment) || !selectedSlot?.id) return;
    submitting.current = true;
    mut.mutate(appointment);
  }

  const mutApiError = mut.error instanceof ApiError ? mut.error : undefined;
  // S15 answers 409 like S11: each suggestion carries the slot reference, practitioner, start and end.
  const suggestedSlots = (mutApiError?.code === 'slot-unavailable' ? mutApiError.suggestedSlotDetails : []).flatMap(
    (s) => {
      if (!s.start) return [];
      const practitionerId = s.practitioner?.replace('Practitioner/', '');
      const slot: Slot = {
        resourceType: 'Slot',
        id: s.reference.replace('Slot/', ''),
        status: 'free',
        start: s.start,
        end: s.end ?? s.start,
        schedule: {},
      };
      return [{ slot, practitionerId, doctorName: doctorOptions.find((d) => d.value === practitionerId)?.label }];
    },
  );

  const isWithinTwoHours = dayjs(appointment.start).diff(dayjs(), 'minute') < 120;

  return (
    <Modal opened onClose={props.onClose} title={t('appt.rescheduleTitle')} size="lg">
      <Stack gap="sm">
        <div>
          <Text size="xs" c="dimmed">
            {t('appt.rescheduleCurrent')}
          </Text>
          <Text fw={600}>{vnDateTime(appointment.start)}</Text>
          {props.staff && resolvedPatient && (
            <Text size="sm">
              {t('appt.patient')}: {resolvedPatient}
            </Text>
          )}
          <Text size="sm" c="dimmed">
            {[resolvedDoctor, specialty ? specialtyName(specialty) : undefined].filter(Boolean).join(' · ')}
          </Text>
        </div>

        {props.staff ? (
          <Alert color="gray" variant="light">
            {t('queue.rescheduleHint')}
          </Alert>
        ) : isWithinTwoHours ? (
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
                    key={s.slot.id}
                    size="xs"
                    variant="light"
                    onClick={() =>
                      choose(() => {
                        if (s.practitionerId) setPractitioner(s.practitionerId);
                        const slotDay = vnDay(s.slot.start);
                        if (slotDay) setDate(dayjs(slotDay).toDate());
                        setSelectedSlot(s.slot);
                      })
                    }
                  >
                    {vnDateTime(s.slot.start)}
                    {s.doctorName ? ` · ${s.doctorName}` : ''}
                  </Button>
                ))}
              </Group>
            </Alert>
          ) : (
            <Alert color="orange">{t('appt.rescheduleNoSuggestions')}</Alert>
          ))}

        {conflict.isStale(appointment) && (!mut.isPending || conflict.isReloading(appointment)) && (
          <ConflictReloadAlert
            loading={conflict.isReloading(appointment)}
            onRetry={() => void conflict.reload(appointment)}
          />
        )}

        {appointment.status !== 'booked' ? (
          <Alert color="orange">{t('appt.noLongerChangeable')}</Alert>
        ) : (
          isRefreshedAfterConflict(mut.error, mut.variables, appointment) && (
            <Alert color="orange">{t('appt.confirmAgain')}</Alert>
          )
        )}

        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={props.onClose} disabled={mut.isPending}>
            {t('common.close')}
          </Button>
          <Button
            onClick={handleConfirm}
            loading={mut.isPending}
            disabled={
              !selectedSlot || mut.isPending || conflict.isStale(appointment) || appointment.status !== 'booked'
            }
          >
            {t('appt.rescheduleConfirm')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
