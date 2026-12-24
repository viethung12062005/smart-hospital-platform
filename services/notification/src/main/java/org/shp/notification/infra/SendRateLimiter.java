package org.shp.notification.infra;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.shp.notification.config.ReminderDispatchProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Lightweight, zero-dependency rate limiter for actual outbound provider transmissions so backlog
 * bursts do not overwhelm SMTP. A configured rate of {@code 0} disables throttling.
 */
@Component
public class SendRateLimiter {

  private final long intervalNanos;
  private long nextSlotNanos;

  @Autowired
  public SendRateLimiter(ReminderDispatchProperties properties) {
    this(properties == null ? 0.0 : properties.getMaxSendsPerSecond());
  }

  public SendRateLimiter(double maxPerSecond) {
    this.intervalNanos = maxPerSecond <= 0.0 ? 0L : Math.max(1L, Math.round(1e9 / maxPerSecond));
    this.nextSlotNanos = System.nanoTime();
  }

  public static SendRateLimiter unlimited() {
    return new SendRateLimiter(0.0);
  }

  /**
   * Acquires one send permit, sleeping briefly if needed to respect the configured send rate.
   * Returns false if the calling thread was interrupted while waiting.
   */
  public boolean acquire() {
    if (intervalNanos <= 0L) {
      return true;
    }
    long waitNanos;
    synchronized (this) {
      long now = System.nanoTime();
      if (nextSlotNanos <= now) {
        nextSlotNanos = now + intervalNanos;
        return true;
      }
      waitNanos = nextSlotNanos - now;
      nextSlotNanos += intervalNanos;
    }
    long deadline = System.nanoTime() + waitNanos;
    while (true) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0L) {
        return true;
      }
      LockSupport.parkNanos(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
      if (Thread.currentThread().isInterrupted()) {
        return false;
      }
    }
  }
}
