import {
  ActionIcon,
  Badge,
  Box,
  Button,
  Group,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Text,
} from '@mantine/core';
import { DatePickerInput } from '@mantine/dates';
import type { Slot } from '@medplum/fhirtypes';
import { IconChevronLeft, IconChevronRight, IconClock, IconStethoscope } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { formatName } from '@/api/fhir';
import { searchDoctors, searchSlots } from '@/api/scheduling';
import { SPECIALTIES, specialtyName } from '@/api/terminology';
import { VN_TIMEZONE, vnDayLabel, vnTime } from '@/api/vnTime';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

/** For a patient the server only returns slots up to now + 30 days. */
const PATIENT_MAX_DAYS_AHEAD = 30;

type ShiftFilter = 'all' | 'morning' | 'afternoon' | 'evening';

/** Today's Vietnam calendar day as a local midnight `Date`, the form the date picker works with. */
function vnToday(): dayjs.Dayjs {
  return dayjs(dayjs().tz(VN_TIMEZONE).format('YYYY-MM-DD'));
}

function extractSlotPractitionerId(slot: Slot, selectedPractitioner: string | null): string | undefined {
  if (selectedPractitioner) return selectedPractitioner;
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

function slotShiftBand(slot: Slot): Exclude<ShiftFilter, 'all'> {
  if (!slot.start) return 'morning';
  const hour = dayjs(slot.start).tz(VN_TIMEZONE).hour();
  if (hour < 12) return 'morning';
  if (hour < 17) return 'afternoon';
  return 'evening';
}

interface DoctorSlotGroup {
  readonly key: string;
  readonly practitionerId?: string;
  readonly doctorName: string;
  readonly morning: readonly Slot[];
  readonly afternoon: readonly Slot[];
  readonly evening: readonly Slot[];
  readonly total: number;
}

/**
 * Single-day free slot search (S8): select specialty, pick 1 examination day (with a 7-day quick strip),
 * filter by doctor or shift, and browse all free slots of that day grouped cleanly by Doctor Card
 * without clicking "Xem thêm" repeatedly across days.
 */
export function SlotSearchPage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const isPatient = !!user?.roles.includes('patient');
  const today = vnToday();
  const maxPatientDay = today.add(PATIENT_MAX_DAYS_AHEAD, 'day');

  const [searchParams] = useSearchParams();
  const [specialty, setSpecialty] = useState<string | null>(() => searchParams.get('specialty'));
  const [practitioner, setPractitioner] = useState<string | null>(null);
  const [shift, setShift] = useState<ShiftFilter>('all');
  const [selectedDate, setSelectedDate] = useState<Date | null>(() => vnToday().add(1, 'day').toDate());

  const activeDay = selectedDate ? dayjs(selectedDate).startOf('day') : today.add(1, 'day');
  const dayIso = activeDay.format('YYYY-MM-DD');
  const nextDayIso = activeDay.add(1, 'day').format('YYYY-MM-DD');

  const canGoPrev = activeDay.isAfter(today, 'day');
  const canGoNext = !isPatient || activeDay.isBefore(maxPatientDay, 'day');

  // 7-day quick strip starting from today (or centered near activeDay while staying in valid window)
  const quickDays = useMemo(() => {
    const startOffset = Math.max(0, activeDay.diff(today, 'day') - 2);
    return Array.from({ length: 7 }, (_, idx) => today.add(startOffset + idx, 'day')).filter(
      (d) => !isPatient || !d.isAfter(maxPatientDay, 'day'),
    );
  }, [activeDay, today, isPatient, maxPatientDay]);

  const doctors = useQuery({
    queryKey: ['doctors', specialty],
    queryFn: () => searchDoctors(specialty ?? undefined),
    enabled: !!specialty,
  });
  const doctorOptions = useMemo(
    () => (doctors.data ?? []).map((d) => ({ value: d.practitioner.id!, label: formatName(d.practitioner.name) })),
    [doctors.data],
  );
  const doctorNameById = useMemo(() => {
    const map = new Map<string, string>();
    for (const d of doctors.data ?? []) {
      if (d.practitioner.id) map.set(d.practitioner.id, formatName(d.practitioner.name));
    }
    return map;
  }, [doctors.data]);

  const daySlotsQuery = useQuery({
    queryKey: ['slot-search-day', specialty, practitioner, dayIso],
    queryFn: () =>
      searchSlots({
        specialty: specialty ?? undefined,
        practitioner: practitioner ?? undefined,
        from: dayIso,
        to: nextDayIso,
        status: 'free',
      }),
    enabled: !!specialty && !!selectedDate,
  });

  const filteredSlots = useMemo(() => {
    const raw = (daySlotsQuery.data ?? []).filter(
      (s) => s.start && dayjs(s.start).tz(VN_TIMEZONE).format('YYYY-MM-DD') === dayIso,
    );
    if (shift === 'all') return raw;
    return raw.filter((s) => slotShiftBand(s) === shift);
  }, [daySlotsQuery.data, dayIso, shift]);

  const doctorGroups = useMemo<DoctorSlotGroup[]>(() => {
    const byDoc = new Map<string, { pid?: string; name: string; slots: Slot[] }>();
    for (const s of filteredSlots) {
      const pid = extractSlotPractitionerId(s, practitioner);
      const key = pid ?? s.schedule?.reference ?? 'unknown';
      const resolvedName =
        (pid ? doctorNameById.get(pid) : undefined) ??
        s.schedule?.display ??
        (specialty
          ? t('slotSearch.doctorOfSpecialty', { name: specialtyName(specialty) })
          : t('slotSearch.doctorGeneric'));
      const entry = byDoc.get(key) ?? { pid, name: resolvedName, slots: [] };
      entry.slots.push(s);
      byDoc.set(key, entry);
    }
    return [...byDoc.entries()]
      .map(([key, g]) => {
        const sorted = [...g.slots].sort((a, b) => (a.start ?? '').localeCompare(b.start ?? ''));
        const morning = sorted.filter((s) => slotShiftBand(s) === 'morning');
        const afternoon = sorted.filter((s) => slotShiftBand(s) === 'afternoon');
        const evening = sorted.filter((s) => slotShiftBand(s) === 'evening');
        return {
          key,
          practitionerId: g.pid,
          doctorName: g.name,
          morning,
          afternoon,
          evening,
          total: sorted.length,
        };
      })
      .sort((a, b) => a.doctorName.localeCompare(b.doctorName, 'vi'));
  }, [filteredSlots, practitioner, doctorNameById, specialty, t]);

  function renderTimeChips(group: DoctorSlotGroup, items: readonly Slot[], bandLabel: string) {
    if (items.length === 0 || !specialty) return null;
    return (
      <div>
        <Group gap={6} mb={6}>
          <IconClock size={13} color="var(--shp-teal-d)" />
          <Text size="xs" fw={700} style={{ color: 'var(--shp-teal-d)' }}>
            {bandLabel} ({items.length})
          </Text>
        </Group>
        <div
          role="list"
          aria-label={`${group.doctorName} - ${bandLabel}`}
          style={{ display: 'flex', flexWrap: 'wrap', gap: 7 }}
        >
          {items.map((s) => {
            const qs = new URLSearchParams({ specialty, date: dayIso });
            if (group.practitionerId) qs.set('practitioner', group.practitionerId);
            if (s.id) qs.set('slot', s.id);
            const staffQs = new URLSearchParams(qs);
            staffQs.set('book', '1');
            const target = isPatient ? `/book?${qs.toString()}` : `/queue?${staffQs.toString()}`;
            const startStr = vnTime(s.start);
            return (
              <Link
                key={s.id}
                to={target}
                role="listitem"
                className="shp-slot"
                style={{
                  textDecoration: 'none',
                  padding: '7px 13px',
                  borderRadius: 8,
                  fontWeight: 700,
                  fontSize: 13,
                  fontVariantNumeric: 'tabular-nums',
                }}
                title={`${startStr} · ${group.doctorName}`}
              >
                {startStr}
              </Link>
            );
          })}
        </div>
      </div>
    );
  }

  return (
    <div className="shp-page">
      <PageHeader title={t('slotSearch.title')} sub={t('slotSearch.pickHint')} />
      <Card>
        <Stack gap="sm">
          <SimpleGrid cols={{ base: 1, sm: 3 }}>
            <Select
              label={t('specialty.label')}
              placeholder={t('specialty.pick')}
              data={SPECIALTIES.map((s) => ({ value: s.code, label: s.display }))}
              value={specialty}
              onChange={(v) => {
                setSpecialty(v);
                setPractitioner(null);
              }}
              searchable
            />
            <Select
              label={t('book.doctor')}
              placeholder={
                doctorOptions.length > 0
                  ? t('slotSearch.allDoctors', { count: doctorOptions.length })
                  : t('slotSearch.doctorAny')
              }
              data={doctorOptions}
              value={practitioner}
              onChange={setPractitioner}
              disabled={!specialty}
              searchable
              clearable
            />
            <div>
              <Text size="sm" fw={500} mb={4}>
                {t('slotSearch.dateLabel')}
              </Text>
              <Group gap={6} wrap="nowrap">
                <ActionIcon
                  variant="default"
                  size="lg"
                  aria-label={t('slotSearch.prevDay')}
                  disabled={!canGoPrev}
                  onClick={() => canGoPrev && setSelectedDate(activeDay.subtract(1, 'day').toDate())}
                >
                  <IconChevronLeft size={16} />
                </ActionIcon>
                <DatePickerInput
                  style={{ flex: 1 }}
                  aria-label={t('slotSearch.dateAria', { date: activeDay.format('DD/MM/YYYY') })}
                  value={selectedDate}
                  onChange={setSelectedDate}
                  minDate={today.toDate()}
                  maxDate={isPatient ? maxPatientDay.toDate() : undefined}
                  valueFormat="DD/MM/YYYY"
                />
                <ActionIcon
                  variant="default"
                  size="lg"
                  aria-label={t('slotSearch.nextDay')}
                  disabled={!canGoNext}
                  onClick={() => canGoNext && setSelectedDate(activeDay.add(1, 'day').toDate())}
                >
                  <IconChevronRight size={16} />
                </ActionIcon>
              </Group>
            </div>
          </SimpleGrid>

          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap={6} wrap="wrap">
              {quickDays.map((d) => {
                const iso = d.format('YYYY-MM-DD');
                const selected = iso === dayIso;
                const isTodayChip = d.isSame(today, 'day');
                return (
                  <Button
                    key={iso}
                    size="compact-sm"
                    variant={selected ? 'filled' : 'light'}
                    onClick={() => setSelectedDate(d.toDate())}
                  >
                    {isTodayChip ? t('slotSearch.todayChip', { date: d.format('DD/MM') }) : d.format('ddd DD/MM')}
                  </Button>
                );
              })}
            </Group>
            <SegmentedControl
              size="xs"
              value={shift}
              onChange={(v) => setShift(v as ShiftFilter)}
              data={[
                { value: 'all', label: t('slotSearch.shiftAll') },
                { value: 'morning', label: t('slotSearch.shiftMorning') },
                { value: 'afternoon', label: t('slotSearch.shiftAfternoon') },
                { value: 'evening', label: t('slotSearch.shiftEvening') },
              ]}
            />
          </Group>
        </Stack>
      </Card>

      <Card
        title={specialty ? `${vnDayLabel(dayIso)} · ${specialtyName(specialty)}` : t('slotSearch.list')}
        actions={
          specialty && !daySlotsQuery.isLoading ? (
            <Group gap={6}>
              <Badge variant="light">{t('slotSearch.doctorsFree', { count: doctorGroups.length })}</Badge>
              <span className="shp-chip shp-chip--teal">
                {t('slotSearch.slotsCount', { count: filteredSlots.length })}
              </span>
            </Group>
          ) : undefined
        }
      >
        <Stack gap="md">
          <ProblemAlert error={daySlotsQuery.error} />
          {!specialty ? (
            <EmptyState title={t('slotSearch.pickSpecialty')} />
          ) : daySlotsQuery.isLoading ? (
            <Loading />
          ) : doctorGroups.length === 0 ? (
            <EmptyState title={t('slotSearch.noSlotsDay')} />
          ) : (
            <Stack gap="sm">
              {doctorGroups.map((group) => (
                <Box
                  key={group.key}
                  p="md"
                  style={{
                    backgroundColor: 'var(--shp-bg)',
                    border: '1px solid var(--shp-hair)',
                    borderRadius: 12,
                  }}
                >
                  <Group justify="space-between" align="center" mb="sm" wrap="wrap" gap="xs">
                    <Group gap="xs">
                      <IconStethoscope size={18} color="var(--shp-teal)" />
                      <div>
                        <Text fw={700} size="sm">
                          {group.doctorName}
                        </Text>
                        <Text size="xs" c="dimmed">
                          {t('slotSearch.specialistOf', { name: specialtyName(specialty) })}
                        </Text>
                      </div>
                    </Group>
                    <span className="shp-chip shp-chip--teal">{t('slotSearch.slotsFree', { count: group.total })}</span>
                  </Group>
                  <Stack gap="xs">
                    {renderTimeChips(group, group.morning, t('slotSearch.bandMorning'))}
                    {renderTimeChips(group, group.afternoon, t('slotSearch.bandAfternoon'))}
                    {renderTimeChips(group, group.evening, t('slotSearch.bandEvening'))}
                  </Stack>
                </Box>
              ))}
            </Stack>
          )}
        </Stack>
      </Card>
    </div>
  );
}
