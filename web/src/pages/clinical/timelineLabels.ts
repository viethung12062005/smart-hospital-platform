import type { TFunction } from 'i18next';
import type { TimelineItem } from '@/api/clinical';
import { specialtyName, translateKnownIcd10Title } from '@/api/terminology';
import { normalizeVitalUnit, translateObservationName } from './vitals';

const ENCOUNTER_STATUSES = ['arrived', 'in-progress', 'finished', 'cancelled'];
const CONDITION_STATUSES = ['active', 'resolved'];
const CRITICALITIES = ['low', 'high', 'unable-to-assess'];

/**
 * C19 returns data, not interface text: an encounter title is `Visit: <specialty code>`, and a resource whose code has
 * no display comes back as the bare code (a vital sign recorded on the encounter screen is `8310-5`). Both are turned
 * into words here; anything else is shown as the server sent it.
 */
export function timelineTitle(item: TimelineItem, t: TFunction): string {
  if (item.type === 'encounter') {
    const specialty = /^Visit: (.+)$/.exec(item.title ?? '')?.[1];
    return specialty ? `${t('timeline.visit')} · ${specialtyName(specialty)}` : t('timeline.visit');
  }
  if (item.type === 'observation') {
    const translated = translateObservationName(item.title, t);
    if (translated) return translated;
  }
  if (item.type === 'condition') {
    const translated = translateKnownIcd10Title(item.title);
    if (translated) return translated;
  }
  return item.title ?? t(`timeline.type.${item.type}`);
}

/** The summary line: codes (status, criticality, unit) in words, free text unchanged, undefined when there is none. */
export function timelineSummary(item: TimelineItem, t: TFunction): string | undefined {
  const s = item.summary;
  if (!s) return undefined;
  switch (item.type) {
    case 'encounter':
      // without a visit reason the server sends the status
      return ENCOUNTER_STATUSES.includes(s) ? t(`status.${s}`) : s;
    case 'condition':
      return CONDITION_STATUSES.includes(s) ? t(`timeline.condition.${s}`) : s;
    case 'allergy':
      return CRITICALITIES.includes(s) ? t(`clinical.crit.${s}`) : s;
    case 'observation': {
      const [, value, unit] = /^(\S+) (\S+)$/.exec(s) ?? [];
      if (value && unit) {
        const mapped = normalizeVitalUnit(unit, t);
        if (mapped !== unit) return `${value} ${mapped}`;
      }
      return s;
    }
    default:
      return s;
  }
}
