package org.shp.notification.infra;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.shp.notification.app.OtpChannel.OtpDeliveryException;

/**
 * One provider call with a deadline. Failures carry only a fixed code, never the provider's message
 * or cause, which could contain the destination or the code.
 */
final class BoundedDelivery {

  private final String channel;
  private final ExecutorService executor;
  private final Duration timeout;

  BoundedDelivery(String channel, ExecutorService executor, Duration timeout) {
    this.channel = channel;
    this.executor = Objects.requireNonNull(executor);
    this.timeout = Objects.requireNonNull(timeout);

    if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
      throw new IllegalArgumentException(channel + " timeout must be between zero and 30 seconds");
    }
  }

  /** Runs the call; the time spent waiting for a free thread counts against the deadline. */
  void run(Callable<Boolean> call) throws OtpDeliveryException {
    Future<Boolean> delivery;

    try {
      delivery = executor.submit(call);
    } catch (RejectedExecutionException e) {
      throw failure("unavailable");
    }

    try {
      if (!delivery.get(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
        throw failure("failed");
      }
    } catch (TimeoutException e) {
      delivery.cancel(true);
      throw failure("timeout");
    } catch (InterruptedException e) {
      delivery.cancel(true);
      Thread.currentThread().interrupt();
      throw failure("interrupted");
    } catch (ExecutionException e) {
      throw failure("failed");
    }
  }

  private OtpDeliveryException failure(String reason) {
    return new OtpDeliveryException(channel + "-delivery-" + reason);
  }
}
