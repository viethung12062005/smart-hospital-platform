import type { Role } from './roles';
import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MOCK_USERS } from './session';
import { PATIENT_IDLE_MS, STAFF_IDLE_MS, idleLimitMs, useIdleSignOut } from './useIdleSignOut';

describe('useIdleSignOut (NFR-SEC14)', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('uses 15 minutes for staff and 30 for patients', () => {
    expect(idleLimitMs(MOCK_USERS.doctor)).toBe(STAFF_IDLE_MS);
    expect(idleLimitMs(MOCK_USERS.dpo)).toBe(STAFF_IDLE_MS);
    expect(idleLimitMs(MOCK_USERS.patient)).toBe(PATIENT_IDLE_MS);
  });

  it('gives the staff limit to mixed and empty roles', () => {
    expect(idleLimitMs({ ...MOCK_USERS.patient, roles: ['patient', 'doctor'] })).toBe(STAFF_IDLE_MS);
    expect(idleLimitMs({ ...MOCK_USERS.patient, roles: [] })).toBe(STAFF_IDLE_MS);
  });

  it('limits staff to 15 minutes and patients to 30 minutes (NFR-SEC14)', () => {
    expect(STAFF_IDLE_MS).toBe(15 * 60 * 1000);
    expect(PATIENT_IDLE_MS).toBe(30 * 60 * 1000);
  });

  it('gives an unknown role the staff limit', () => {
    expect(idleLimitMs({ ...MOCK_USERS.patient, roles: ['unknown' as Role] })).toBe(STAFF_IDLE_MS);
    expect(idleLimitMs({ ...MOCK_USERS.patient, roles: ['patient', 'unknown' as Role] })).toBe(STAFF_IDLE_MS);
  });

  it.each([
    ['staff', MOCK_USERS.doctor, STAFF_IDLE_MS],
    ['patient', MOCK_USERS.patient, PATIENT_IDLE_MS],
  ] as const)('%s: not signed out at limit - 1 ms, signed out at the limit', (_n, user, limit) => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(user, onIdle));
    act(() => void vi.advanceTimersByTime(limit - 1));
    expect(onIdle).not.toHaveBeenCalled();
    act(() => void vi.advanceTimersByTime(1));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('signs out on wake when the wall-clock limit passed while timers were suspended', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    vi.setSystemTime(Date.now() + STAFF_IDLE_MS + 1000); // laptop sleep: clock jumps, no timer ran
    act(() => void document.dispatchEvent(new Event('visibilitychange')));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('signs out on focus when the limit passed', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    vi.setSystemTime(Date.now() + STAFF_IDLE_MS);
    act(() => void window.dispatchEvent(new Event('focus')));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('activity after the limit signs out instead of extending the session', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    vi.setSystemTime(Date.now() + STAFF_IDLE_MS + 1);
    act(() => void window.dispatchEvent(new Event('pointerdown')));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('signs out once only, and activity after firing does not re-arm', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS));
    act(() => void window.dispatchEvent(new Event('keydown')));
    act(() => void document.dispatchEvent(new Event('visibilitychange')));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS * 3));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('cleans up on unmount', () => {
    const onIdle = vi.fn();
    const { unmount } = renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    unmount();
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS * 2));
    act(() => void window.dispatchEvent(new Event('focus')));
    expect(onIdle).not.toHaveBeenCalled();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('signs staff out after 15 minutes idle', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.doctor, onIdle));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS - 1));
    expect(onIdle).not.toHaveBeenCalled();
    act(() => void vi.advanceTimersByTime(1));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('activity resets the timer', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.nurse, onIdle));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS - 1000));
    act(() => void window.dispatchEvent(new Event('keydown')));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS - 1000));
    expect(onIdle).not.toHaveBeenCalled();
    act(() => void vi.advanceTimersByTime(1000));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('keeps patients signed in past 15 minutes and signs them out at 30', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(MOCK_USERS.patient, onIdle));
    act(() => void vi.advanceTimersByTime(STAFF_IDLE_MS + 1000));
    expect(onIdle).not.toHaveBeenCalled();
    act(() => void vi.advanceTimersByTime(PATIENT_IDLE_MS - STAFF_IDLE_MS));
    expect(onIdle).toHaveBeenCalledTimes(1);
  });

  it('does nothing without a user', () => {
    const onIdle = vi.fn();
    renderHook(() => useIdleSignOut(undefined, onIdle));
    act(() => void vi.advanceTimersByTime(PATIENT_IDLE_MS * 2));
    expect(onIdle).not.toHaveBeenCalled();
  });
});
