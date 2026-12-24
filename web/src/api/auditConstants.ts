export const AUDIT_ACTIONS = [
  'read',
  'search',
  'create',
  'update',
  'delete',
  'reschedule',
  'download-url',
  'ai-query',
  'ai-summary',
  'audit-query',
  'break-glass-start',
  'export',
  'login',
] as const;

export const AUDIT_OUTCOMES = ['success', 'denied', 'error'] as const;

export const AUDIT_PURPOSES = ['TREAT', 'ETREAT', 'HOPERAT', 'PATRQT'] as const;

export type AuditAction = (typeof AUDIT_ACTIONS)[number];
export type AuditOutcome = (typeof AUDIT_OUTCOMES)[number];
export type AuditPurpose = (typeof AUDIT_PURPOSES)[number];
