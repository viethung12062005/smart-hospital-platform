import { Button, Group, Select, Stack, Tabs, Text, Tooltip, UnstyledButton } from '@mantine/core';
import type { Appointment, Slot } from '@medplum/fhirtypes';
import { IconCalendarOff, IconCalendarPlus, IconChevronLeft, IconChevronRight, IconSend } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { Fragment, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import { getMe, searchPractitioners } from '@/api/clinical';
import { formatName, formatTime, refId } from '@/api/fhir';
import {
  listLeaveRequests,
  scheduleSpecialtyCode,
  searchAppointments,
  searchSchedules,
  searchSlots,
} from '@/api/scheduling';
import { specialtyName } from '@/api/terminology';
import { VN_TIMEZONE } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, KpiTile, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { resolveParticipantName, usePatientNames } from '@/hooks/useDirectoryNames';
import { LeaveRequestsPanel } from './LeaveRequestsPanel';
import { ScheduleManagementPanel } from './ScheduleManagementPanel';
import { BatchBlockModal, GenerateSlotsModal, LeaveRequestModal, SlotModal } from './SlotDialogs';

const COLOR: Record<string, string> = { free: 'teal', busy: 'info', 'busy-unavailable': 'muted' };

/**
 * Weekly doctor schedule and schedule/template configuration (WEB-06 S1–S6 + weekly slot calendar).
 * Doctors view and block/unblock their own slots (single slot or batch by shift/day); nurses and administrators
 * manage schedules, weekly templates, and slot generation.
 */
export function SchedulePage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const [searchParams] = useSearchParams();
  const canManage = !!user?.roles.some((r) => r === 'nurse' || r === 'admin');
  const isDoctor = Boolean(user?.roles.includes('doctor')) && !canManage;
  const canBlockSlots = canManage || isDoctor;
  const [tab, setTab] = useState<string>(() => {
    const rawTab = searchParams.get('tab');
    return rawTab === 'leaves' || rawTab === 'manage' ? rawTab : 'calendar';
  });
  const [week, setWeek] = useState(() =>
    dayjs()
      .startOf('day')
      .subtract((dayjs().day() + 6) % 7, 'day'),
  );
  const [chosen, setChosen] = useState<string | null>(() => searchParams.get('practitioner'));
  const [chosenSchedule, setChosenSchedule] = useState<string | null>(null);
  const [generating, setGenerating] = useState(false);
  const [selected, setSelected] = useState<Slot | null>(null);
  const [batchRange, setBatchRange] = useState<{ from: string; to: string } | null>(null);
  const [leaveModalDate, setLeaveModalDate] = useState<string | null>(null);

  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctor });
  const practitioners = useQuery({ queryKey: ['practitioners'], queryFn: searchPractitioners, enabled: !isDoctor });
  const practitioner = isDoctor
    ? (refId(me.data?.fhirUser ?? user?.fhirUser) ?? null)
    : (chosen ?? practitioners.data?.[0]?.id ?? null);

  const slots = useQuery({
    queryKey: ['schedule', practitioner, week.format('YYYY-MM-DD')],
    queryFn: () =>
      searchSlots({
        practitioner: practitioner!,
        from: week.format('YYYY-MM-DD'),
        to: week.add(7, 'day').format('YYYY-MM-DD'),
        status: 'free,busy,busy-unavailable',
      }),
    enabled: tab === 'calendar' && !!practitioner,
  });

  const weekAppts = useQuery({
    queryKey: ['schedule-appts', practitioner, week.format('YYYY-MM-DD')],
    queryFn: () =>
      searchAppointments({
        practitioner: practitioner!,
        from: week.format('YYYY-MM-DD'),
        to: week.add(7, 'day').format('YYYY-MM-DD'),
      }),
    enabled: tab === 'calendar' && !!practitioner && !user?.roles.includes('admin'),
  });

  const patientNames = usePatientNames(weekAppts.data ?? [], !user?.roles.includes('admin'));
  const apptBySlotId = new Map<string, Appointment>();
  const apptByStart = new Map<string, Appointment>();
  for (const a of weekAppts.data ?? []) {
    if (a.status === 'cancelled') continue;
    const sid = refId(a.slot?.[0]?.reference);
    if (sid) apptBySlotId.set(sid, a);
    if (a.start) apptByStart.set(dayjs(a.start).format('YYYY-MM-DD HH:mm'), a);
  }
  const appointmentForSlot = (s: Slot): Appointment | undefined =>
    (s.id ? apptBySlotId.get(s.id) : undefined) ??
    (s.start ? apptByStart.get(dayjs(s.start).format('YYYY-MM-DD HH:mm')) : undefined);

  const activeSchedules = useQuery({
    queryKey: ['schedules', 'active', practitioner],
    queryFn: () => searchSchedules({ actor: practitioner!, active: true }),
    enabled: !!practitioner,
  });
  // A doctor has at most one active schedule per specialty; with several, the user picks the one to act on.
  const schedules = activeSchedules.data ?? [];
  const scheduleId = schedules.find((s) => s.id === chosenSchedule)?.id ?? schedules[0]?.id;

  const pendingLeaves = useQuery({
    queryKey: ['leave-requests', 'pending-badge', isDoctor ? practitioner : 'all'],
    queryFn: () => listLeaveRequests({ status: 'pending' }),
    enabled: canManage || (isDoctor && !!practitioner),
  });
  const pendingLeaveCount = pendingLeaves.data?.length ?? 0;
  const tomorrowVn = dayjs().tz(VN_TIMEZONE).add(1, 'day').format('YYYY-MM-DD');

  const days = Array.from({ length: 7 }, (_, i) => week.add(i, 'day'));
  const allSlots = slots.data ?? [];
  const byKey = new Map<string, Slot>();
  const dayStats = new Map<string, { free: number; busy: number; blocked: number }>();
  for (const d of days) dayStats.set(d.format('YYYY-MM-DD'), { free: 0, busy: 0, blocked: 0 });
  let totalFree = 0;
  let totalBusy = 0;
  let totalBlocked = 0;
  for (const s of allSlots) {
    const dt = dayjs(s.start);
    byKey.set(dt.format('YYYY-MM-DD HH:mm'), s);
    const stat = dayStats.get(dt.format('YYYY-MM-DD'));
    if (s.status === 'free') {
      totalFree += 1;
      if (stat) stat.free += 1;
    } else if (s.status === 'busy') {
      totalBusy += 1;
      if (stat) stat.busy += 1;
    } else if (s.status === 'busy-unavailable') {
      totalBlocked += 1;
      if (stat) stat.blocked += 1;
    }
  }
  const times = [...new Set(allSlots.map((s) => formatTime(s.start)))].sort();
  const morningTimes = times.filter((tm) => Number(tm.slice(0, 2)) < 12);
  const afternoonTimes = times.filter((tm) => {
    const hr = Number(tm.slice(0, 2));
    return hr >= 12 && hr < 17;
  });
  const eveningTimes = times.filter((tm) => Number(tm.slice(0, 2)) >= 17);

  const openDefaultBatchBlock = () => {
    const todayStr = dayjs().tz(VN_TIMEZONE).format('YYYY-MM-DD');
    const weekStartStr = week.format('YYYY-MM-DD');
    const weekEndStr = week.add(6, 'day').format('YYYY-MM-DD');
    const defDate = todayStr >= weekStartStr && todayStr <= weekEndStr ? todayStr : weekStartStr;
    setBatchRange({ from: defDate, to: defDate });
  };

  const openDefaultLeaveRequest = () => {
    setLeaveModalDate(tomorrowVn);
  };

  const calendarActions =
    tab === 'calendar' ? (
      <Group gap="xs" wrap="wrap">
        {!isDoctor && (
          <Select
            size="sm"
            w={240}
            aria-label={t('schedule.practitioner')}
            data={(practitioners.data ?? []).map((p) => ({
              value: p.id!,
              label: formatName(p.name),
            }))}
            value={practitioner}
            onChange={(v) => {
              setChosen(v);
              setChosenSchedule(null);
            }}
            searchable
          />
        )}
        {schedules.length > 1 && (
          <Select
            size="sm"
            w={200}
            aria-label={t('schedule.generateSchedule')}
            data={schedules.map((s) => ({
              value: s.id!,
              label: specialtyName(scheduleSpecialtyCode(s)) || s.specialty?.[0]?.coding?.[0]?.display || s.id!,
            }))}
            value={scheduleId ?? null}
            onChange={setChosenSchedule}
            allowDeselect={false}
          />
        )}
        {isDoctor && (
          <Button
            size="sm"
            leftSection={<IconSend size={15} />}
            disabled={!practitioner || !scheduleId}
            onClick={openDefaultLeaveRequest}
          >
            Gửi đơn xin nghỉ phép
          </Button>
        )}
        {canManage && (
          <Button
            variant="light"
            size="sm"
            leftSection={<IconCalendarOff size={16} />}
            disabled={!practitioner}
            onClick={openDefaultBatchBlock}
          >
            Chặn / Mở lịch trực tiếp
          </Button>
        )}
        {canManage && (
          <Button
            variant="light"
            size="sm"
            leftSection={<IconCalendarPlus size={16} />}
            disabled={!scheduleId}
            title={activeSchedules.isSuccess && !scheduleId ? t('schedule.noActiveSchedule') : undefined}
            onClick={() => setGenerating(true)}
          >
            {t('schedule.generate')}
          </Button>
        )}
        <Button
          variant="default"
          size="sm"
          onClick={() => setWeek(week.subtract(7, 'day'))}
          aria-label={t('schedule.prevWeek')}
        >
          <IconChevronLeft size={16} />
        </Button>
        <Button
          variant="default"
          size="sm"
          onClick={() =>
            setWeek(
              dayjs()
                .startOf('day')
                .subtract((dayjs().day() + 6) % 7, 'day'),
            )
          }
        >
          {t('schedule.thisWeek')}
        </Button>
        <Button
          variant="default"
          size="sm"
          onClick={() => setWeek(week.add(7, 'day'))}
          aria-label={t('schedule.nextWeek')}
        >
          <IconChevronRight size={16} />
        </Button>
      </Group>
    ) : undefined;

  return (
    <div className="shp-page">
      <PageHeader title={t('schedule.title')} sub={t('schedule.sub')} actions={calendarActions} />

      <Tabs value={tab} onChange={(v) => setTab(v ?? 'calendar')} keepMounted={false}>
        <Tabs.List mb="md">
          <Tabs.Tab value="calendar">{t('schedule.tabCalendar')}</Tabs.Tab>
          <Tabs.Tab value="leaves">Đơn xin nghỉ phép{pendingLeaveCount > 0 ? ` (${pendingLeaveCount})` : ''}</Tabs.Tab>
          <Tabs.Tab value="manage">{t('schedule.tabManage')}</Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="calendar">
          <Stack gap="md">
            <ProblemAlert error={slots.error ?? practitioners.error ?? me.error ?? activeSchedules.error} />

            <div className="shp-kpis">
              <KpiTile value={allSlots.length} label="Tổng slot tuần này" />
              <KpiTile value={totalFree} label={t('schedule.legendFree')} />
              <KpiTile value={totalBusy} label={t('schedule.legendBusy')} />
              <KpiTile value={totalBlocked} label={t('schedule.legendBlocked')} />
            </div>

            <Card
              title={`Tuần ${week.format('DD/MM')} – ${week.add(6, 'day').format('DD/MM/YYYY')}`}
              flush
              actions={
                <Group gap={6} wrap="wrap">
                  <span className="shp-chip shp-chip--teal">{t('schedule.legendFree')}</span>
                  <span className="shp-chip shp-chip--info">{t('schedule.legendBusy')}</span>
                  <span className="shp-chip shp-chip--muted">{t('schedule.legendBlocked')}</span>
                </Group>
              }
            >
              {slots.isLoading ? (
                <Loading />
              ) : times.length === 0 ? (
                <EmptyState title="Tuần này chưa có khung giờ khám nào được mở" />
              ) : (
                <div style={{ overflowX: 'auto' }}>
                  <div className="shp-week" style={{ minWidth: 860 }}>
                    <div className="h" style={{ display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
                      Giờ
                    </div>
                    {days.map((d) => {
                      const dKey = d.format('YYYY-MM-DD');
                      const st = dayStats.get(dKey) ?? { free: 0, busy: 0, blocked: 0 };
                      const isToday = d.isSame(dayjs(), 'day');
                      const dayTotal = st.free + st.busy + st.blocked;
                      return (
                        <div
                          key={d.format()}
                          className="h"
                          style={isToday ? { background: 'var(--shp-teal-d)' } : undefined}
                        >
                          <div style={{ fontWeight: 700, fontSize: 12.5 }}>{d.format('ddd DD/MM')}</div>
                          <div style={{ fontSize: 10.5, opacity: 0.95, marginTop: 2 }}>
                            {dayTotal === 0
                              ? 'Nghỉ'
                              : `${st.free} trống · ${st.busy} đặt${st.blocked > 0 ? ` · ${st.blocked} chặn` : ''}`}
                          </div>
                          {canManage && dayTotal > 0 && (
                            <button
                              type="button"
                              aria-label={`Chặn / Mở ngày ${d.format('DD/MM/YYYY')}`}
                              onClick={() => setBatchRange({ from: dKey, to: dKey })}
                              style={{
                                marginTop: 5,
                                padding: '2px 8px',
                                fontSize: 10.5,
                                fontWeight: 700,
                                borderRadius: 999,
                                border: 'none',
                                cursor: 'pointer',
                                backgroundColor: '#ffffff',
                                color: 'var(--shp-teal-d)',
                              }}
                            >
                              Chặn / Mở ngày
                            </button>
                          )}
                          {isDoctor && dayTotal > 0 && dKey >= tomorrowVn && scheduleId && (
                            <button
                              type="button"
                              aria-label={`Xin nghỉ ngày ${d.format('DD/MM/YYYY')}`}
                              onClick={() => setLeaveModalDate(dKey)}
                              style={{
                                marginTop: 5,
                                padding: '2px 8px',
                                fontSize: 10.5,
                                fontWeight: 700,
                                borderRadius: 999,
                                border: 'none',
                                cursor: 'pointer',
                                backgroundColor: '#ffffff',
                                color: 'var(--shp-teal-d)',
                              }}
                            >
                              Xin nghỉ ngày
                            </button>
                          )}
                        </div>
                      );
                    })}

                    {morningTimes.length > 0 && (
                      <>
                        <div className="band">Ca sáng (Trước 12:00)</div>
                        {morningTimes.map((time) => (
                          <Row
                            key={time}
                            time={time}
                            days={days}
                            byKey={byKey}
                            appointmentForSlot={appointmentForSlot}
                            patientNames={patientNames}
                            onPick={canBlockSlots ? setSelected : undefined}
                          />
                        ))}
                      </>
                    )}

                    {afternoonTimes.length > 0 && (
                      <>
                        <div className="band">
                          {eveningTimes.length > 0 ? 'Ca chiều (12:00 – 17:00)' : 'Ca chiều (Từ 12:00)'}
                        </div>
                        {afternoonTimes.map((time) => (
                          <Row
                            key={time}
                            time={time}
                            days={days}
                            byKey={byKey}
                            appointmentForSlot={appointmentForSlot}
                            patientNames={patientNames}
                            onPick={canBlockSlots ? setSelected : undefined}
                          />
                        ))}
                      </>
                    )}

                    {eveningTimes.length > 0 && (
                      <>
                        <div className="band">Ca tối (Từ 17:00)</div>
                        {eveningTimes.map((time) => (
                          <Row
                            key={time}
                            time={time}
                            days={days}
                            byKey={byKey}
                            appointmentForSlot={appointmentForSlot}
                            patientNames={patientNames}
                            onPick={canBlockSlots ? setSelected : undefined}
                          />
                        ))}
                      </>
                    )}
                  </div>
                </div>
              )}
            </Card>
          </Stack>
        </Tabs.Panel>

        <Tabs.Panel value="leaves">
          <LeaveRequestsPanel
            canManage={canManage}
            isDoctor={isDoctor}
            practitioners={practitioners.data}
            onOpenCreateLeave={isDoctor && scheduleId ? openDefaultLeaveRequest : undefined}
          />
        </Tabs.Panel>

        <Tabs.Panel value="manage">
          <ScheduleManagementPanel
            canManage={canManage}
            onOpenBatchBlock={
              isDoctor && scheduleId
                ? openDefaultLeaveRequest
                : canManage
                  ? () => {
                      setTab('calendar');
                      openDefaultBatchBlock();
                    }
                  : undefined
            }
          />
        </Tabs.Panel>
      </Tabs>

      {generating && scheduleId && <GenerateSlotsModal scheduleId={scheduleId} onClose={() => setGenerating(false)} />}
      {batchRange && canManage && practitioner && (
        <BatchBlockModal
          practitionerId={practitioner}
          initialFrom={batchRange.from}
          initialTo={batchRange.to}
          onClose={() => setBatchRange(null)}
        />
      )}
      {leaveModalDate && scheduleId && practitioner && (
        <LeaveRequestModal
          scheduleId={scheduleId}
          practitionerId={practitioner}
          initialFrom={leaveModalDate}
          initialTo={leaveModalDate}
          onClose={() => setLeaveModalDate(null)}
        />
      )}
      {selected && (
        <SlotModal
          slot={selected}
          canManage={canBlockSlots}
          isDoctor={isDoctor}
          appointment={appointmentForSlot(selected)}
          patientNames={patientNames}
          onRequestLeave={isDoctor && scheduleId ? (dateStr) => setLeaveModalDate(dateStr) : undefined}
          onClose={() => setSelected(null)}
        />
      )}
    </div>
  );
}

function Row(props: {
  time: string;
  days: dayjs.Dayjs[];
  byKey: Map<string, Slot>;
  appointmentForSlot: (s: Slot) => Appointment | undefined;
  patientNames: ReadonlyMap<string, string>;
  onPick?: (slot: Slot) => void;
}) {
  const { t } = useTranslation();
  return (
    <Fragment>
      <div className="t">{props.time}</div>
      {props.days.map((d) => {
        const s = props.byKey.get(`${d.format('YYYY-MM-DD')} ${props.time}`);
        const appt = s ? props.appointmentForSlot(s) : undefined;
        const patName = appt ? resolveParticipantName(appt, 'Patient', props.patientNames) : undefined;
        const patLabel = patName ? ` · ${patName}` : '';
        const subText = s?.status === 'busy' ? patName : s?.status === 'busy-unavailable' ? s.comment : undefined;

        const chipContent = (
          <span
            className={`shp-chip shp-chip--${s ? (COLOR[s.status] ?? 'muted') : 'muted'}`}
            style={{ width: '100%', justifyContent: 'center' }}
          >
            {s ? t(`status.${s.status}`) : ''}
          </span>
        );

        return (
          <div key={d.format()} className="c">
            {s && (
              <>
                <Tooltip label={`${formatTime(s.start)}–${formatTime(s.end)} · ${t(`status.${s.status}`)}${patLabel}`}>
                  {props.onPick ? (
                    <UnstyledButton
                      w="100%"
                      aria-label={t('schedule.openSlot', {
                        // The visible chip text starts the name (WCAG 2.5.3, Label in Name).
                        status: t(`status.${s.status}`),
                        time: formatTime(s.start),
                        date: d.format('DD/MM/YYYY'),
                      })}
                      onClick={() => props.onPick?.(s)}
                    >
                      {chipContent}
                    </UnstyledButton>
                  ) : (
                    chipContent
                  )}
                </Tooltip>
                {subText && (
                  <Text
                    size="10px"
                    fw={600}
                    c="dimmed"
                    ta="center"
                    mt={2}
                    style={{
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      lineHeight: 1.2,
                    }}
                  >
                    {subText}
                  </Text>
                )}
              </>
            )}
          </div>
        );
      })}
    </Fragment>
  );
}
