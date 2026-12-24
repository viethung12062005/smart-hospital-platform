import { Button, Group, Text } from '@mantine/core';
import { IconUsers } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import { getMe, listMyProfiles } from '@/api/clinical';
import { listDocuments } from '@/api/documents';
import { refId } from '@/api/fhir';
import { DocumentList } from '@/components/DocumentList';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { useDisplayUserName } from '@/hooks/useDisplayUserName';

/**
 * The patient's own released documents (WEB-25; US-039, AC-05.3), plus released documents of
 * linked child/relative profiles whose authorization scope includes `full` or `records`.
 */
export function MyDocumentsPage() {
  const { t } = useTranslation();
  const [searchParams, setSearchParams] = useSearchParams();
  const displayUserName = useDisplayUserName();
  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const ownPatientId = refId(me.data?.fhirUser);

  const recordLinked = useMemo(
    () => (me.data?.linkedProfiles ?? []).filter((l) => l.scope === 'full' || l.scope === 'records'),
    [me.data?.linkedProfiles],
  );
  const hasRecordRelatives = recordLinked.length > 0;

  const profilesQuery = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
    enabled: hasRecordRelatives,
  });

  const switcherOptions = useMemo(() => {
    if (!ownPatientId) return [];
    const selfLabel =
      me.data?.name?.trim() ||
      (displayUserName && displayUserName !== 'Tài khoản mới' ? displayUserName : undefined) ||
      t('relatives.rel.self');
    const items: { readonly patientId: string; readonly label: string; readonly isSelf: boolean }[] = [
      { patientId: ownPatientId, label: t('common.selfProfile', { name: selfLabel }), isSelf: true },
    ];
    const displayById = new Map((profilesQuery.data ?? []).map((p) => [p.patientId, p]));
    for (const link of recordLinked) {
      const pid = link.patientId.replace(/^Patient\//, '');
      if (pid === ownPatientId || items.some((x) => x.patientId === pid)) continue;
      const managed = displayById.get(pid);
      const name = managed?.displayName?.trim() || pid;
      const relLabel = t(`relatives.rel.${link.relationship}`, { defaultValue: link.relationship });
      items.push({ patientId: pid, label: `${name} · ${relLabel}`, isSelf: false });
    }
    return items;
  }, [ownPatientId, me.data?.name, displayUserName, recordLinked, profilesQuery.data, t]);

  const rawParam = searchParams.get('patient')?.replace(/^Patient\//, '');
  const activePatientId = useMemo(() => {
    if (!ownPatientId) return undefined;
    if (rawParam && switcherOptions.some((o) => o.patientId === rawParam)) return rawParam;
    return ownPatientId;
  }, [ownPatientId, rawParam, switcherOptions]);

  const selectPatient = (pid: string) => {
    const next = new URLSearchParams(searchParams);
    if (!ownPatientId || pid === ownPatientId) {
      next.delete('patient');
    } else {
      next.set('patient', pid);
    }
    setSearchParams(next, { replace: true });
  };

  const documents = useQuery({
    queryKey: ['documents', activePatientId],
    queryFn: () => listDocuments(activePatientId!),
    enabled: !!activePatientId,
  });

  return (
    <div className="shp-page">
      <PageHeader title={t('documents.mine')} sub={t('documents.mineSub')} />
      <ProblemAlert error={me.error ?? documents.error} />
      {switcherOptions.length > 1 && (
        <div style={{ marginBottom: 12 }}>
          <Card>
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Group gap={6} align="center">
                <IconUsers size={16} aria-hidden />
                <Text size="sm" fw={600}>
                  {t('documents.profileFilter')}
                </Text>
              </Group>
              <Group gap={6} wrap="wrap">
                {switcherOptions.map((opt) => (
                  <Button
                    key={opt.patientId}
                    size="xs"
                    variant={activePatientId === opt.patientId ? 'filled' : 'default'}
                    onClick={() => selectPatient(opt.patientId)}
                  >
                    {opt.label}
                  </Button>
                ))}
              </Group>
            </Group>
          </Card>
        </div>
      )}
      <Card>
        {(me.isLoading || documents.isLoading) && <Loading />}
        {((me.data && !activePatientId) || documents.data?.items.length === 0) && (
          <EmptyState title={t('documents.mineEmpty')} />
        )}
        <DocumentList items={documents.data?.items ?? []} truncated={documents.data?.truncated} />
      </Card>
    </div>
  );
}
