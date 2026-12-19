import { Group, SegmentedControl, Select } from '@mantine/core';
import type { Encounter } from '@medplum/fhirtypes';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { searchEncounters, searchPatients } from '@/api/clinical';
import { conceptText, formatDateTime, formatName, refId } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { vnToday } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';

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
  const [params] = useSearchParams();
  const [status, setStatus] = useState('all');
  const [patientQuery, setPatientQuery] = useState('');
  const [selectedPatient, setSelectedPatient] = useState<string | null>(() => params.get('patient'));

  const patientMatches = useQuery({
    queryKey: ['encounter-patient-picker', patientQuery],
    queryFn: () => searchPatients(patientQuery.trim()),
    enabled: patientQuery.trim().length >= 2,
  });

  const encounters = useQuery({
    queryKey: ['encounters-list', selectedPatient, status],
    queryFn: () => loadClinicEncounters(selectedPatient, status),
  });

  const patientOptions = (patientMatches.data ?? [])
    .filter((p) => p.id)
    .map((p) => {
      const mrn = p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
      return {
        value: p.id as string,
        label: `${formatName(p.name)}${mrn ? ` (${mrn})` : ''}`,
      };
    });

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
                { value: 'in-progress', label: t('status.in-progress') },
                { value: 'finished', label: t('status.finished') },
              ]}
            />
          </Group>
        }
      />
      <ProblemAlert error={encounters.error} />
      <Card flush count={encounters.data?.length} title={t('encounter.title')}>
        {encounters.isLoading ? (
          <Loading />
        ) : (encounters.data ?? []).length === 0 ? (
          <EmptyState title={t('common.noData')} />
        ) : (
          <table className="shp-tbl">
            <thead>
              <tr>
                <th>{t('encounter.period')}</th>
                <th>{t('appt.patient')}</th>
                <th>{t('encounter.reason')}</th>
                <th>{t('appt.doctor')}</th>
                <th>{t('appt.status')}</th>
              </tr>
            </thead>
            <tbody>
              {(encounters.data ?? []).map((e) => (
                <tr key={e.id}>
                  <td className="strong">
                    <Link to={`/encounters/${e.id}`}>{formatDateTime(e.period?.start)}</Link>
                  </td>
                  <td>
                    <Link to={`/patients/${refId(e.subject)}`}>{e.subject?.display}</Link>
                  </td>
                  <td>{conceptText(e.reasonCode?.[0])}</td>
                  <td>{e.participant?.[0]?.individual?.display}</td>
                  <td>
                    <StatusChip status={e.status} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  );
}
