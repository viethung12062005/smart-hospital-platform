import { Alert, Button, Group, Select, SimpleGrid, Stack, Stepper, Text, Textarea } from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Slot } from '@medplum/fhirtypes';
import { IconCircleCheck } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getMe, listMyProfiles } from '@/api/clinical';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { formatName } from '@/api/fhir';
import { bookAppointment, searchDoctors, searchSlots } from '@/api/scheduling';
import { SPECIALTIES, specialtyName } from '@/api/terminology';
import { vnDateTime, vnDay, vnTime, vnToday } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

/**
 * Three-step booking (specialty -> doctor and time -> confirm).
 * Double-click protection: synchronous ref guard while a request is in flight + one Idempotency-Key per user click
 * (reused only across 5xx/network retries; reset after 4xx, success, or selection edits).
 * 409 slot-unavailable: shows the suggested times returned by S11 (same doctor or specialty) or fallback guidance.
 * 422 BR-03 / BR-04: shows actionable guidance for max-future-appointments and outside-booking-window.
 */
export function BookAppointmentPage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [params] = useSearchParams();
  const today = vnToday();
  const [specialty, setSpecialty] = useState<string | null>(params.get('specialty'));
  const [practitioner, setPractitioner] = useState<string | null>(params.get('practitioner'));
  const [date, setDate] = useState<Date | null>(() => {
    const rawDate = params.get('date');
    if (rawDate && /^\d{4}-\d{2}-\d{2}$/.test(rawDate)) {
      const parsed = dayjs(rawDate);
      if (parsed.isValid()) return parsed.toDate();
    }
    return vnToday().add(1, 'day').toDate();
  });
  const [slot, setSlot] = useState<Slot | undefined>();
  const [comment, setComment] = useState('');
  const [step, setStep] = useState(params.get('specialty') ? 1 : 0);
  const [selectedPatient, setSelectedPatient] = useState<string | null>(params.get('patient'));
  const initialSlotId = params.get('slot');
  const idemKey = useRef<string | undefined>(undefined);
  const submitting = useRef(false);

  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const profiles = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
    enabled: !!me.data?.fhirUser,
  });
  const patientOptions = useMemo(() => {
    const activeIds = me.data?.linkedProfiles ? new Set(me.data.linkedProfiles.map((l) => l.patientId)) : undefined;
    return (profiles.data ?? [])
      .filter((p) => p.relationship === 'self' || !activeIds || activeIds.has(p.patientId))
      .map((p) => {
        const label = p.displayName ?? p.patientId;
        return {
          value: `Patient/${p.patientId}`,
          label: p.relationship === 'self' ? `${label} (${t('relatives.rel.self')})` : label,
        };
      });
  }, [profiles.data, me.data, t]);
  // A refresh may remove the selected relative (link expired/revoked): fall back to self instead of a stale target.
  const selectedStillListed = !!selectedPatient && patientOptions.some((p) => p.value === selectedPatient);
  const targetPatient = selectedStillListed ? selectedPatient : me.data?.fhirUser;
  const targetPatientLabel = patientOptions.find((p) => p.value === targetPatient)?.label;
  const doctors = useQuery({
    queryKey: ['doctors', specialty],
    queryFn: () => searchDoctors(specialty ?? undefined),
    enabled: !!specialty,
  });
  const day = date ? dayjs(date).startOf('day') : undefined;
  const slots = useQuery({
    queryKey: ['slots', specialty, practitioner, day?.format('YYYY-MM-DD')],
    queryFn: () =>
      searchSlots({
        specialty: specialty ?? undefined,
        practitioner: practitioner ?? undefined,
        from: day!.format('YYYY-MM-DD'),
        to: day!.add(1, 'day').format('YYYY-MM-DD'),
        status: 'free',
      }),
    enabled: !!specialty && !!practitioner && !!day,
  });
  const preselectedSlot = !slot && initialSlotId ? (slots.data ?? []).find((s) => s.id === initialSlotId) : undefined;
  const activeSlot = slot ?? preselectedSlot;

  const book = useMutation({
    mutationFn: () => {
      idemKey.current ??= newIdempotencyKey();
      return bookAppointment({
        slotId: activeSlot!.id!,
        patient: targetPatient!,
        comment: comment.trim() || undefined,
        idempotencyKey: idemKey.current,
      });
    },
    onSuccess: () => {
      idemKey.current = undefined;
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      // The slot just booked must disappear from the free-times list immediately, without waiting for the cache to expire.
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
      setStep(3);
    },
    onError: (e) => {
      // A 4xx business error is the final result of this request: the next attempt is a new request and needs a new key.
      if (isClientError(e)) idemKey.current = undefined;
      if (e instanceof ApiError && e.code === 'slot-unavailable') void slots.refetch();
    },
    onSettled: () => {
      submitting.current = false;
    },
  });

  /** Prevent rapid double-click before React re-renders with `book.isPending = true`. */
  function handleConfirm(): void {
    if (submitting.current || book.isPending || !activeSlot || !targetPatient) return;
    submitting.current = true;
    book.mutate();
  }

  /** Changing the selection means a different request: drop the old key and the old error. */
  function choose(next: () => void): void {
    next();
    idemKey.current = undefined;
    book.reset();
  }

  const doctorOptions = useMemo(
    () => (doctors.data ?? []).map((d) => ({ value: d.practitioner.id!, label: formatName(d.practitioner.name) })),
    [doctors.data],
  );
  const doctorLabel = doctorOptions.find((d) => d.value === practitioner)?.label ?? '';

  const bookApiError = book.error instanceof ApiError ? book.error : undefined;
  const rawSuggestions = useMemo(
    () => (bookApiError?.code === 'slot-unavailable' ? bookApiError.suggestedSlotDetails : []),
    [bookApiError],
  );
  const needsFallbackLookup = rawSuggestions.some((s) => !s.start) && !!practitioner;
  // Legacy fallback if an older mock/response returns only Slot/{id} without start/practitioner extensions.
  const suggestedLookup = useQuery({
    queryKey: ['slots-suggested', practitioner, rawSuggestions.map((s) => s.reference).join(',')],
    queryFn: () =>
      searchSlots({
        practitioner: practitioner ?? undefined,
        from: today.format('YYYY-MM-DD'),
        to: today.add(31, 'day').format('YYYY-MM-DD'),
        status: 'free',
      }),
    enabled: needsFallbackLookup,
  });

  const suggestedOptions = useMemo(() => {
    const fallbackById = new Map((suggestedLookup.data ?? []).map((s) => [s.id ?? '', s]));
    return rawSuggestions
      .map((s) => {
        const id = s.reference.replace('Slot/', '');
        const fallback = fallbackById.get(id);
        const start = s.start ?? fallback?.start;
        if (!start) return undefined;
        const practitionerId = s.practitioner?.replace('Practitioner/', '');
        const end = s.end ?? fallback?.end ?? start;
        const doctorName =
          practitionerId && practitionerId !== practitioner
            ? doctorOptions.find((d) => d.value === practitionerId)?.label
            : undefined;
        return { id, practitionerId, start, end, doctorName };
      })
      .filter((x): x is NonNullable<typeof x> => !!x);
  }, [rawSuggestions, suggestedLookup.data, practitioner, doctorOptions]);

  return (
    <div className="shp-page">
      <PageHeader title={t('book.title')} sub={t('book.sub')} />
      <Card>
        <Stepper
          active={step}
          onStepClick={(s) => !book.isPending && s < step && step < 3 && setStep(s)}
          size="sm"
          mb="lg"
        >
          <Stepper.Step label={t('book.step1')} allowStepSelect={!book.isPending} />
          <Stepper.Step label={t('book.step2')} allowStepSelect={!book.isPending} />
          <Stepper.Step label={t('book.step3')} />
        </Stepper>

        {step === 0 && (
          <Stack>
            <Select
              label={t('specialty.label')}
              placeholder={t('specialty.pick')}
              data={SPECIALTIES.map((s) => ({ value: s.code, label: s.display }))}
              value={specialty}
              onChange={(v) => choose(() => (setSpecialty(v), setPractitioner(null), setSlot(undefined)))}
              searchable
              maw={420}
            />
            <Group>
              <Button disabled={!specialty} onClick={() => setStep(1)}>
                {t('common.next')}
              </Button>
            </Group>
          </Stack>
        )}

        {step === 1 && (
          <Stack>
            <SimpleGrid cols={{ base: 1, sm: 2 }} maw={720}>
              <Select
                label={t('book.doctor')}
                placeholder={specialtyName(specialty ?? undefined)}
                data={doctorOptions}
                value={practitioner}
                onChange={(v) => choose(() => (setPractitioner(v), setSlot(undefined)))}
              />
              <DatePickerInput
                label={t('book.date')}
                value={date}
                onChange={(v) => choose(() => (setDate(v), setSlot(undefined)))}
                minDate={today.toDate()}
                maxDate={today.add(30, 'day').toDate()}
                valueFormat="DD/MM/YYYY"
              />
            </SimpleGrid>
            <Text fw={600} size="sm">
              {t('book.slots')}
            </Text>
            <ProblemAlert error={slots.error} />
            {!practitioner ? (
              <Text size="sm" c="dimmed">
                {t('book.doctor')}…
              </Text>
            ) : slots.isLoading ? (
              <Loading />
            ) : (slots.data ?? []).length === 0 ? (
              <EmptyState title={t('book.noSlots')} />
            ) : (
              <div className="shp-slots" role="listbox" aria-label={t('book.slots')}>
                {(slots.data ?? []).map((s) => (
                  <button
                    key={s.id}
                    type="button"
                    role="option"
                    aria-selected={activeSlot?.id === s.id}
                    className={`shp-slot ${activeSlot?.id === s.id ? 'is-on' : ''}`}
                    onClick={() => choose(() => setSlot(s))}
                  >
                    {vnTime(s.start)}
                  </button>
                ))}
              </div>
            )}
            <Group>
              <Button variant="default" onClick={() => setStep(0)}>
                {t('common.back')}
              </Button>
              <Button disabled={!activeSlot} onClick={() => setStep(2)}>
                {t('common.next')}
              </Button>
              {!activeSlot && (
                <Text size="xs" c="dimmed">
                  {t('book.pickSlot')}
                </Text>
              )}
            </Group>
          </Stack>
        )}

        {step === 2 && activeSlot && (
          <Stack maw={640}>
            <Text fw={600}>{t('book.summary')}</Text>
            {patientOptions.length > 1 && (
              <Select
                label={t('book.forPatient')}
                data={patientOptions}
                value={targetPatient ?? null}
                onChange={(v) => choose(() => setSelectedPatient(v))}
                allowDeselect={false}
                disabled={book.isPending}
              />
            )}
            <dl className="shp-kv">
              {patientOptions.length > 1 && targetPatientLabel && (
                <>
                  <dt>{t('book.forPatient')}</dt>
                  <dd>{targetPatientLabel}</dd>
                </>
              )}
              <dt>{t('specialty.label')}</dt>
              <dd>{specialtyName(specialty ?? undefined)}</dd>
              <dt>{t('book.doctor')}</dt>
              <dd>{doctorLabel}</dd>
              <dt>{t('book.when')}</dt>
              <dd className="strong">{vnDateTime(activeSlot.start)}</dd>
            </dl>
            <Textarea
              label={t('book.comment')}
              description={t('book.commentHint')}
              maxLength={500}
              autosize
              minRows={3}
              disabled={book.isPending}
              value={comment}
              onChange={(e) => {
                const v = e.currentTarget.value;
                choose(() => setComment(v));
              }}
            />
            {!me.isLoading && me.data && !me.data.fhirUser && (
              <Alert color="orange">
                <Text size="sm">{t('book.noProfile')}</Text>
                <Button component={Link} to="/profile" size="xs" variant="light" mt="xs">
                  {t('book.toProfile')}
                </Button>
              </Alert>
            )}
            <ProblemAlert error={book.error} />
            {bookApiError?.code === 'slot-unavailable' &&
              (suggestedOptions.length > 0 ? (
                <Alert color="orange" title={t('book.suggested')}>
                  <Group gap="xs">
                    {suggestedOptions.map((opt) => (
                      <Button
                        key={opt.id}
                        size="xs"
                        variant="light"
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
                                  : (activeSlot.schedule?.reference ?? ''),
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
              ) : (
                !suggestedLookup.isLoading && (
                  <Alert color="orange" title={t('book.suggested')}>
                    <Text size="sm">{t('book.noSuggestions')}</Text>
                    <Button
                      size="xs"
                      variant="light"
                      mt="xs"
                      onClick={() =>
                        choose(() => {
                          setSlot(undefined);
                          setStep(1);
                        })
                      }
                    >
                      {t('book.chooseAnother')}
                    </Button>
                  </Alert>
                )
              ))}
            {bookApiError?.code === 'max-future-appointments' && (
              <Alert color="orange" title={t('book.maxAppointmentsTitle')}>
                <Text size="sm">{t('book.maxAppointmentsHint')}</Text>
                <Button component={Link} to="/appointments" size="xs" variant="light" mt="xs">
                  {t('book.toMyAppointments')}
                </Button>
              </Alert>
            )}
            {bookApiError?.code === 'outside-booking-window' && (
              <Alert color="orange" title={t('book.outsideWindowTitle')}>
                <Text size="sm">{t('book.outsideWindowHint')}</Text>
                <Button
                  size="xs"
                  variant="light"
                  mt="xs"
                  onClick={() =>
                    choose(() => {
                      setSlot(undefined);
                      setStep(1);
                    })
                  }
                >
                  {t('book.pickAnotherDate')}
                </Button>
              </Alert>
            )}
            <Group>
              <Button variant="default" onClick={() => setStep(1)} disabled={book.isPending}>
                {t('common.back')}
              </Button>
              <Button onClick={handleConfirm} loading={book.isPending} disabled={!targetPatient || book.isPending}>
                {t('book.submit')}
              </Button>
            </Group>
          </Stack>
        )}

        {step === 3 && book.data && (
          <Stack align="flex-start">
            <Alert color="teal" icon={<IconCircleCheck />} title={t('book.success')}>
              <Text size="sm">
                {vnDateTime(book.data.start)} · {doctorLabel}
                {patientOptions.length > 1 && targetPatientLabel ? ` · ${targetPatientLabel}` : ''}
              </Text>
              <Text size="sm" c="dimmed" mt={4}>
                {t('book.successSub')}
              </Text>
            </Alert>
            <Button component={Link} to="/appointments">
              {t('book.toMyAppointments')}
            </Button>
          </Stack>
        )}
      </Card>
    </div>
  );
}
