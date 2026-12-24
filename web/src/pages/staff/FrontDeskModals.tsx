import {
  Alert,
  Button,
  Group,
  Modal,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  Textarea,
  UnstyledButton,
} from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Appointment, Patient, Slot } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { IconSearch } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { canSearchPatients, searchPatients } from '@/api/clinical';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { formatBirthDate, formatName, refId } from '@/api/fhir';
import {
  appointmentSpecialty,
  bookAppointment,
  cancelAppointment,
  participantName,
  participantRef,
  searchDoctors,
  searchSlots,
} from '@/api/scheduling';
import { CANCEL_REASONS, SPECIALTIES, specialtyName } from '@/api/terminology';
import { vnDateTime, vnDay, vnDayStart, vnTime, vnToday } from '@/api/vnTime';
import { EmptyState, Loading, ProblemAlert } from '@/components/ui';
import {
  resolveParticipantName,
  resolvePractitionerLabel,
  usePatientNames,
  usePractitionerDirectory,
} from '@/hooks/useDirectoryNames';
import { type ConflictReload, isRefreshedAfterConflict } from '@/pages/patient/appointmentConflict';
import { ConflictReloadAlert } from '@/pages/patient/ConflictReloadAlert';

const STAFF_CANCEL_REASONS = CANCEL_REASONS.filter((r) =>
  ['patient-request', 'practitioner-unavailable', 'duplicate', 'other'].includes(r.code),
);

function patientMrn(p: Patient): string {
  return p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value ?? '';
}

/** S11 + C6: Nurse books an appointment on behalf of a patient (channel = staff). */
export function BookOnBehalfModal(props: { readonly onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [searchParams] = useSearchParams();
  const today = vnToday();

  const [queryInput, setQueryInput] = useState('');
  const [submittedQuery, setSubmittedQuery] = useState('');
  const [selectedPatient, setSelectedPatient] = useState<Patient | undefined>();
  const [specialty, setSpecialty] = useState<string | null>(() => searchParams.get('specialty'));
  const [practitioner, setPractitioner] = useState<string | null>(() => searchParams.get('practitioner'));
  const [date, setDate] = useState<Date | null>(() => {
    const rawDate = searchParams.get('date');
    if (rawDate && /^\d{4}-\d{2}-\d{2}$/.test(rawDate)) {
      const parsed = dayjs(rawDate);
      if (parsed.isValid()) return parsed.toDate();
    }
    return vnToday().add(1, 'day').toDate();
  });
  const [slot, setSlot] = useState<Slot | undefined>();
  const [slotExpired, setSlotExpired] = useState(false);
  const initialSlotId = searchParams.get('slot');
  const [comment, setComment] = useState('');
  // The key is bound to the payload, so a retry of the same payload reuses it.
  const idemKey = useRef<{ readonly payload: string; readonly key: string } | undefined>(undefined);
  const submitting = useRef(false);

  const patients = useQuery({
    queryKey: ['front-desk-patients', submittedQuery],
    queryFn: () => searchPatients(submittedQuery),
    enabled: canSearchPatients(submittedQuery),
  });

  const doctors = useQuery({
    queryKey: ['doctors', specialty],
    queryFn: () => searchDoctors(specialty ?? undefined),
    enabled: !!specialty,
  });
  const doctorOptions = useMemo(
    () => (doctors.data ?? []).map((d) => ({ value: d.practitioner.id!, label: formatName(d.practitioner.name) })),
    [doctors.data],
  );

  const day = date ? dayjs(date).startOf('day') : undefined;
  const slots = useQuery({
    queryKey: ['slots', 'front-desk', specialty, practitioner, day?.format('YYYY-MM-DD')],
    queryFn: async () => {
      const dayText = day!.format('YYYY-MM-DD');
      const nextDayText = day!.add(1, 'day').format('YYYY-MM-DD');
      const vnTodayText = vnToday().format('YYYY-MM-DD');
      const now = dayjs();
      // Past clinic day (or modal kept open across Vietnam midnight): return empty without requesting an invalid range.
      if (dayText < vnTodayText || !now.isBefore(vnDayStart(nextDayText))) {
        return [];
      }
      // Today: search from now, so slots that already started (the server refuses them with 409) are not offered.
      const isToday = dayText === vnTodayText;
      return searchSlots({
        specialty: specialty ?? undefined,
        practitioner: practitioner ?? undefined,
        from: isToday ? now.toISOString() : dayText,
        to: nextDayText,
        status: 'free',
      });
    },
    enabled: !!specialty && !!practitioner && !!day,
  });

  const now = dayjs();
  const availableSlots = (slots.data ?? []).filter((s) => Boolean(s.start) && dayjs(s.start).isAfter(now));
  const selectedSlot = slot ?? (initialSlotId ? availableSlots.find((s) => s.id === initialSlotId) : undefined);
  const activeSlot =
    selectedSlot && Boolean(selectedSlot.start) && dayjs(selectedSlot.start).isAfter(now) ? selectedSlot : undefined;

  const book = useMutation({
    mutationFn: () => {
      const input = {
        slotId: activeSlot!.id!,
        patient: `Patient/${selectedPatient!.id!}`,
        comment: comment.trim() || undefined,
      };
      const payload = JSON.stringify(input);
      if (idemKey.current?.payload !== payload) idemKey.current = { payload, key: newIdempotencyKey() };
      return bookAppointment({ ...input, channel: 'staff', idempotencyKey: idemKey.current.key });
    },
    onSuccess: () => {
      idemKey.current = undefined;
      notifications.show({
        color: 'teal',
        message: t('queue.bookedOnBehalf', { name: formatName(selectedPatient?.name) }),
      });
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
      props.onClose();
    },
    onError: (e) => {
      if (isClientError(e)) idemKey.current = undefined;
      if (e instanceof ApiError && e.code === 'slot-unavailable') void slots.refetch();
    },
    onSettled: () => {
      submitting.current = false;
    },
  });

  function choose(next: () => void): void {
    // Inputs are locked while a request is active: its outcome must stay visible and its key intact.
    if (book.isPending) return;
    next();
    setSlotExpired(false);
    book.reset();
  }

  function runSearch(): void {
    const q = queryInput.trim();
    if (!canSearchPatients(q)) return;
    setSubmittedQuery(q);
  }

  function handleConfirm(): void {
    if (submitting.current || book.isPending || !selectedPatient?.id || !activeSlot?.id) return;
    if (!activeSlot.start || !dayjs(activeSlot.start).isAfter(dayjs())) {
      setSlot(undefined);
      setSlotExpired(true);
      idemKey.current = undefined;
      void slots.refetch();
      return;
    }
    setSlotExpired(false);
    submitting.current = true;
    book.mutate();
  }

  const bookApiError = book.error instanceof ApiError ? book.error : undefined;
  const suggestedOptions = useMemo(() => {
    const list = bookApiError?.code === 'slot-unavailable' ? bookApiError.suggestedSlotDetails : [];
    return list.flatMap((s) => {
      if (!s.start) return [];
      const id = s.reference.replace('Slot/', '');
      const practitionerId = s.practitioner?.replace('Practitioner/', '');
      const end = s.end ?? s.start;
      const doctorName =
        practitionerId && practitionerId !== practitioner
          ? doctorOptions.find((d) => d.value === practitionerId)?.label
          : undefined;
      return [{ id, practitionerId, start: s.start, end, doctorName }];
    });
  }, [bookApiError, practitioner, doctorOptions]);

  return (
    <Modal
      opened
      onClose={() => {
        if (!book.isPending) props.onClose();
      }}
      closeOnEscape={!book.isPending}
      closeOnClickOutside={!book.isPending}
      withCloseButton={!book.isPending}
      title={t('queue.bookTitle')}
      size="lg"
    >
      <Stack gap="sm">
        {selectedPatient ? (
          <Alert color="teal" variant="light">
            <Group justify="space-between" wrap="nowrap">
              <div>
                <Text fw={600} size="sm">
                  {formatName(selectedPatient.name)}
                </Text>
                <Text size="xs" c="dimmed">
                  {[patientMrn(selectedPatient), formatBirthDate(selectedPatient.birthDate)]
                    .filter(Boolean)
                    .join(' · ')}
                </Text>
              </div>
              <Button
                size="xs"
                variant="subtle"
                onClick={() => choose(() => setSelectedPatient(undefined))}
                disabled={book.isPending}
              >
                {t('queue.changePatient')}
              </Button>
            </Group>
          </Alert>
        ) : (
          <Stack gap="xs">
            <Group align="flex-end" wrap="nowrap">
              <TextInput
                flex={1}
                label={t('queue.searchPatient')}
                placeholder={t('patient.searchHint')}
                leftSection={<IconSearch size={14} />}
                value={queryInput}
                onChange={(e) => setQueryInput(e.currentTarget.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') {
                    e.preventDefault();
                    runSearch();
                  }
                }}
              />
              <Button type="button" onClick={runSearch} loading={patients.isFetching}>
                {t('common.search')}
              </Button>
            </Group>
            <ProblemAlert error={patients.error} />
            {patients.isLoading && <Loading />}
            {submittedQuery && !patients.isLoading && (patients.data ?? []).length === 0 && (
              <Group justify="space-between">
                <Text size="sm" c="dimmed">
                  {t('common.noData')}
                </Text>
                <Button component={Link} to="/registration" size="xs" variant="light">
                  {t('nav.registerPatient')}
                </Button>
              </Group>
            )}
            {(patients.data ?? []).length > 0 && (
              <Stack gap={4} mah={160} style={{ overflowY: 'auto' }}>
                {(patients.data ?? []).map((p) => (
                  <UnstyledButton
                    key={p.id}
                    p="xs"
                    disabled={book.isPending}
                    style={{
                      border: '1px solid var(--mantine-color-gray-3)',
                      borderRadius: 'var(--mantine-radius-sm)',
                    }}
                    onClick={() => choose(() => setSelectedPatient(p))}
                  >
                    <Group justify="space-between">
                      <Text size="sm" fw={500}>
                        {formatName(p.name)}
                      </Text>
                      <Text size="xs" c="dimmed">
                        {[patientMrn(p), formatBirthDate(p.birthDate)].filter(Boolean).join(' · ')}
                      </Text>
                    </Group>
                  </UnstyledButton>
                ))}
              </Stack>
            )}
          </Stack>
        )}

        <SimpleGrid cols={{ base: 1, sm: 3 }}>
          <Select
            label={t('specialty.label')}
            placeholder={t('specialty.pick')}
            data={SPECIALTIES.map((s) => ({ value: s.code, label: s.display }))}
            value={specialty}
            onChange={(v) => choose(() => (setSpecialty(v), setPractitioner(null), setSlot(undefined)))}
            searchable
            disabled={book.isPending}
          />
          <Select
            label={t('book.doctor')}
            placeholder={specialtyName(specialty ?? undefined)}
            data={doctorOptions}
            value={practitioner}
            onChange={(v) => choose(() => (setPractitioner(v), setSlot(undefined)))}
            disabled={!specialty || book.isPending}
          />
          <DatePickerInput
            label={t('book.date')}
            value={date}
            onChange={(v) => choose(() => (setDate(v), setSlot(undefined)))}
            minDate={today.toDate()}
            maxDate={today.add(30, 'day').toDate()}
            valueFormat="DD/MM/YYYY"
            disabled={book.isPending}
          />
        </SimpleGrid>

        <Text fw={600} size="sm">
          {t('book.slots')}
        </Text>
        <ProblemAlert error={slots.error} />
        {!specialty || !practitioner ? (
          <Text size="sm" c="dimmed">
            {t('queue.pickDoctorAndDate')}
          </Text>
        ) : slots.isLoading ? (
          <Loading />
        ) : availableSlots.length === 0 ? (
          <EmptyState title={t('book.noSlots')} />
        ) : (
          <div className="shp-slots" role="listbox" aria-label={t('book.slots')}>
            {availableSlots.map((s) => (
              <button
                key={s.id}
                type="button"
                role="option"
                aria-selected={activeSlot?.id === s.id}
                disabled={book.isPending}
                className={`shp-slot ${activeSlot?.id === s.id ? 'is-on' : ''}`}
                onClick={() => choose(() => setSlot(s))}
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
          disabled={book.isPending}
          value={comment}
          onChange={(e) => {
            const v = e.currentTarget.value;
            choose(() => setComment(v));
          }}
        />

        <ProblemAlert error={book.error} />

        {slotExpired && (
          <Alert color="orange" variant="light">
            {t('book.slotExpired')}
          </Alert>
        )}

        {bookApiError?.code === 'slot-unavailable' && suggestedOptions.length > 0 && (
          <Alert color="orange" title={t('book.suggested')}>
            <Group gap="xs">
              {suggestedOptions.map((opt) => (
                <Button
                  key={opt.id}
                  size="xs"
                  variant="light"
                  disabled={book.isPending}
                  onClick={() =>
                    choose(() => {
                      if (opt.practitionerId) setPractitioner(opt.practitionerId);
                      setDate(dayjs(vnDay(opt.start)).toDate());
                      setSlot({
                        resourceType: 'Slot',
                        id: opt.id,
                        status: 'free',
                        start: opt.start,
                        end: opt.end,
                        schedule: {
                          reference: opt.practitionerId
                            ? `Schedule/sch-${opt.practitionerId}`
                            : (slot?.schedule?.reference ?? ''),
                        },
                      });
                    })
                  }
                >
                  {vnDateTime(opt.start)}
                  {opt.doctorName ? ` · ${opt.doctorName}` : ''}
                </Button>
              ))}
            </Group>
          </Alert>
        )}

        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={props.onClose} disabled={book.isPending}>
            {t('common.close')}
          </Button>
          <Button
            onClick={handleConfirm}
            loading={book.isPending}
            disabled={!selectedPatient?.id || !activeSlot?.id || book.isPending}
          >
            {t('book.submit')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}

/** S14: Nurse cancels an appointment on behalf of a patient (allowed anytime before check-in). */
export function CancelOnBehalfModal(props: {
  readonly appointment: Appointment;
  readonly conflict: ConflictReload;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { appointment, conflict } = props;
  const practitionerDirectory = usePractitionerDirectory();
  const patientNames = usePatientNames([appointment]);
  const resolvedPatient = resolveParticipantName(appointment, 'Patient', patientNames);
  const resolvedDoctor = resolvePractitionerLabel(
    participantName(appointment, 'Practitioner'),
    refId(participantRef(appointment, 'Practitioner')),
    practitionerDirectory,
    { loading: t('appt.loadingDoctor'), unknown: t('appt.unknownDoctor') },
  );
  const specialty = appointmentSpecialty(appointment);
  const [reason, setReason] = useState<string | null>('patient-request');
  const idemKey = useRef<string | undefined>(undefined);
  const submitting = useRef(false);
  // S14: an arrived appointment can only be cancelled by a nurse with reason other.
  const arrived = appointment.status === 'arrived';
  const effectiveReason = arrived ? 'other' : (reason ?? 'patient-request');
  const cancellable = appointment.status === 'booked' || arrived;

  const mut = useMutation({
    mutationFn: (target: Appointment) => {
      idemKey.current ??= newIdempotencyKey();
      return cancelAppointment(target, target.status === 'arrived' ? 'other' : effectiveReason, idemKey.current);
    },
    onSuccess: (_cancelled, target) => {
      notifications.show({
        color: 'teal',
        message: t('queue.cancelledOnBehalf', { name: resolveParticipantName(target, 'Patient', patientNames) }),
      });
      void queryClient.resetQueries({ queryKey: ['appointment', target.id], exact: true });
      idemKey.current = undefined;
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
      props.onClose();
    },
    onError: async (e, target) => {
      if (isClientError(e)) idemKey.current = undefined;
      await conflict.onError(e, target);
    },
    onSettled: () => {
      submitting.current = false;
    },
  });

  function handleConfirm(): void {
    if (submitting.current || mut.isPending || conflict.isStale(appointment) || !cancellable) return;
    submitting.current = true;
    mut.mutate(appointment);
  }

  return (
    <Modal opened onClose={props.onClose} title={t('appt.cancelTitle')}>
      <Stack gap="sm">
        <div>
          <Text fw={600}>{vnDateTime(appointment.start)}</Text>
          <Text size="sm">
            {t('appt.patient')}: {resolvedPatient}
          </Text>
          <Text size="sm" c="dimmed">
            {[resolvedDoctor, specialty ? specialtyName(specialty) : undefined].filter(Boolean).join(' · ')}
          </Text>
        </div>
        <Select
          label={t('appt.cancelReason')}
          data={(arrived ? STAFF_CANCEL_REASONS.filter((r) => r.code === 'other') : STAFF_CANCEL_REASONS).map((r) => ({
            value: r.code,
            label: r.display,
          }))}
          value={effectiveReason}
          disabled={arrived}
          onChange={(v) => {
            setReason(v);
            idemKey.current = undefined;
            mut.reset();
          }}
        />
        <Alert color="gray" variant="light">
          {t('queue.cancelHint')}
        </Alert>
        <ProblemAlert error={mut.error} />
        {conflict.isStale(appointment) && (!mut.isPending || conflict.isReloading(appointment)) && (
          <ConflictReloadAlert
            loading={conflict.isReloading(appointment)}
            onRetry={() => void conflict.reload(appointment)}
          />
        )}
        {!cancellable ? (
          <Alert color="orange">{t('appt.noLongerChangeable')}</Alert>
        ) : (
          isRefreshedAfterConflict(mut.error, mut.variables, appointment) && (
            <Alert color="orange">{t('appt.confirmAgain')}</Alert>
          )
        )}
        <Group justify="flex-end">
          <Button variant="default" onClick={props.onClose} disabled={mut.isPending}>
            {t('common.close')}
          </Button>
          <Button
            color="red.9"
            loading={mut.isPending}
            disabled={mut.isPending || conflict.isStale(appointment) || !cancellable}
            onClick={handleConfirm}
          >
            {t('appt.cancel')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
