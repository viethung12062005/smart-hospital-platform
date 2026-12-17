import dayjs from 'dayjs';
import timezone from 'dayjs/plugin/timezone';
import utc from 'dayjs/plugin/utc';

dayjs.extend(utc);
dayjs.extend(timezone);

/** Clinic times are shown in Vietnam time, whatever the browser's own zone is. */
export const VN_TIMEZONE = 'Asia/Ho_Chi_Minh';

export function vnTime(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('HH:mm') : '';
}

export function vnDateTime(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('HH:mm · DD/MM/YYYY') : '';
}

export function vnDate(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('DD/MM/YYYY') : '';
}

/** Today's Vietnam calendar day as a local midnight `Dayjs`, suitable for date pickers. */
export function vnToday(): dayjs.Dayjs {
  return dayjs(dayjs().tz(VN_TIMEZONE).format('YYYY-MM-DD'));
}

/** `YYYY-MM-DD` of the instant as seen in Vietnam. */
export function vnDay(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('YYYY-MM-DD') : '';
}

/** First instant of a `YYYY-MM-DD` day in Vietnam, for an inclusive range filter. */
export function vnDayStart(day: string): string {
  return dayjs.tz(day, VN_TIMEZONE).toISOString();
}

/** Last millisecond of a `YYYY-MM-DD` day in Vietnam, for an inclusive range filter. */
export function vnDayEnd(day: string): string {
  return dayjs.tz(day, VN_TIMEZONE).add(1, 'day').subtract(1, 'millisecond').toISOString();
}

/** Long label of a `YYYY-MM-DD` day, for a group heading. */
export function vnDayLabel(day: string): string {
  return dayjs(day).format('dddd, DD/MM/YYYY');
}
