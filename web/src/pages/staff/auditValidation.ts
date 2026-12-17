import type { Role } from '@/auth/roles';

export const AUDIT_QUERY_MAX_DAYS = 90;
export const AUDIT_EXPORT_MAX_DAYS = 366;
export const AUDIT_EXPORT_PURPOSE_MAX_LENGTH = 500;
export const AUDIT_REVIEW_NOTE_MAX_LENGTH = 1000;

const DAY_MS = 24 * 60 * 60 * 1000;

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** Restricted audit grants take precedence for mixed-role accounts. */
export function auditPermissions(roles: readonly Role[]) {
  const admin = roles.includes('admin');
  const dpo = roles.includes('dpo');
  const privilegedDpo = dpo && !admin;

  return {
    canAccess: admin || dpo,
    canExport: admin || dpo,
    canFilterPatient: privilegedDpo,
    canSeeReason: privilegedDpo,
    canReview: privilegedDpo,
  };
}

export type AuditRangeProblem = 'required' | 'invalid' | 'reversed' | 'too-long';

export function auditRangeProblem(from: string, to: string, maxDays: number): AuditRangeProblem | undefined {
  if (!from || !to) return 'required';

  const start = Date.parse(from);
  const end = Date.parse(to);

  if (!Number.isFinite(start) || !Number.isFinite(end)) {
    return 'invalid';
  }

  if (start > end) return 'reversed';

  if (end - start > maxDays * DAY_MS) return 'too-long';

  return undefined;
}

export function validAuditPatientId(value: string): boolean {
  return !value.trim() || UUID_PATTERN.test(value.trim());
}

export function validExportPurpose(value: string): boolean {
  const length = value.trim().length;
  return length >= 1 && length <= AUDIT_EXPORT_PURPOSE_MAX_LENGTH;
}

export function validReviewNote(value: string): boolean {
  const length = value.trim().length;
  return length >= 1 && length <= AUDIT_REVIEW_NOTE_MAX_LENGTH;
}
