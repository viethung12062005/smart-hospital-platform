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
