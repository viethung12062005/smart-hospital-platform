package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class SendRateLimiterTest {

  @Test
  void unlimitedAcquiresImmediately() {
    SendRateLimiter limiter = SendRateLimiter.unlimited();
    long startNanos = System.nanoTime();
    for (int i = 0; i < 100; i++) {
      assertThat(limiter.acquire()).isTrue();
    }
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    assertThat(elapsedMs).isLessThan(200L);
  }

  @Test
  void throttlesBurstAccordingToConfiguredRate() {
    // 10 permits/sec -> 100ms spacing; 5 permits require 4 intervals (~400ms).
    SendRateLimiter limiter = new SendRateLimiter(10.0);
    long startNanos = System.nanoTime();
    for (int i = 0; i < 5; i++) {
      assertThat(limiter.acquire()).isTrue();
    }
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    assertThat(elapsedMs).isGreaterThanOrEqualTo(320L);
  }

  @Test
  void returnsFalseWhenInterruptedWhileWaitingForPermit() throws Exception {
    // 0.5 permits/sec -> 2000ms spacing between first and second permit.
    SendRateLimiter limiter = new SendRateLimiter(0.5);
    assertThat(limiter.acquire()).isTrue();

    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicBoolean result = new AtomicBoolean(true);
    AtomicBoolean interruptFlagPreserved = new AtomicBoolean(false);

    Thread waiter =
        new Thread(() -> {
          started.countDown();
          result.set(limiter.acquire());
          interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
          finished.countDown();
        });
    waiter.start();
    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
    Thread.sleep(30);
    waiter.interrupt();

    assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
    assertThat(result.get()).isFalse();
    assertThat(interruptFlagPreserved.get()).isTrue();
  }
}
