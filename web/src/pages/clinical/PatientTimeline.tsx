import { Alert, Button, Chip, Group, Stack, Text } from '@mantine/core';
import { DatePickerInput, type DatesRangeValue } from '@mantine/dates';
import type { Encounter } from '@medplum/fhirtypes';
import {
  IconActivity,
  IconAlertTriangle,
  IconClipboardList,
  IconFileText,
  IconStethoscope,
  IconVirus,
} from '@tabler/icons-react';
import { useInfiniteQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { getTimeline, TIMELINE_TYPES, type TimelineItem, type TimelineType } from '@/api/clinical';
import { vnDay, vnDayEnd, vnDayLabel, vnDayStart, vnTime } from '@/api/vnTime';
import { Card, EmptyState, Loading, ProblemAlert, StatusChip } from '@/components/ui';
import { timelineSummary, timelineTitle } from './timelineLabels';

const PAGE_SIZE = 20;

const ICONS: Readonly<Record<TimelineType, typeof IconActivity>> = {
  encounter: IconStethoscope,
  observation: IconActivity,
  condition: IconClipboardList,
  allergy: IconVirus,
  document: IconFileText,
};

/** Items (already newest first) by their day in Vietnam time. */
function groupByDay(items: readonly TimelineItem[]): [string, TimelineItem[]][] {
  const groups = new Map<string, TimelineItem[]>();
  for (const i of items) {
    const day = vnDay(i.time);
    groups.set(day, [...(groups.get(day) ?? []), i]);
  }
  return [...groups.entries()];
}

/**
 * The patient timeline (WEB-21; US-032, C19): visits, measurements, diagnoses, allergies and documents, newest first,
 * filtered by type and by day, loaded page by page. When the document service did not answer, the server sends the rest
 * with `partial: ["document"]`: a warning then says that documents are missing, so the list is never read as complete.
 *
 * `encounters` (the same patient's, already loaded by the page) adds what C19 does not return: the visit's status and
 * the doctor's name.
 */
export function PatientTimeline(props: { readonly patientId: string; readonly encounters: readonly Encounter[] }) {
  const { t } = useTranslation();
  const [picked, setPicked] = useState<string[]>([]);
  const [range, setRange] = useState<DatesRangeValue>([null, null]);
  // none picked means every type; the fixed order keeps one cache entry per selection
  const types = TIMELINE_TYPES.filter((type) => picked.includes(type));
  const fromDay = range[0] ? dayjs(range[0]).format('YYYY-MM-DD') : undefined;
  // a single picked day means that day only
  const toDay = range[1] ? dayjs(range[1]).format('YYYY-MM-DD') : fromDay;

  const timeline = useInfiniteQuery({
    queryKey: ['timeline', props.patientId, types, fromDay, toDay],
    queryFn: ({ pageParam }) =>
      getTimeline(props.patientId, {
        types,
        from: fromDay && vnDayStart(fromDay),
        to: toDay && vnDayEnd(toDay),
        limit: PAGE_SIZE,
        cursor: pageParam,
      }),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: (last) => last.nextCursor,
  });

  const pages = timeline.data?.pages ?? [];
  const items = pages.flatMap((p) => p.items);
  // reported per page: one failed page is enough for documents to be missing from the list
  const documentsMissing = pages.some((p) => p.partial?.includes('document'));
  const filtered = picked.length > 0 || fromDay !== undefined;

  return (
    <Card title={t('timeline.title')}>
      <Stack gap="md">
        <Group align="flex-end" gap="md">
          <Chip.Group multiple value={picked} onChange={setPicked}>
            <Group gap={6} role="group" aria-label={t('timeline.types')}>
              {TIMELINE_TYPES.map((type) => (
                <Chip key={type} value={type} size="xs">
                  {t(`timeline.type.${type}`)}
                </Chip>
              ))}
            </Group>
          </Chip.Group>
          <DatePickerInput
            type="range"
            label={t('timeline.dates')}
            placeholder={t('timeline.datesAny')}
            value={range}
            onChange={setRange}
            allowSingleDateInRange
            valueFormat="DD/MM/YYYY"
            size="xs"
            miw={220}
            // the default placeholder grey is below the WCAG AA contrast on white
            styles={{ placeholder: { color: 'var(--shp-muted)' } }}
          />
          {filtered && (
            <Button
              variant="subtle"
              size="xs"
              onClick={() => {
                setPicked([]);
                setRange([null, null]);
              }}
            >
              {t('timeline.clear')}
            </Button>
          )}
        </Group>

        {documentsMissing && (
          <Alert
            color="orange"
            icon={<IconAlertTriangle size={18} />}
            title={t('timeline.partialTitle')}
            // dark title: orange on the light orange background is below the WCAG AA contrast
            styles={{ title: { color: 'var(--mantine-color-text)' } }}
          >
            <Group justify="space-between" gap="sm">
              <Text size="sm">{t('timeline.partialHint')}</Text>
              <Button
                variant="default"
                size="xs"
                loading={timeline.isRefetching}
                onClick={() => void timeline.refetch()}
              >
                {t('common.retry')}
              </Button>
            </Group>
          </Alert>
        )}
        <ProblemAlert error={timeline.error} />

        {timeline.isLoading ? (
          <Loading />
        ) : (
          items.length === 0 &&
          // "nothing here" would be a false statement when the read failed or documents could not be read
          !timeline.error &&
          !documentsMissing && <EmptyState title={t(filtered ? 'timeline.noMatch' : 'common.noData')} />
        )}

        {groupByDay(items).map(([day, dayItems]) => (
          <div key={day}>
            <Text fw={600} size="sm" mb={8}>
              {vnDayLabel(day)}
            </Text>
            <ol className="shp-timeline" aria-label={vnDayLabel(day)}>
              {dayItems.map((i) => (
                <TimelineRow
                  key={i.ref}
                  item={i}
                  encounter={i.type === 'encounter' ? props.encounters.find((e) => e.id === i.id) : undefined}
                />
              ))}
            </ol>
          </div>
        ))}

        {timeline.hasNextPage && (
          <Group>
            <Button
              variant="default"
              loading={timeline.isFetchingNextPage}
              onClick={() => void timeline.fetchNextPage()}
            >
              {t('timeline.loadMore')}
            </Button>
          </Group>
        )}
      </Stack>
    </Card>
  );
}

function TimelineRow(props: { readonly item: TimelineItem; readonly encounter: Encounter | undefined }) {
  const { t } = useTranslation();
  const { item, encounter } = props;
  const Icon = ICONS[item.type];
  const title = timelineTitle(item, t);
  const details = [
    vnTime(item.time),
    // a title that is the type's own name does not need it twice
    item.type === 'encounter' ? undefined : t(`timeline.type.${item.type}`),
    timelineSummary(item, t),
    item.practitioner?.display ?? encounter?.participant?.[0]?.individual?.display,
  ].filter(Boolean);
  return (
    <li>
      <span className="v" aria-hidden>
        <Icon size={13} />
      </span>
      <div>
        <div className="tt">
          {item.type === 'encounter' ? <Link to={`/encounters/${item.id}`}>{title}</Link> : title}{' '}
          {encounter && <StatusChip status={encounter.status} />}
        </div>
        <div className="td">{details.join(' · ')}</div>
      </div>
    </li>
  );
}
