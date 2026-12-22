import { Alert, Button, Group, SegmentedControl, Select, Stack, Text } from '@mantine/core';
import type { Encounter } from '@medplum/fhirtypes';
import { IconInfoCircle } from '@tabler/icons-react';
import { useQueries, useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useLocation, useSearchParams } from 'react-router-dom';
import { getMe, getPatient, searchEncounters, searchPatients } from '@/api/clinical';
import { conceptText, formatDateTime, formatName, formatTime, refId } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { vnToday } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { PatientBanner } from '@/components/PatientSummary';
import { BackBar, Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
import { usePractitionerNames } from '@/hooks/useDirectoryNames';

async function loadClinicEncounters(selectedPatient: string | null, status: string): Promise<Encounter[]> {
  const statusFilter = status === 'all' ? undefined : status;
  if (selectedPatient) {
    return searchEncounters({ patient: `Patient/${selectedPatient}`, status: statusFilter });
  }
  // C12 requires `patient` on GET /fhir/Encounter; discover recent clinic patients via appointments (±7 days).
  const today = vnToday();
  const appts = await searchAppointments({
    from: today.subtract(7, 'day').format('YYYY-MM-DD'),
    to: today.add(7, 'day').format('YYYY-MM-DD'),
  });
  const patientRefs = Array.from(
    new Set(
      appts
        .map((a) => participantRef(a, 'Patient'))
        .filter((ref): ref is string => Boolean(ref && ref.startsWith('Patient/'))),
    ),
  ).slice(0, 15);
  if (patientRefs.length === 0) return [];
  const settled = await Promise.allSettled(
    patientRefs.map((patient) => searchEncounters({ patient, status: statusFilter })),
  );
  const byId = new Map<string, Encounter>();
  for (const r of settled) {
    if (r.status === 'fulfilled') {
      for (const e of r.value) {
        if (e.id) byId.set(e.id, e);
      }
    }
  }
  return [...byId.values()].sort((a, b) => Date.parse(b.period?.start ?? '') - Date.parse(a.period?.start ?? ''));
}

/** Encounter list filtered by status and optional patient search (respecting C12 patient-scoped Encounter API). */
export function EncountersPage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const location = useLocation();
  const isNurse = Boolean(user?.roles.includes('nurse'));
  const isDoctorOnly = Boolean(user?.roles.includes('doctor') && !isNurse);
  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctorOnly });
  const myPractitionerRef = isDoctorOnly ? (me.data?.fhirUser ?? user?.fhirUser) : undefined;

  const [params, setParams] = useSearchParams();
  const selectedPatient = params.get('patient');
  const [status, setStatus] = useState('all');
  const [patientQuery, setPatientQuery] = useState('');
  const setSelectedPatient = (v: string | null) => {
    setParams(v ? { patient: v } : {});
  };

  const selectedPatientQuery = useQuery({
    queryKey: ['patient-name', selectedPatient],
    queryFn: () => getPatient(selectedPatient!),
    enabled: !!selectedPatient,
    staleTime: 5 * 60_000,
    retry: false,
  });

  const today = vnToday();
  const selectedPatientTodayAppts = useQuery({
    queryKey: ['encounter-selected-patient-today', selectedPatient, today.format('YYYY-MM-DD')],
    queryFn: () =>
      searchAppointments({
        from: today.format('YYYY-MM-DD'),
        to: today.add(1, 'day').format('YYYY-MM-DD'),
      }),
    enabled: !!selectedPatient,
  });

  const patientMatches = useQuery({
    queryKey: ['encounter-patient-picker', patientQuery],
    queryFn: () => searchPatients(patientQuery.trim()),
    enabled: patientQuery.trim().length >= 3,
  });

  const encounters = useQuery({
    queryKey: ['encounters-list', selectedPatient, status],
    queryFn: () => loadClinicEncounters(selectedPatient, status),
    enabled: !isDoctorOnly || Boolean(myPractitionerRef),
  });

  const visibleEncounters = useMemo(() => {
    const all = encounters.data ?? [];
    if (!isDoctorOnly || !myPractitionerRef) return all;
    return all.filter((e) => e.participant?.some((p) => p.individual?.reference === myPractitionerRef));
  }, [encounters.data, isDoctorOnly, myPractitionerRef]);

  const practitionerNames = usePractitionerNames(!isDoctorOnly);
  const missingPatientIds = useMemo(() => {
    const ids = new Set<string>();
    for (const e of visibleEncounters) {
      if (e.subject?.display) continue;
      const pid = refId(e.subject);
      if (pid) ids.add(pid);
    }
    return [...ids].slice(0, 30);
  }, [visibleEncounters]);

  const patientLookups = useQueries({
    queries: missingPatientIds.map((id) => ({
      queryKey: ['patient-name', id],
      queryFn: () => getPatient(id),
      staleTime: 5 * 60_000,
      retry: false,
    })),
  });

  const patientNames = useMemo(() => {
    const map = new Map<string, string>();
    missingPatientIds.forEach((id, idx) => {
      const p = patientLookups[idx]?.data;
      if (p) {
        const name = formatName(p.name);
        if (name) map.set(id, name);
      }
    });
    if (selectedPatient && selectedPatientQuery.data) {
      const name = formatName(selectedPatientQuery.data.name);
      if (name) map.set(selectedPatient, name);
    }
    return map;
  }, [missingPatientIds, patientLookups, selectedPatient, selectedPatientQuery.data]);

  const patientOptions = useMemo(() => {
    const opts = (patientMatches.data ?? [])
      .filter((p) => p.id)
      .map((p) => {
        const mrn = p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
        return {
          value: p.id as string,
          label: `${formatName(p.name)}${mrn ? ` (${mrn})` : ''}`,
        };
      });
    if (selectedPatient && !opts.some((o) => o.value === selectedPatient)) {
      const p = selectedPatientQuery.data;
      const mrn = p?.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
      const label = p ? `${formatName(p.name)}${mrn ? ` (${mrn})` : ''}` : `BN #${selectedPatient.slice(-6)}`;
      opts.unshift({ value: selectedPatient, label });
    }
    return opts;
  }, [patientMatches.data, selectedPatient, selectedPatientQuery.data]);

  const bookedTodayForSelected = useMemo(() => {
    if (!selectedPatient) return undefined;
    return (selectedPatientTodayAppts.data ?? []).find(
      (a) =>
        participantRef(a, 'Patient') === `Patient/${selectedPatient}` &&
        a.status === 'booked' &&
        (!myPractitionerRef || participantRef(a, 'Practitioner') === myPractitionerRef),
    );
  }, [selectedPatient, selectedPatientTodayAppts.data, myPractitionerRef]);

  const hasActiveTodayEncounter = visibleEncounters.some((e) => e.status === 'arrived' || e.status === 'in-progress');
  const currentBackState = { backTo: location.pathname + location.search, backLabel: t('nav.encounters') };

  return (
    <div className="shp-page">
      {selectedPatient && (
        <BackBar
          to={`/patients/${selectedPatient}`}
          label={selectedPatientQuery.data ? `Hồ sơ: ${formatName(selectedPatientQuery.data.name)}` : t('nav.patients')}
        />
      )}
      <PageHeader
        title={t('encounter.title')}
        sub={t('encounter.sub')}
        actions={
          <Group gap="sm" wrap="wrap">
            <Select
              aria-label={t('appt.patient')}
              placeholder="Lọc theo tên / SĐT / mã BN..."
              searchable
              clearable
              nothingFoundMessage={patientQuery.trim().length < 3 ? undefined : t('common.noData')}
              searchValue={patientQuery}
              onSearchChange={setPatientQuery}
              value={selectedPatient}
              onChange={setSelectedPatient}
              data={patientOptions}
              w={280}
            />
            <SegmentedControl
              value={status}
              onChange={setStatus}
              data={[
                { value: 'all', label: t('common.all') },
                { value: 'arrived', label: t('status.arrived') },
                { value: 'in-progress', label: t('status.in-progress') },
                { value: 'finished', label: t('status.finished') },
              ]}
            />
          </Group>
        }
      />
      <ProblemAlert error={encounters.error} />
      <Stack gap="md">
        {selectedPatient && selectedPatientQuery.data && (
          <PatientBanner
            patient={selectedPatientQuery.data}
            actions={
              <Group gap="xs">
                <Button component={Link} to={`/patients/${selectedPatient}`} size="xs" variant="light">
                  {t('queue.viewPatient')}
                </Button>
                <Button size="xs" variant="default" onClick={() => setSelectedPatient(null)}>
                  Xem tất cả BN
                </Button>
              </Group>
            }
          />
        )}

        {selectedPatient && bookedTodayForSelected && !hasActiveTodayEncounter && (
          <Alert
            color="blue"
            variant="light"
            icon={<IconInfoCircle size={18} />}
            title={`Lịch hẹn hôm nay lúc ${formatTime(bookedTodayForSelected.start)} chưa được Check-in`}
          >
            <Group justify="space-between" align="center" wrap="wrap" gap="sm">
              <Text size="sm" style={{ flex: 1, minWidth: 240 }}>
                {isNurse
                  ? 'Phiếu khám hôm nay chỉ được mở sau khi điều dưỡng thực hiện Check-in cho bệnh nhân tại Hàng đợi hôm nay.'
                  : 'Phiếu khám hôm nay sẽ tự động được tạo ngay khi điều dưỡng quầy tiếp đón Check-in cho bệnh nhân. Bác sĩ có thể mở hồ sơ bệnh nhân để xem trước tiền sử và tài liệu.'}
              </Text>
              {isNurse ? (
                <Button component={Link} to="/queue" size="xs">
                  {t('queue.openQueue')}
                </Button>
              ) : (
                <Button component={Link} to={`/patients/${selectedPatient}`} size="xs" variant="light">
                  {t('queue.viewPatient')}
                </Button>
              )}
            </Group>
          </Alert>
        )}

        <Card flush count={visibleEncounters.length} title={t('encounter.title')}>
          {(isDoctorOnly && me.isLoading) || encounters.isLoading ? (
            <Loading />
          ) : visibleEncounters.length === 0 ? (
            <EmptyState
              title={
                selectedPatient
                  ? status === 'all'
                    ? 'Bệnh nhân chưa có phiếu khám nào được mở'
                    : 'Không có phiếu khám nào khớp bộ lọc trạng thái'
                  : t('common.noData')
              }
            />
          ) : (
            <table className="shp-tbl">
              <thead>
                <tr>
                  <th>{t('encounter.period')}</th>
                  <th>{t('appt.patient')}</th>
                  <th>{t('encounter.reason')}</th>
                  {!isDoctorOnly && <th>{t('appt.doctor')}</th>}
                  <th>{t('appt.status')}</th>
                  <th style={{ textAlign: 'right' }}>{t('appt.actions')}</th>
                </tr>
              </thead>
              <tbody>
                {visibleEncounters.map((e) => {
                  const pid = refId(e.subject);
                  const patName = e.subject?.display || (pid ? (patientNames.get(pid) ?? `BN #${pid.slice(-6)}`) : '');
                  const docId = refId(e.participant?.[0]?.individual);
                  const docName =
                    e.participant?.[0]?.individual?.display ||
                    (docId ? (practitionerNames.get(docId) ?? `BS #${docId.slice(-6)}`) : '');
                  const specCode = e.serviceType?.coding?.[0]?.code;
                  const isActive = e.status === 'arrived' || e.status === 'in-progress';
                  // IMPORTANT: Keep row action link labels free of digits (\d) so `getByRole('link', { name: /\d/ })` uniquely matches the date link.
                  const openLabel =
                    e.status === 'in-progress'
                      ? 'Tiếp tục khám'
                      : e.status === 'arrived'
                        ? 'Mở phiếu khám'
                        : 'Xem phiếu khám';
                  return (
                    <tr key={e.id}>
                      <td className="strong">
                        <Link to={`/encounters/${e.id}`} state={currentBackState}>
                          {formatDateTime(e.period?.start)}
                        </Link>
                      </td>
                      <td>
                        {pid ? (
                          <Link to={`/patients/${pid}`} state={currentBackState}>
                            {patName}
                          </Link>
                        ) : (
                          patName
                        )}
                      </td>
                      <td>
                        <div>{conceptText(e.reasonCode?.[0]) || 'Khám ngoại trú'}</div>
                        {specCode && <span className="sub">{specialtyName(specCode)}</span>}
                      </td>
                      {!isDoctorOnly && <td>{docName}</td>}
                      <td>
                        <StatusChip status={e.status} />
                      </td>
                      <td className="tight">
                        <Group gap={6} wrap="nowrap" justify="flex-end">
                          <Button
                            component={Link}
                            to={`/encounters/${e.id}`}
                            state={currentBackState}
                            size="xs"
                            variant={isActive ? 'filled' : 'default'}
                          >
                            {openLabel}
                          </Button>
                          {pid && (
                            <Button
                              component={Link}
                              to={`/patients/${pid}`}
                              state={currentBackState}
                              size="xs"
                              variant="subtle"
                            >
                              Hồ sơ BN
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
        </Card>
      </Stack>
    </div>
  );
}
