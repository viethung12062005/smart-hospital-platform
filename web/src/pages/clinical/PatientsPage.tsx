import { Button, Group, Stack, TextInput } from '@mantine/core';
import type { Patient } from '@medplum/fhirtypes';
import { IconSearch, IconUserPlus } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { canSearchPatients, getPatient, searchPatients } from '@/api/clinical';
import { formatBirthDate, formatName, refId } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { vnToday } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

async function loadRecentPatients(): Promise<Patient[]> {
  const today = vnToday();
  const appts = await searchAppointments({
    from: today.subtract(30, 'day').format('YYYY-MM-DD'),
    to: today.add(14, 'day').format('YYYY-MM-DD'),
  });
  const ids = Array.from(
    new Set(appts.map((a) => refId(participantRef(a, 'Patient'))).filter((id): id is string => Boolean(id))),
  ).slice(0, 20);
  if (ids.length === 0) return [];
  const settled = await Promise.allSettled(ids.map((id) => getPatient(id)));
  const out: Patient[] = [];
  for (const r of settled) {
    if (r.status === 'fulfilled' && r.value.id) out.push(r.value);
  }
  return out;
}

export function PatientsPage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const isNurse = Boolean(user?.roles.includes('nurse'));
  const [input, setInput] = useState('');
  const [query, setQuery] = useState('');

  const recent = useQuery({
    queryKey: ['patients-recent'],
    queryFn: loadRecentPatients,
    enabled: !query,
    staleTime: 5 * 60_000,
  });

  const patients = useQuery({
    queryKey: ['patients', query],
    queryFn: () => searchPatients(query),
    enabled: canSearchPatients(query),
  });

  function submit(e: FormEvent): void {
    e.preventDefault();
    setQuery(input.trim());
  }

  function clearSearch(): void {
    setInput('');
    setQuery('');
  }

  const activeList = query ? (patients.data ?? []) : (recent.data ?? []);
  const isLoading = query ? patients.isLoading : recent.isLoading;
  const activeError = query ? patients.error : recent.error;

  return (
    <div className="shp-page">
      <PageHeader
        title={t('patient.title')}
        sub={t('patient.searchHint')}
        actions={
          isNurse ? (
            <Button component={Link} to="/registration" leftSection={<IconUserPlus size={16} />}>
              Đăng ký bệnh nhân mới
            </Button>
          ) : undefined
        }
      />
      <form onSubmit={submit}>
        <Group mb="md" align="flex-end">
          <TextInput
            style={{ flex: 1, maxWidth: 480 }}
            leftSection={<IconSearch size={16} />}
            placeholder="Nguyen Lan · 0900010001 · BN-2026-000001"
            value={input}
            onChange={(e) => setInput(e.currentTarget.value)}
            aria-label={t('common.search')}
          />
          <Button type="submit" disabled={!canSearchPatients(input)}>
            {t('common.search')}
          </Button>
          {query && (
            <Button variant="default" onClick={clearSearch}>
              {t('common.cancel')}
            </Button>
          )}
        </Group>
      </form>
      <ProblemAlert error={activeError} />
      <Card flush count={activeList.length} title={query ? `“${query}”` : t('patient.recentPatients')}>
        {isLoading ? (
          <Loading />
        ) : activeList.length === 0 ? (
          <Stack align="center" gap="xs" py="md">
            <EmptyState title={query ? t('common.noData') : t('patient.startSearch')} />
            {isNurse && (
              <Button
                component={Link}
                to="/registration"
                variant="light"
                size="xs"
                leftSection={<IconUserPlus size={15} />}
              >
                Đăng ký bệnh nhân mới tại quầy
              </Button>
            )}
          </Stack>
        ) : (
          <table className="shp-tbl">
            <thead>
              <tr>
                <th>{t('patient.mrn')}</th>
                <th>{t('patient.name')}</th>
                <th>{t('patient.birthDate')}</th>
                <th>{t('patient.gender')}</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {activeList.map((p) => (
                <tr key={p.id}>
                  <td style={{ fontFamily: 'var(--shp-mono)' }}>
                    {p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value}
                  </td>
                  <td className="strong">
                    <Link to={`/patients/${p.id}`}>{formatName(p.name)}</Link>
                  </td>
                  <td>{formatBirthDate(p.birthDate)}</td>
                  <td>{t(`gender.${p.gender ?? 'unknown'}`)}</td>
                  <td className="tight">
                    <Button component={Link} to={`/patients/${p.id}`} size="xs" variant="light">
                      {t('common.view')}
                    </Button>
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
