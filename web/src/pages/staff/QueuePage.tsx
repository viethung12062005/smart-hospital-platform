import { Alert, Button, Group, Select, Text, TextInput, Tooltip } from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import { useDebouncedValue } from '@mantine/hooks';
import type { Appointment } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { IconHeartbeat, IconSearch, IconStethoscope } from '@tabler/icons-react';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { ApiError } from '@/api/client';
import {
  canSearchPatients,
  getMe,
  resolveAppointmentEncounter,
  searchEncounters,
  searchPatients,
} from '@/api/clinical';
import { formatBirthDate, formatName, formatTime, refId } from '@/api/fhir';
import { appointmentSpecialty, checkIn, participantRef, searchAppointmentPage } from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, KpiTile, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
import { vnToday } from '@/api/vnTime';
import { resolveParticipantName, usePatientNames, usePractitionerNames } from '@/hooks/useDirectoryNames';
import { useConflictReload } from '@/pages/patient/appointmentConflict';
import { RescheduleModal } from '@/pages/patient/RescheduleModal';
import { CccdSupplementModal } from './CccdSupplementModal';
import { BookOnBehalfModal, CancelOnBehalfModal } from './FrontDeskModals';

const STATUSES = ['booked', 'arrived', 'fulfilled', 'noshow', 'cancelled'] as const;
/** Page size of `searchPatients`: a full page means there may be more matches. */
const PATIENT_SEARCH_LIMIT = 50;
type CccdTarget = {
  readonly openId: number;
  readonly patientId: string;
  readonly patientName: string;
  readonly afterCheckIn: boolean;
};

/**
 * Today's queue and front desk operations (WEB-08, WEB-28):
 * Nurse-only check-in (S16), book on behalf (S11), cancel/reschedule on behalf (S14/S15), and CCCD supplement.
 */
export function QueuePage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const queryClient = useQueryClient();
  const isNurse = !!user?.roles.includes('nurse');
  const isDoctor = !!user?.roles.includes('doctor');
  const isDoctorOnly = isDoctor && !isNurse;

  const [status, setStatus] = useState<string | undefined>(() => {
    const raw = searchParams.get('status');
    return raw && (STATUSES as readonly string[]).includes(raw) ? raw : undefined;
  });
  const [text, setText] = useState('');
  const [debouncedText] = useDebouncedValue(text.trim(), 200);
  const [selectedPatient, setSelectedPatient] = useState<{ readonly id: string; readonly name: string } | undefined>();
  const [practitionerFilter, setPractitionerFilter] = useState<string | null>(null);
  const [selectedDate, setSelectedDate] = useState<Date | null>(() => vnToday().toDate());
  const [bookingOnBehalf, setBookingOnBehalf] = useState(() => isNurse && searchParams.get('book') === '1');
  const [cancelling, setCancelling] = useState<Appointment | undefined>();
  const [rescheduling, setRescheduling] = useState<Appointment | undefined>();
  const [checkInError, setCheckInError] = useState<{ readonly appointment: Appointment; readonly error: unknown }>();
  const [cccdDialogs, setCccdDialogs] = useState<{ active?: CccdTarget; pending: CccdTarget[] }>({ pending: [] });
  const nextCccdOpenId = useRef(0);
  const cccdTarget = cccdDialogs.active;
  const conflict = useConflictReload();
  const today = vnToday();
  const activeDay = selectedDate ? dayjs(selectedDate).startOf('day') : today;
  const dayFrom = activeDay.format('YYYY-MM-DD');
  const dayTo = activeDay.add(1, 'day').format('YYYY-MM-DD');

  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctorOnly });
  const myPractitionerRef = isDoctorOnly ? (me.data?.fhirUser ?? user?.fhirUser) : undefined;
  const effectivePractitioner = isDoctorOnly ? myPractitionerRef : (practitionerFilter ?? undefined);

  const patientSearchEnabled = !isDoctorOnly && !selectedPatient && canSearchPatients(debouncedText);
  const patientSearch = useQuery({
    queryKey: ['queue-patients', debouncedText],
    queryFn: () => searchPatients(debouncedText),
    enabled: patientSearchEnabled,
    staleTime: 30_000,
  });

  const matchedPatients = useMemo(
    () => (patientSearchEnabled ? (patientSearch.data ?? []) : []),
    [patientSearchEnabled, patientSearch.data],
  );

  const MAX_AUTO_PATIENTS = 5;
  const activePatientIds = useMemo(() => {
    if (selectedPatient) return [selectedPatient.id];
    if (!patientSearchEnabled) return undefined;
    if (patientSearch.isLoading) return undefined;
    if (matchedPatients.length === 0) return [];
    if (matchedPatients.length <= MAX_AUTO_PATIENTS) {
      return matchedPatients.map((p) => p.id).filter((id): id is string => Boolean(id));
    }
    return undefined;
  }, [selectedPatient, patientSearchEnabled, patientSearch.isLoading, matchedPatients]);

  const singlePatientRef = activePatientIds?.length === 1 ? `Patient/${activePatientIds[0]}` : undefined;
  const tooManyMatchedPatients =
    patientSearchEnabled && !patientSearch.isLoading && matchedPatients.length > MAX_AUTO_PATIENTS;
  const patientSearchFailed = patientSearchEnabled && patientSearch.isError && !patientSearch.data;
  const noMatchedPatients =
    patientSearchEnabled && !patientSearch.isLoading && !patientSearchFailed && matchedPatients.length === 0;
  /** The queue for this search is unknown, which must not read as an empty queue. */
  const queueUnknown = patientSearchFailed || tooManyMatchedPatients;
  const useMultiPatientMode = !tooManyMatchedPatients && (activePatientIds?.length ?? 0) > 1;
  const useSinglePagedMode =
    !queueUnknown &&
    !noMatchedPatients &&
    !useMultiPatientMode &&
    (!patientSearchEnabled || activePatientIds?.length === 1) &&
    (!isDoctorOnly || !me.isLoading);

  const appts = useInfiniteQuery({
    queryKey: ['queue', dayFrom, status ?? '', effectivePractitioner ?? '', singlePatientRef ?? ''],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) =>
      searchAppointmentPage({
        from: dayFrom,
        to: dayTo,
        status,
        practitioner: effectivePractitioner,
        patient: singlePatientRef,
        pageToken: pageParam,
        count: 50,
      }),
    getNextPageParam: (lastPage) => lastPage.nextPageToken,
    enabled: useSinglePagedMode,
    refetchInterval: 30_000,
  });

  const multiPatientAppts = useQuery({
    queryKey: ['queue', 'multi', dayFrom, status ?? '', effectivePractitioner ?? '', activePatientIds ?? []],
    queryFn: async () => {
      const ids = activePatientIds ?? [];
      const pages = await Promise.all(
        ids.map((pid) =>
          searchAppointmentPage({
            from: dayFrom,
            to: dayTo,
            status,
            practitioner: effectivePractitioner,
            patient: `Patient/${pid}`,
            count: 50,
          }),
        ),
      );
      const byId = new Map<string, Appointment>();
      let hasMore = false;
      for (const page of pages) {
        if (page.nextPageToken) hasMore = true;
        for (const appt of page.appointments) {
          if (appt.id) byId.set(appt.id, appt);
        }
      }
      return {
        appointments: [...byId.values()].sort((a, b) => dayjs(a.start).valueOf() - dayjs(b.start).valueOf()),
        hasMore,
      };
    },
    enabled: useMultiPatientMode,
    refetchInterval: 30_000,
  });

  const openEncounterMut = useMutation({
    mutationFn: async (a: Appointment) => {
      const patientId = refId(participantRef(a, 'Patient'));
      if (!patientId) return undefined;
      const docRef = participantRef(a, 'Practitioner');
      let list = await searchEncounters({ patient: `Patient/${patientId}` });
      let found = resolveAppointmentEncounter(a.id, a.start, docRef, list);
      if (!found && a.status === 'arrived') {
        await new Promise((resolve) => setTimeout(resolve, 750));
        list = await searchEncounters({ patient: `Patient/${patientId}` });
        found = resolveAppointmentEncounter(a.id, a.start, docRef, list);
      }
      return { patientId, encounter: found };
    },
    onSuccess: (res) => {
      if (!res) return;
      if (res.encounter?.id) {
        navigate(`/encounters/${res.encounter.id}`, {
          state: { backTo: '/queue', backLabel: t('nav.queue') },
        });
        return;
      }
      notifications.show({
        color: 'orange',
        message:
          'Phiếu khám vừa check-in đang được khởi tạo đồng bộ. Đã mở hồ sơ bệnh nhân — vui lòng thử lại sau vài giây.',
      });
      navigate(`/patients/${res.patientId}`, {
        state: { backTo: '/queue', backLabel: t('nav.queue') },
      });
    },
    onError: (e) => {
      notifications.show({ color: 'red', message: e instanceof ApiError ? e.message : t('error.title') });
    },
  });

  const checkInMut = useMutation({
    mutationFn: ({ appointment, force }: { readonly appointment: Appointment; readonly force?: boolean }) =>
      checkIn(appointment, { force }),
    onMutate: () => {
      setCheckInError(undefined);
    },
    onSuccess: (a) => {
      setCheckInError(undefined);
      const patientName = resolveParticipantName(a, 'Patient', patientNames);
      notifications.show({
        color: 'teal',
        message: t('queue.checkedIn', { name: patientName }),
      });
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      const patientId = refId(participantRef(a, 'Patient'));
      if (patientId) {
        const target = { openId: ++nextCccdOpenId.current, patientId, patientName, afterCheckIn: true };
        setCccdDialogs((current) => {
          if (current.active?.patientId === patientId || current.pending.some((item) => item.patientId === patientId)) {
            return current;
          }
          return current.active
            ? { ...current, pending: [...current.pending, target] }
            : { ...current, active: target };
        });
      }
    },
    onError: async (e, { appointment: target }) => {
      setCheckInError({ appointment: target, error: e });
      await conflict.onError(e, target);
      const windowErr = e instanceof ApiError && (e.code === 'checkin-out-of-window' || e.code === 'business-rule');
      if (!windowErr) {
        notifications.show({ color: 'red', message: e instanceof ApiError ? e.message : t('error.title') });
      }
    },
  });

  const rawAppointments = useMemo(() => {
    if (noMatchedPatients || queueUnknown) return [];
    if (useMultiPatientMode) return multiPatientAppts.data?.appointments ?? [];
    const seen = new Set<string>();
    const out: Appointment[] = [];
    for (const page of appts.data?.pages ?? []) {
      for (const appt of page.appointments) {
        if (appt.id && seen.has(appt.id)) continue;
        if (appt.id) seen.add(appt.id);
        out.push(appt);
      }
    }
    return out;
  }, [noMatchedPatients, queueUnknown, useMultiPatientMode, multiPatientAppts.data, appts.data]);

  const all = rawAppointments
    .map(conflict.current)
    .filter((a) => !myPractitionerRef || participantRef(a, 'Practitioner') === myPractitionerRef);
  const practitionerNames = usePractitionerNames();
  const directoryPatientNames = usePatientNames(all);
  const patientNames: ReadonlyMap<string, string> = (() => {
    if (!selectedPatient && matchedPatients.length === 0) return directoryPatientNames;
    const merged = new Map(directoryPatientNames);
    if (selectedPatient) merged.set(selectedPatient.id, selectedPatient.name);
    for (const p of matchedPatients) {
      if (p.id) {
        const formatted = formatName(p.name);
        if (formatted) merged.set(p.id, formatted);
      }
    }
    return merged;
  })();

  const practitionerOptions = useMemo(
    () =>
      [...practitionerNames.entries()]
        .map(([id, name]) => ({ value: `Practitioner/${id}`, label: name }))
        .sort((a, b) => a.label.localeCompare(b.label, 'vi')),
    [practitionerNames],
  );

  const rows = isDoctorOnly
    ? all.filter((a) =>
        resolveParticipantName(a, 'Patient', patientNames).toLowerCase().includes(text.trim().toLowerCase()),
      )
    : all;
  const hasMore =
    !queueUnknown &&
    !noMatchedPatients &&
    (useMultiPatientMode ? Boolean(multiPatientAppts.data?.hasMore) : Boolean(appts.hasNextPage));
  const isQueueLoading =
    (patientSearchEnabled && patientSearch.isLoading) ||
    (useMultiPatientMode ? multiPatientAppts.isLoading : useSinglePagedMode && appts.isLoading);
  const queueError =
    (patientSearchEnabled ? patientSearch.error : null) ??
    (useMultiPatientMode ? multiPatientAppts.error : useSinglePagedMode ? appts.error : null);
  const isWindowError =
    checkInError?.error instanceof ApiError &&
    (checkInError.error.code === 'checkin-out-of-window' || checkInError.error.code === 'business-rule');

  return (
    <div className="shp-page">
      <PageHeader
        title={t('queue.title')}
        sub={`${activeDay.format('dddd, DD/MM/YYYY')} · ${
          isDoctorOnly
            ? 'Khi bệnh nhân được điều dưỡng Check-in (trạng thái Đã đến), phiếu khám sẽ tự động mở để bác sĩ bắt đầu khám.'
            : t('queue.sub')
        }`}
        actions={
          isNurse ? (
            <Group gap="xs">
              <Button variant="light" component={Link} to="/registration">
                {t('nav.registerPatient')}
              </Button>
              <Button onClick={() => setBookingOnBehalf(true)}>{t('queue.bookOnBehalf')}</Button>
            </Group>
          ) : undefined
        }
      />
      <div className="shp-kpis">
        <KpiTile
          value={queueUnknown || status ? '—' : hasMore ? `${all.length}+` : all.length}
          label={t('common.all')}
          active={!status}
          onClick={() => setStatus(undefined)}
        />
        {STATUSES.map((s) => {
          const count = all.filter((a) => a.status === s).length;
          const tileValue =
            queueUnknown || (status && status !== s)
              ? '—'
              : hasMore
                ? `${status ? all.length : count}+`
                : status
                  ? all.length
                  : count;
          return (
            <KpiTile
              key={s}
              value={tileValue}
              label={t(`status.${s}`)}
              active={status === s}
              onClick={() => setStatus(status === s ? undefined : s)}
            />
          );
        })}
      </div>
      <ProblemAlert error={queueError} />
      {checkInError &&
        (isWindowError ? (
          <Alert
            color="orange"
            mb="md"
            withCloseButton
            onClose={() => setCheckInError(undefined)}
            title={t('queue.checkInWindowTitle')}
          >
            <div>
              {t('queue.checkInWindowBody', {
                name: resolveParticipantName(checkInError.appointment, 'Patient', patientNames),
                time: formatTime(checkInError.appointment.start),
              })}
            </div>
            {isNurse && activeDay.isSame(today, 'day') && (
              <Group mt="xs">
                <Button
                  size="xs"
                  color="orange"
                  variant="filled"
                  loading={checkInMut.isPending}
                  onClick={() =>
                    checkInMut.mutate({ appointment: conflict.current(checkInError.appointment), force: true })
                  }
                >
                  Tiếp nhận ngoại lệ trong ngày
                </Button>
              </Group>
            )}
          </Alert>
        ) : (
          <ProblemAlert error={checkInError.error} />
        ))}
      <Card
        title={t('home.todayAppointments')}
        count={queueUnknown ? undefined : rows.length}
        flush
        actions={
          <Group gap="xs" wrap="wrap">
            <DatePickerInput
              size="xs"
              // The accessible name has to contain the visible date (WCAG 2.5.3, label in name).
              aria-label={
                selectedDate ? `${t('queue.date')}: ${dayjs(selectedDate).format('DD/MM/YYYY')}` : t('queue.date')
              }
              title={t('queue.date')}
              value={selectedDate}
              onChange={setSelectedDate}
              valueFormat="DD/MM/YYYY"
              w={130}
            />
            {!activeDay.isSame(today, 'day') && (
              <Button size="xs" variant="subtle" onClick={() => setSelectedDate(today.toDate())}>
                {t('queue.today')}
              </Button>
            )}
            {!isDoctorOnly && (
              <Select
                size="xs"
                w={200}
                searchable
                clearable
                aria-label={t('queue.filterDoctor')}
                placeholder={t('queue.allDoctors')}
                data={practitionerOptions}
                value={practitionerFilter}
                onChange={setPractitionerFilter}
              />
            )}
            <TextInput
              size="xs"
              w={210}
              aria-label={t('queue.searchPatient')}
              leftSection={<IconSearch size={14} />}
              placeholder={isDoctorOnly ? t('queue.searchPatientNamePlaceholder') : t('queue.searchPatientPlaceholder')}
              value={text}
              onChange={(e) => {
                setSelectedPatient(undefined);
                setText(e.currentTarget.value);
              }}
            />
          </Group>
        }
      >
        {!isDoctorOnly && text.trim() !== '' && !canSearchPatients(text) && (
          <Text size="xs" c="dimmed" px="md" py="xs">
            {t('queue.searchMinChars')}
          </Text>
        )}
        {selectedPatient && (
          <Group gap="xs" px="md" py="xs" style={{ borderBottom: '1px solid var(--mantine-color-gray-2)' }}>
            <Text size="xs" fw={600}>
              {selectedPatient.name}
            </Text>
            <Button
              size="xs"
              variant="subtle"
              onClick={() => {
                setSelectedPatient(undefined);
                setText('');
              }}
            >
              {t('queue.clearPatientFilter')}
            </Button>
          </Group>
        )}
        {!selectedPatient && patientSearchEnabled && !patientSearch.isLoading && matchedPatients.length > 1 && (
          <Group gap="xs" px="md" py="xs" wrap="wrap" style={{ borderBottom: '1px solid var(--mantine-color-gray-2)' }}>
            <Text size="xs" c="dimmed">
              {tooManyMatchedPatients
                ? t('queue.tooManyPatientsHint', {
                    count:
                      matchedPatients.length >= PATIENT_SEARCH_LIMIT
                        ? `${PATIENT_SEARCH_LIMIT}+`
                        : matchedPatients.length,
                  })
                : t('queue.pickPatientHint', { count: matchedPatients.length })}
            </Text>
            {matchedPatients.map((p) => {
              if (!p.id) return null;
              const name = formatName(p.name) || p.id;
              const mrn = p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
              const details = [name, mrn, formatBirthDate(p.birthDate)].filter(Boolean).join(' · ');
              return (
                <Button key={p.id} size="xs" variant="light" onClick={() => setSelectedPatient({ id: p.id!, name })}>
                  {details}
                </Button>
              );
            })}
          </Group>
        )}
        {isQueueLoading ? (
          <Loading />
        ) : queueUnknown ? null : rows.length === 0 ? (
          <EmptyState title={t('common.noData')} />
        ) : (
          <table className="shp-tbl">
            <thead>
              <tr>
                <th>{t('queue.time')}</th>
                <th>{t('appt.patient')}</th>
                {!isDoctorOnly && <th>{t('appt.doctor')}</th>}
                <th>{t('appt.specialty')}</th>
                <th>{t('appt.status')}</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {rows.map((a) => {
                const patientId = refId(participantRef(a, 'Patient'));
                const patName = resolveParticipantName(a, 'Patient', patientNames);
                const docName = resolveParticipantName(a, 'Practitioner', practitionerNames);
                return (
                  <tr key={a.id}>
                    <td className="strong">{formatTime(a.start)}</td>
                    <td>
                      {patientId ? (
                        <Link to={`/patients/${patientId}`} state={{ backTo: '/queue', backLabel: t('nav.queue') }}>
                          {patName}
                        </Link>
                      ) : (
                        patName
                      )}
                    </td>
                    {!isDoctorOnly && <td>{docName}</td>}
                    <td>{specialtyName(appointmentSpecialty(a))}</td>
                    <td>
                      <StatusChip status={a.status} />
                    </td>
                    <td className="tight">
                      <Group gap={4} wrap="nowrap">
                        {isDoctorOnly && patientId && (
                          <>
                            {a.status === 'arrived' && (
                              <Button
                                size="xs"
                                leftSection={<IconStethoscope size={14} />}
                                loading={openEncounterMut.isPending && openEncounterMut.variables?.id === a.id}
                                onClick={() => openEncounterMut.mutate(a)}
                              >
                                {t('queue.startEncounter')}
                              </Button>
                            )}
                            {a.status === 'booked' && (
                              <Tooltip label="Phiếu khám được tự động mở ngay khi điều dưỡng quầy tiếp đón Check-in cho bệnh nhân.">
                                <span className="shp-chip shp-chip--muted">Chờ ĐD check-in</span>
                              </Tooltip>
                            )}
                            {a.status === 'fulfilled' && (
                              <Button
                                size="xs"
                                variant="default"
                                loading={openEncounterMut.isPending && openEncounterMut.variables?.id === a.id}
                                onClick={() => openEncounterMut.mutate(a)}
                              >
                                Xem phiếu khám
                              </Button>
                            )}
                            <Button
                              size="xs"
                              variant="light"
                              component={Link}
                              to={`/patients/${patientId}`}
                              state={{ backTo: '/queue', backLabel: t('nav.queue') }}
                            >
                              {t('queue.viewPatient')}
                            </Button>
                          </>
                        )}
                        {isNurse && a.status === 'booked' && (
                          <>
                            <Button
                              size="xs"
                              loading={checkInMut.isPending && checkInMut.variables?.appointment.id === a.id}
                              onClick={() => checkInMut.mutate({ appointment: a })}
                            >
                              {t('queue.checkIn')}
                            </Button>
                            <Button size="xs" variant="subtle" onClick={() => setRescheduling(a)}>
                              {t('appt.reschedule')}
                            </Button>
                            <Button
                              size="xs"
                              variant="subtle"
                              color="red"
                              style={{ color: '#a61e1e' }}
                              onClick={() => setCancelling(a)}
                            >
                              {t('appt.cancel')}
                            </Button>
                          </>
                        )}
                        {isNurse && a.status === 'arrived' && (
                          <>
                            <Button
                              size="xs"
                              variant="light"
                              leftSection={<IconHeartbeat size={14} />}
                              loading={openEncounterMut.isPending && openEncounterMut.variables?.id === a.id}
                              onClick={() => openEncounterMut.mutate(a)}
                            >
                              Ghi sinh hiệu
                            </Button>
                            <Button
                              size="xs"
                              variant="subtle"
                              color="red"
                              style={{ color: '#a61e1e' }}
                              onClick={() => setCancelling(a)}
                            >
                              {t('appt.cancel')}
                            </Button>
                          </>
                        )}
                        {isNurse && patientId && (
                          <Button
                            size="xs"
                            variant="subtle"
                            onClick={() => {
                              const target = {
                                openId: ++nextCccdOpenId.current,
                                patientId,
                                patientName: patName,
                                afterCheckIn: false,
                              };
                              setCccdDialogs((current) => ({
                                ...current,
                                active: target,
                                pending: current.pending.filter((item) => item.patientId !== patientId),
                              }));
                            }}
                          >
                            {t('cccd.button')}
                          </Button>
                        )}
                      </Group>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
        {!isQueueLoading && hasMore && (
          <Group
            justify="space-between"
            align="center"
            px="md"
            py="sm"
            style={{ borderTop: '1px solid var(--mantine-color-gray-2)' }}
          >
            <Text size="sm" c="dimmed">
              {t('queue.moreResults', { count: rows.length })}
            </Text>
            {useSinglePagedMode && appts.hasNextPage && (
              <Button
                size="xs"
                variant="default"
                loading={appts.isFetchingNextPage}
                onClick={() => void appts.fetchNextPage()}
              >
                {t('queue.loadMore')}
              </Button>
            )}
          </Group>
        )}
      </Card>
      {bookingOnBehalf && (
        <BookOnBehalfModal
          onClose={() => {
            setBookingOnBehalf(false);
            if (searchParams.get('book') === '1') {
              const next = new URLSearchParams(searchParams);
              next.delete('book');
              next.delete('specialty');
              next.delete('practitioner');
              next.delete('date');
              next.delete('slot');
              setSearchParams(next, { replace: true });
            }
          }}
        />
      )}
      {rescheduling && (
        <RescheduleModal
          appointment={conflict.current(rescheduling)}
          conflict={conflict}
          staff
          onClose={() => setRescheduling(undefined)}
        />
      )}
      {cancelling && (
        <CancelOnBehalfModal
          appointment={conflict.current(cancelling)}
          conflict={conflict}
          onClose={() => setCancelling(undefined)}
        />
      )}
      {cccdTarget && (
        <CccdSupplementModal
          key={cccdTarget.openId}
          patientId={cccdTarget.patientId}
          patientName={cccdTarget.patientName}
          afterCheckIn={cccdTarget.afterCheckIn}
          onClose={() =>
            setCccdDialogs((current) => ({ active: current.pending[0], pending: current.pending.slice(1) }))
          }
        />
      )}
    </div>
  );
}
