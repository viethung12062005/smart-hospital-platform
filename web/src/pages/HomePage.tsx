import { Alert, Button, Group, Text } from '@mantine/core';
import { IconUserPlus } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router-dom';
import { DAILY_TOKEN_LIMIT, getUsage, listKbDocuments } from '@/api/ai';
import { listBreakGlassReviews } from '@/api/audit';
import { getMe, listMyProfiles } from '@/api/clinical';
import { formatDateTime, refId } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { vnToday } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, KpiTile, PageHeader, StatusChip } from '@/components/ui';
import { resolveParticipantName, usePatientNames, usePractitionerNames } from '@/hooks/useDirectoryNames';
import { useDisplayUserName } from '@/hooks/useDisplayUserName';
import { menusFor } from '@/layout/menus';

/** Home page by role: operational KPIs, pending actions, and shortcuts to permitted screens. */
export function HomePage() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { user } = useAuth();
  const displayName = useDisplayUserName();
  const roles = user?.roles ?? [];
  const isPatient = roles.includes('patient');
  const isNurse = roles.includes('nurse');
  const isDoctor = roles.includes('doctor');
  const isDoctorOnly = isDoctor && !isNurse;
  const isStaff = isNurse || isDoctor;
  const isAdmin = roles.includes('admin');
  const isDpo = roles.includes('dpo');

  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isPatient || isStaff });
  const hasLinkedProfiles = isPatient && (me.data?.linkedProfiles?.length ?? 0) > 0;
  const myProfiles = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
    enabled: hasLinkedProfiles,
  });
  const myPractitionerRef = isDoctorOnly ? (me.data?.fhirUser ?? user?.fhirUser) : undefined;
  const today = vnToday();
  const todayIso = today.format('YYYY-MM-DD');

  const familyPatientRefs =
    isPatient && me.data?.fhirUser
      ? Array.from(
          new Set([
            me.data.fhirUser,
            ...(me.data.linkedProfiles ?? []).map((l) =>
              l.patientId.startsWith('Patient/') ? l.patientId : `Patient/${l.patientId}`,
            ),
          ]),
        )
      : [];

  const appts = useQuery({
    queryKey: ['home-appointments', isPatient, familyPatientRefs],
    enabled: (isPatient && familyPatientRefs.length > 0) || isStaff,
    queryFn: async () => {
      if (!isPatient) {
        return searchAppointments({
          from: todayIso,
          to: today.add(1, 'day').format('YYYY-MM-DD'),
        });
      }
      const fromNow = dayjs().format();
      const lists = await Promise.all(
        familyPatientRefs.map((ref) => searchAppointments({ patient: ref, status: 'booked', from: fromNow })),
      );
      return lists.flat().sort((a, b) => dayjs(a.start).valueOf() - dayjs(b.start).valueOf());
    },
  });
  const list = (appts.data ?? []).filter(
    (a) => !myPractitionerRef || participantRef(a, 'Practitioner') === myPractitionerRef,
  );
  const ownBookedCount = isPatient
    ? list.filter((a) => participantRef(a, 'Patient') === me.data?.fhirUser).length
    : list.length;
  const hasLinkedUpcomingOnHome = isPatient && list.length > ownBookedCount;
  const linkedDisplayMap = new Map(
    (myProfiles.data ?? []).map((p) => [
      p.patientId.startsWith('Patient/') ? p.patientId : `Patient/${p.patientId}`,
      `${p.displayName ?? p.patientId} (${t(`relatives.rel.${p.relationship}`, { defaultValue: p.relationship })})`,
    ]),
  );

  const adminKb = useQuery({
    queryKey: ['ai', 'kb'],
    queryFn: () => listKbDocuments(),
    enabled: isAdmin,
  });
  const adminUsageToday = useQuery({
    queryKey: ['ai', 'usage', 'today', todayIso],
    queryFn: () => getUsage({ from: todayIso, to: todayIso, groupBy: 'day' }),
    enabled: isAdmin,
  });
  const breakGlassPending = useQuery({
    queryKey: ['audit', 'break-glass', 'home'],
    queryFn: ({ signal }) => listBreakGlassReviews(20, signal),
    enabled: isDpo,
  });

  const practitionerNames = usePractitionerNames(isPatient);
  const patientNames = usePatientNames(list, isStaff);
  const links = menusFor(roles)
    .flatMap((g) => g.links)
    .filter((l) => l.href !== '/');

  const kbDocs = adminKb.data ?? [];
  const kbIndexedCount = kbDocs.filter((d) => d.status === 'indexed').length;
  const kbDraftCount = kbDocs.filter((d) => d.status === 'draft').length;
  const usedTokensToday = (adminUsageToday.data ?? []).reduce((acc, r) => acc + r.inputTokens + r.outputTokens, 0);
  const tokenPercent = ((usedTokensToday / DAILY_TOKEN_LIMIT) * 100).toFixed(1);
  const pendingReviews = breakGlassPending.data ?? [];

  return (
    <div className="shp-page">
      <PageHeader
        title={t('home.hello', { name: displayName || user?.name || '' })}
        sub={t('home.sub', {
          role: roles.map((r) => t(`role.${r}`)).join(', '),
          date: dayjs().format('dddd, DD/MM/YYYY'),
        })}
      />
      {isPatient && me.isSuccess && !me.data?.fhirUser && (
        <Alert
          mb="md"
          variant="light"
          icon={<IconUserPlus size={18} />}
          title="Hoàn tất hồ sơ bệnh nhân mới để đặt lịch khám"
        >
          <Group justify="space-between" align="center" wrap="wrap" gap="sm">
            <Text size="sm" style={{ flex: 1, minWidth: 260 }}>
              Tài khoản của bạn chưa gắn mã bệnh nhân (MRN). Vui lòng khai báo thông tin hành chính để tạo hồ sơ bệnh
              nhân mới, hoặc liên kết với hồ sơ đã từng khám tại bệnh viện.
            </Text>
            <Group gap="xs">
              <Button size="xs" component={Link} to="/profile" leftSection={<IconUserPlus size={14} />}>
                Đăng ký hồ sơ mới
              </Button>
              <Button size="xs" variant="default" component={Link} to="/claim-record">
                Liên kết hồ sơ đã có
              </Button>
            </Group>
          </Group>
        </Alert>
      )}
      {(isPatient || isStaff || isAdmin || isDpo) && (
        <div className="shp-kpis">
          {isPatient && (
            <>
              <KpiTile
                value={list.length}
                label={t('home.upcoming')}
                onClick={() => navigate(hasLinkedUpcomingOnHome ? '/appointments?patient=all' : '/appointments')}
              />
              <KpiTile
                value={`${ownBookedCount} / 3`}
                label="Hạn mức lịch hẹn sắp tới"
                onClick={() => navigate('/book')}
              />
              <KpiTile
                value={me.data?.linkedProfiles?.length ?? 0}
                label={t('nav.relatives')}
                onClick={() => navigate('/relatives')}
              />
            </>
          )}
          {isStaff && (
            <>
              <KpiTile value={list.length} label={t('home.todayAppointments')} onClick={() => navigate('/queue')} />
              <KpiTile
                value={list.filter((a) => a.status === 'booked').length}
                label={t('status.booked')}
                onClick={() => navigate('/queue?status=booked')}
              />
              <KpiTile
                value={list.filter((a) => a.status === 'arrived').length}
                label={t('home.waiting')}
                onClick={() => navigate('/queue?status=arrived')}
              />
              <KpiTile
                value={list.filter((a) => a.status === 'fulfilled').length}
                label={t('status.fulfilled')}
                onClick={() => navigate('/queue?status=fulfilled')}
              />
            </>
          )}
          {isAdmin && !isStaff && (
            <>
              <KpiTile
                value={kbIndexedCount}
                label="Phác đồ đang áp dụng"
                onClick={() => navigate('/knowledge?status=indexed')}
              />
              <KpiTile
                value={kbDraftCount}
                label="Bản nháp chờ duyệt"
                onClick={() => navigate('/knowledge?status=draft')}
              />
              <KpiTile
                value={`${tokenPercent}%`}
                label="Hạn mức token AI hôm nay"
                onClick={() => navigate('/ai-usage')}
              />
            </>
          )}
          {isDpo && !isAdmin && (
            <>
              <KpiTile
                value={pendingReviews.length}
                label="Phiên truy cập khẩn cấp chờ đánh giá"
                onClick={() => navigate('/audit?tab=reviews')}
              />
              <KpiTile value="90 ngày" label="Phạm vi tra cứu trực tuyến" onClick={() => navigate('/audit')} />
              <KpiTile
                value="366 ngày"
                label="Phạm vi kết xuất báo cáo CSV"
                onClick={() => navigate('/audit?tab=exports')}
              />
            </>
          )}
        </div>
      )}
      <div style={{ display: 'grid', gap: 16, gridTemplateColumns: 'repeat(auto-fit, minmax(320px, 1fr))' }}>
        {(isPatient || isStaff) && (
          <Card
            title={isPatient ? t('home.upcoming') : t('home.todayAppointments')}
            count={list.length}
            flush
            actions={
              isStaff ? (
                <Button size="xs" variant="light" component={Link} to="/queue">
                  {t('queue.openQueue')}
                </Button>
              ) : (
                <Group gap={6}>
                  <Button size="xs" component={Link} to="/book">
                    {t('nav.book')}
                  </Button>
                  <Button
                    size="xs"
                    variant="light"
                    component={Link}
                    to={hasLinkedUpcomingOnHome ? '/appointments?patient=all' : '/appointments'}
                  >
                    {t('common.view')}
                  </Button>
                </Group>
              )
            }
          >
            <table className="shp-tbl">
              <tbody>
                {list.slice(0, 6).map((a) => {
                  const patientId = refId(participantRef(a, 'Patient'));
                  return (
                    <tr key={a.id}>
                      <td>
                        <span className="strong">{formatDateTime(a.start)}</span>
                        <span className="sub">
                          {isPatient ? (
                            (() => {
                              const pRef = participantRef(a, 'Patient');
                              const docLabel = resolveParticipantName(a, 'Practitioner', practitionerNames);
                              if (pRef && pRef !== me.data?.fhirUser) {
                                const who =
                                  linkedDisplayMap.get(pRef) ??
                                  resolveParticipantName(a, 'Patient', new Map<string, string>());
                                return `${docLabel} · Người khám: ${who}`;
                              }
                              return docLabel;
                            })()
                          ) : patientId ? (
                            <Link to={`/patients/${patientId}`}>
                              {resolveParticipantName(a, 'Patient', patientNames)}
                            </Link>
                          ) : (
                            resolveParticipantName(a, 'Patient', patientNames)
                          )}
                        </span>
                      </td>
                      <td className="tight">
                        <Group gap={6} wrap="nowrap" justify="flex-end">
                          <StatusChip status={a.status} />
                          {isStaff && patientId && (
                            <Button size="xs" variant="subtle" component={Link} to={`/patients/${patientId}`}>
                              {t('queue.viewPatient')}
                            </Button>
                          )}
                        </Group>
                      </td>
                    </tr>
                  );
                })}
                {list.length === 0 && (
                  <tr>
                    <td style={{ color: 'var(--shp-muted)' }}>{t('common.noData')}</td>
                  </tr>
                )}
              </tbody>
            </table>
          </Card>
        )}

        {isDpo && !isStaff && (
          <Card
            title={t('audit.pendingReviews')}
            count={pendingReviews.length}
            flush
            actions={
              <Button size="xs" variant="light" component={Link} to="/audit?tab=reviews">
                Mở hậu kiểm khẩn cấp
              </Button>
            }
          >
            <table className="shp-tbl">
              <tbody>
                {pendingReviews.slice(0, 5).map((item) => (
                  <tr key={item.id}>
                    <td>
                      <span className="strong">{formatDateTime(item.occurredAt)}</span>
                      <span className="sub">{item.reason || item.practitionerRef || item.actorSubject || item.id}</span>
                    </td>
                    <td className="tight">
                      <Button size="xs" variant="light" component={Link} to="/audit?tab=reviews">
                        {t('audit.review')}
                      </Button>
                    </td>
                  </tr>
                ))}
                {pendingReviews.length === 0 && (
                  <tr>
                    <td style={{ color: 'var(--shp-muted)' }}>
                      <Text size="sm" c="dimmed">
                        {t('audit.noPendingReviews')}
                      </Text>
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </Card>
        )}

        <Card title={t('home.shortcuts')}>
          <Group gap="xs">
            {links.map((l) => (
              <Button key={l.href} component={Link} to={l.href} variant="light" leftSection={l.icon}>
                {t(`nav.${l.label}`)}
              </Button>
            ))}
          </Group>
        </Card>
      </div>
    </div>
  );
}
