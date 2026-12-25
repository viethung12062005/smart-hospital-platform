import { describe, expect, it } from 'vitest';
import type { Role } from '@/auth/roles';
import {
  auditPermissions,
  auditRangeProblem,
  validAuditPatientId,
  validExportPurpose,
  validReviewNote,
} from './auditValidation';

describe('audit permissions (WEB-26)', () => {
  it('allows the DPO to query, export and review without redaction', () => {
    expect(auditPermissions(['dpo'])).toEqual({
      canAccess: true,
      canExport: true,
      canFilterPatient: true,
      canSeeReason: true,
      canReview: true,
    });
  });

  it('allows admin access without patient filters or reasons', () => {
    expect(auditPermissions(['admin'])).toEqual({
      canAccess: true,
      canExport: true,
      canFilterPatient: false,
      canSeeReason: false,
      canReview: false,
    });
  });

  it('keeps the restricted view for mixed admin and DPO roles', () => {
    expect(auditPermissions(['admin', 'dpo'])).toEqual(auditPermissions(['admin']));
  });

  it.each<Role>(['patient', 'doctor', 'nurse'])('denies audit access to %s', (role) => {
    expect(auditPermissions([role])).toEqual({
      canAccess: false,
      canExport: false,
      canFilterPatient: false,
      canSeeReason: false,
      canReview: false,
    });
  });
});

describe('audit validation', () => {
  const start = '2026-01-01T00:00:00Z';

  const afterDays = (days: number) => new Date(Date.parse(start) + days * 86_400_000).toISOString();

  it('requires both range endpoints', () => {
    expect(auditRangeProblem('', start, 90)).toBe('required');
    expect(auditRangeProblem(start, '', 90)).toBe('required');
  });

  it('rejects invalid and reversed ranges', () => {
    expect(auditRangeProblem('invalid', start, 90)).toBe('invalid');
    expect(auditRangeProblem(afterDays(1), start, 90)).toBe('reversed');
  });

  it('accepts the exact 90-day A1 boundary', () => {
    expect(auditRangeProblem(start, afterDays(90), 90)).toBeUndefined();
    expect(auditRangeProblem(start, afterDays(91), 90)).toBe('too-long');
  });

  it('accepts the exact 366-day A2 boundary', () => {
    expect(auditRangeProblem(start, afterDays(366), 366)).toBeUndefined();
    expect(auditRangeProblem(start, afterDays(367), 366)).toBe('too-long');
  });

  it('validates an optional patient UUID', () => {
    expect(validAuditPatientId('')).toBe(true);
    expect(validAuditPatientId('00000000-0000-4000-8000-000000000001')).toBe(true);
    expect(validAuditPatientId('invalid')).toBe(false);
  });

  it('requires an export purpose of 1 to 500 characters', () => {
    expect(validExportPurpose('   ')).toBe(false);
    expect(validExportPurpose('x'.repeat(500))).toBe(true);
    expect(validExportPurpose('x'.repeat(501))).toBe(false);
  });

  it('requires a review note of 1 to 1000 characters', () => {
    expect(validReviewNote('   ')).toBe(false);
    expect(validReviewNote('x'.repeat(1000))).toBe(true);
    expect(validReviewNote('x'.repeat(1001))).toBe(false);
  });
});
