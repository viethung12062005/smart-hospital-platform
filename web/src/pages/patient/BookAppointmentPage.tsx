import { Alert, Box, Button, Group, Select, SimpleGrid, Stack, Stepper, Text, Textarea } from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Slot } from '@medplum/fhirtypes';
import { IconCircleCheck, IconClock, IconStethoscope } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getMe, listMyProfiles } from '@/api/clinical';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { formatName } from '@/api/fhir';
import { bookAppointment, searchAppointments, searchDoctors, searchSlots } from '@/api/scheduling';
import { SPECIALTIES, specialtyName } from '@/api/terminology';
import { VN_TIMEZONE, vnDateTime, vnDay, vnTime, vnToday } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

const ALL_DOCTORS_VALUE = '__all__';

function slotDoctorId(slot: Slot | undefined): string | undefined {
  if (!slot) return undefined;
  for (const ext of slot.extension ?? []) {
    if (ext.url?.endsWith('/practitioner') && ext.valueReference?.reference) {
      return ext.valueReference.reference.replace(/^Practitioner\//, '');
    }
  }
  const schedRef = slot.schedule?.reference;
  if (schedRef?.startsWith('Schedule/sch-')) {
    return schedRef.slice('Schedule/sch-'.length);
  }
  return undefined;
}

function slotBand(slot: Slot): 'morning' | 'afternoon' | 'evening' {
  if (!slot.start) return 'morning';
  const hour = dayjs(slot.start).tz(VN_TIMEZONE).hour();
  if (hour < 12) return 'morning';
  if (hour < 17) return 'afternoon';
  return 'evening';
}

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
  const [practitioner, setPractitioner] = useState<string | null>(
    () => params.get('practitioner') ?? ALL_DOCTORS_VALUE,
  );
  const specificPractitioner = practitioner && practitioner !== ALL_DOCTORS_VALUE ? practitioner : undefined;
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
  const targetIsSelf = Boolean(me.data?.fhirUser && targetPatient === me.data.fhirUser);
  const selfUpcomingBooked = useQuery({
    queryKey: ['appointments', 'self-quota', me.data?.fhirUser],
    queryFn: () =>
      searchAppointments({
        patient: me.data!.fhirUser!,
        status: 'booked',
        from: dayjs().format(),
      }),
    enabled: step === 2 && targetIsSelf,
  });
  const selfAtBookedLimit =
    targetIsSelf && (selfUpcomingBooked.data ?? []).filter((a) => dayjs(a.start).isAfter(dayjs())).length >= 3;
  const doctors = useQuery({
    queryKey: ['doctors', specialty],
    queryFn: () => searchDoctors(specialty ?? undefined),
    enabled: !!specialty,
  });
  const day = date ? dayjs(date).startOf('day') : undefined;
  const slots = useQuery({
    queryKey: ['slots', specialty, specificPractitioner ?? ALL_DOCTORS_VALUE, day?.format('YYYY-MM-DD')],
    queryFn: () =>
      searchSlots({
        specialty: specialty ?? undefined,
        practitioner: specificPractitioner,
        from: day!.format('YYYY-MM-DD'),
        to: day!.add(1, 'day').format('YYYY-MM-DD'),
        status: 'free',
      }),
    enabled: !!specialty && !!day,
  });
  const visibleSlots = useMemo(() => {
    const now = dayjs();
    const maxWindow = now.add(30, 'day');
    return (slots.data ?? []).filter(
      (s) => Boolean(s.start) && dayjs(s.start).isAfter(now) && dayjs(s.start).isBefore(maxWindow),
    );
  }, [slots.data]);
  const preselectedSlot = !slot && initialSlotId ? visibleSlots.find((s) => s.id === initialSlotId) : undefined;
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
  const doctorSelectOptions = useMemo(
    () => [
      {
        value: ALL_DOCTORS_VALUE,
        label: doctorOptions.length > 0 ? `Tất cả bác sĩ (${doctorOptions.length})` : 'Tất cả bác sĩ',
      },
      ...doctorOptions,
    ],
    [doctorOptions],
  );
  const doctorNameById = useMemo(() => {
    const map = new Map<string, string>();
    for (const d of doctorOptions) map.set(d.value, d.label);
    return map;
  }, [doctorOptions]);
  const activePractitionerId = specificPractitioner ?? slotDoctorId(activeSlot);
  const doctorLabel =
    (activePractitionerId ? doctorNameById.get(activePractitionerId) : undefined) ??
    activeSlot?.schedule?.display ??
    specialtyName(specialty ?? undefined);

  const groupedByDoctor = useMemo(() => {
    const byDoc = new Map<string, { name: string; slots: Slot[] }>();
    for (const s of visibleSlots) {
      const pid = slotDoctorId(s) ?? specificPractitioner;
      const key = pid ?? s.schedule?.reference ?? 'unknown';
      const name =
        (pid ? doctorNameById.get(pid) : undefined) ??
        s.schedule?.display ??
        `Bác sĩ ${specialtyName(specialty ?? undefined)}`;
      const entry = byDoc.get(key) ?? { name, slots: [] };
      entry.slots.push(s);
      byDoc.set(key, entry);
    }
    return [...byDoc.entries()]
      .map(([key, g]) => {
        const sorted = [...g.slots].sort((a, b) => (a.start ?? '').localeCompare(b.start ?? ''));
        return {
          key,
          doctorName: g.name,
          morning: sorted.filter((s) => slotBand(s) === 'morning'),
          afternoon: sorted.filter((s) => slotBand(s) === 'afternoon'),
          evening: sorted.filter((s) => slotBand(s) === 'evening'),
          total: sorted.length,
        };
      })
      .sort((a, b) => a.doctorName.localeCompare(b.doctorName, 'vi'));
  }, [visibleSlots, specificPractitioner, doctorNameById, specialty]);

  const bookApiError = book.error instanceof ApiError ? book.error : undefined;
  const rawSuggestions = useMemo(
    () => (bookApiError?.code === 'slot-unavailable' ? bookApiError.suggestedSlotDetails : []),
    [bookApiError],
  );
  const needsFallbackLookup = rawSuggestions.some((s) => !s.start) && !!activePractitionerId;
  // Legacy fallback if an older mock/response returns only Slot/{id} without start/practitioner extensions.
  const suggestedLookup = useQuery({
    queryKey: ['slots-suggested', activePractitionerId, rawSuggestions.map((s) => s.reference).join(',')],
    queryFn: () =>
      searchSlots({
        practitioner: activePractitionerId,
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
          practitionerId && practitionerId !== activePractitionerId
            ? doctorOptions.find((d) => d.value === practitionerId)?.label
            : undefined;
        return { id, practitionerId, start, end, doctorName };
      })
      .filter((x): x is NonNullable<typeof x> => !!x);
  }, [rawSuggestions, suggestedLookup.data, activePractitionerId, doctorOptions]);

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
              onChange={(v) => choose(() => (setSpecialty(v), setPractitioner(ALL_DOCTORS_VALUE), setSlot(undefined)))}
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
                placeholder="Tất cả bác sĩ"
                data={doctorSelectOptions}
                value={practitioner ?? ALL_DOCTORS_VALUE}
                allowDeselect={false}
                searchable
                onChange={(v) => choose(() => (setPractitioner(v ?? ALL_DOCTORS_VALUE), setSlot(undefined)))}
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
            {slots.isLoading ? (
              <Loading />
            ) : visibleSlots.length === 0 ? (
              <EmptyState title={t('book.noSlots')} />
            ) : specificPractitioner ? (
              <div className="shp-slots" role="listbox" aria-label={t('book.slots')}>
                {visibleSlots.map((s) => (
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
            ) : (
              <Stack gap="sm" role="listbox" aria-label={t('book.slots')}>
                {groupedByDoctor.map((group) => (
                  <Box
                    key={group.key}
                    p="md"
                    style={{
                      backgroundColor: 'var(--shp-bg)',
                      border: '1px solid var(--shp-hair)',
                      borderRadius: 12,
                    }}
                  >
                    <Group justify="space-between" align="center" mb="xs" wrap="wrap" gap="xs">
                      <Group gap="xs">
                        <IconStethoscope size={17} color="var(--shp-teal)" />
                        <Text fw={700} size="sm">
                          {group.doctorName}
                        </Text>
                      </Group>
                      <span className="shp-chip shp-chip--teal">{group.total} khung giờ trống</span>
                    </Group>
                    <Stack gap="xs">
                      {group.morning.length > 0 && (
                        <div>
                          <Group gap={5} mb={5}>
                            <IconClock size={12} color="var(--shp-teal-d)" />
                            <Text size="xs" fw={700} style={{ color: 'var(--shp-teal-d)' }}>
                              Ca sáng ({group.morning.length})
                            </Text>
                          </Group>
                          <div className="shp-slots">
                            {group.morning.map((s) => (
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
                        </div>
                      )}
                      {group.afternoon.length > 0 && (
                        <div>
                          <Group gap={5} mb={5}>
                            <IconClock size={12} color="var(--shp-teal-d)" />
                            <Text size="xs" fw={700} style={{ color: 'var(--shp-teal-d)' }}>
                              Ca chiều ({group.afternoon.length})
                            </Text>
                          </Group>
                          <div className="shp-slots">
                            {group.afternoon.map((s) => (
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
                        </div>
                      )}
                      {group.evening.length > 0 && (
                        <div>
                          <Group gap={5} mb={5}>
                            <IconClock size={12} color="var(--shp-teal-d)" />
                            <Text size="xs" fw={700} style={{ color: 'var(--shp-teal-d)' }}>
                              Ca tối ({group.evening.length})
                            </Text>
                          </Group>
                          <div className="shp-slots">
                            {group.evening.map((s) => (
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
                        </div>
                      )}
                    </Stack>
                  </Box>
                ))}
              </Stack>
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
            {selfAtBookedLimit && bookApiError?.code !== 'max-future-appointments' && (
              <Alert color="orange">
                <Text size="sm">
                  Bạn đang có đủ 3/3 lịch hẹn sắp tới — để đặt thêm cho bản thân vui lòng đổi hoặc hủy bớt 1 lịch tại
                  mục Lịch hẹn của tôi, hoặc chọn đặt lịch hộ người thân ở Bước 3.
                </Text>
                <Button component={Link} to="/appointments" size="xs" variant="light" mt="xs">
                  Mở Lịch hẹn của tôi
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
            <Button
              component={Link}
              to={
                targetPatient && me.data?.fhirUser && targetPatient !== me.data.fhirUser
                  ? `/appointments?patient=${encodeURIComponent(targetPatient)}`
                  : '/appointments'
              }
            >
              {t('book.toMyAppointments')}
            </Button>
          </Stack>
        )}
      </Card>
    </div>
  );
}
