import { Button, Group, Text } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { listMyProfiles, type ManagedProfile } from '@/api/clinical';
import { vnDate } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { AddChildModal, AddRelativeModal, RevokeLinkModal } from './RelativeModals';

const MAX_PROFILES = 10;

/**
 * WEB-35 (US-076, US-077 / SCR:relatives): list self and managed child/relative profiles,
 * show scope and expiry date, add child (< 16), add adult relative via OTP, and revoke links.
 */
export function RelativesPage() {
  const { t } = useTranslation();
  const [addingChild, setAddingChild] = useState(false);
  const [addingRelative, setAddingRelative] = useState(false);
  const [revoking, setRevoking] = useState<ManagedProfile | undefined>();

  const profiles = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
  });

  const list = profiles.data ?? [];
  // C23: the limit counts linked profiles only; the self profile is not part of it.
  const linkedCount = list.filter((p) => p.relationship !== 'self').length;
  const atLimit = linkedCount >= MAX_PROFILES;

  function scopeLabel(p: ManagedProfile): string {
    if (p.relationship === 'self') return t('relatives.scope.self');
    return t(`relatives.scope.${p.scope}`, { defaultValue: p.scope });
  }

  function expiresLabel(p: ManagedProfile): string {
    if (p.relationship === 'self') return '—';
    if (p.relationship === 'guardian' && !p.expiresAt) return t('relatives.untilSixteen');
    return p.expiresAt ? vnDate(p.expiresAt) : '—';
  }

  return (
    <div className="shp-page">
      <PageHeader title={t('relatives.title')} sub={t('relatives.sub', { count: linkedCount, max: MAX_PROFILES })} />
      <ProblemAlert error={profiles.error} />
      <Card flush>
        {profiles.isLoading ? (
          <Loading />
        ) : list.length === 0 ? (
          <EmptyState title={t('common.noData')} />
        ) : (
          <table className="shp-tbl">
            <thead>
              <tr>
                <th>{t('relatives.colName')}</th>
                <th>{t('relatives.colRelationship')}</th>
                <th>{t('relatives.colScope')}</th>
                <th>{t('relatives.colExpires')}</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {list.map((p) => {
                const isPending = p.status === 'pending';
                return (
                  <tr key={p.profileId}>
                    <td className="strong">
                      <Group gap="xs" wrap="wrap">
                        <span>{p.displayName ?? p.patientId}</span>
                        {isPending && <span className="shp-chip shp-chip--warn">Chờ xác nhận OTP</span>}
                      </Group>
                    </td>
                    <td>{t(`relatives.rel.${p.relationship}`, { defaultValue: p.relationship })}</td>
                    <td>{scopeLabel(p)}</td>
                    <td>{expiresLabel(p)}</td>
                    <td className="tight">
                      <Group gap={6} wrap="nowrap" justify="flex-end">
                        {isPending ? (
                          <>
                            <Button size="xs" variant="default" disabled>
                              {t('nav.myAppointments')}
                            </Button>
                            <Button size="xs" variant="light" disabled>
                              {t('nav.book')}
                            </Button>
                          </>
                        ) : (
                          <>
                            <Button
                              size="xs"
                              variant="default"
                              component={Link}
                              to={
                                p.relationship === 'self'
                                  ? '/appointments'
                                  : `/appointments?patient=${encodeURIComponent(`Patient/${p.patientId}`)}`
                              }
                            >
                              {t('nav.myAppointments')}
                            </Button>
                            <Button
                              size="xs"
                              variant="light"
                              component={Link}
                              to={`/book?patient=${encodeURIComponent(`Patient/${p.patientId}`)}`}
                            >
                              {t('nav.book')}
                            </Button>
                          </>
                        )}
                        {p.relationship !== 'self' && (
                          <Button
                            size="xs"
                            variant="subtle"
                            color="red"
                            style={{ color: '#a61e1e' }}
                            onClick={() => setRevoking(p)}
                          >
                            {t('relatives.revoke')}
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

      <Group mt="md">
        <Button onClick={() => setAddingChild(true)} disabled={atLimit}>
          {t('relatives.addChild')}
        </Button>
        <Button variant="default" onClick={() => setAddingRelative(true)} disabled={atLimit}>
          {t('relatives.addRelative')}
        </Button>
        {atLimit && (
          <Text size="xs" c="dimmed">
            {t('relatives.limitReached', { max: MAX_PROFILES })}
          </Text>
        )}
      </Group>

      {addingChild && <AddChildModal onClose={() => setAddingChild(false)} />}
      {addingRelative && <AddRelativeModal onClose={() => setAddingRelative(false)} />}
      {revoking && <RevokeLinkModal profile={revoking} onClose={() => setRevoking(undefined)} />}
    </div>
  );
}
