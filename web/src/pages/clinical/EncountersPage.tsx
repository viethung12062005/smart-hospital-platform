import { Group, SegmentedControl, Select } from '@mantine/core';
import type { Encounter } from '@medplum/fhirtypes';
import { useQueries, useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getMe, getPatient, searchEncounters, searchPatients } from '@/api/clinical';
import { conceptText, formatDateTime, formatName, refId } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { vnToday } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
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
  const isDoctorOnly = Boolean(user?.roles.includes('doctor') && !user?.roles.includes('nurse'));
  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctorOnly });
  const myPractitionerRef = isDoctorOnly ? me.data?.fhirUser : undefined;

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

  const patientMatches = useQuery({
    queryKey: ['encounter-patient-picker', patientQuery],
    queryFn: () => searchPatients(patientQuery.trim()),
    enabled: patientQuery.trim().length >= 2,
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

  return (
    <div className="shp-page">
      <PageHeader
        title={t('encounter.title')}
        sub={t('encounter.sub')}
        actions={
          <Group gap="sm">
            <Select
              aria-label={t('appt.patient')}
              placeholder={t('patient.searchHint', { defaultValue: 'Tìm bệnh nhân...' })}
              searchable
              clearable
              nothingFoundMessage={patientQuery.trim().length < 2 ? undefined : t('common.noData')}
              searchValue={patientQuery}
              onSearchChange={setPatientQuery}
              value={selectedPatient}
              onChange={setSelectedPatient}
              data={patientOptions}
              w={240}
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
      <Card flush count={visibleEncounters.length} title={t('encounter.title')}>
        {(isDoctorOnly && me.isLoading) || encounters.isLoading ? (
          <Loading />
        ) : visibleEncounters.length === 0 ? (
          <EmptyState title={t('common.noData')} />
        ) : (
          <table className="shp-tbl">
            <thead>
              <tr>
                <th>{t('encounter.period')}</th>
                <th>{t('appt.patient')}</th>
                <th>{t('encounter.reason')}</th>
                {!isDoctorOnly && <th>{t('appt.doctor')}</th>}
                <th>{t('appt.status')}</th>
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
                return (
                  <tr key={e.id}>
                    <td className="strong">
                      <Link to={`/encounters/${e.id}`}>{formatDateTime(e.period?.start)}</Link>
                    </td>
                    <td>{pid ? <Link to={`/patients/${pid}`}>{patName}</Link> : patName}</td>
                    <td>{conceptText(e.reasonCode?.[0])}</td>
                    {!isDoctorOnly && <td>{docName}</td>}
                    <td>
                      <StatusChip status={e.status} />
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  );
}
