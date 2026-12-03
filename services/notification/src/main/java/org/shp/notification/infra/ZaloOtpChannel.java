package org.shp.notification.infra;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.shp.notification.app.OtpChannel;

/** OTP delivery through a Zalo verification-message transport. */
public final class ZaloOtpChannel implements OtpChannel {

  @FunctionalInterface
  public interface Transport {
    boolean deliver(String destination, String code, String purpose, String locale)
        throws OtpDeliveryException;
  }

  private final Transport transport;
  private final ExecutorService executor;
  private final Duration timeout;

  public ZaloOtpChannel(Transport transport, ExecutorService executor, Duration timeout) {

    this.transport = Objects.requireNonNull(transport);
    this.executor = Objects.requireNonNull(executor);
    this.timeout = Objects.requireNonNull(timeout);

    if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
      throw new IllegalArgumentException("Zalo timeout must be between zero and 30 seconds");
    }
  }

  @Override
  public String name() {
    return "zalo";
  }

  @Override
  public boolean handles(String destinationKind) {
    return "phone".equals(destinationKind);
  }

  @Override
  public void send(String destination, String code, String purpose, String locale)
      throws OtpDeliveryException {

    try {
      var delivery = executor.submit(() -> transport.deliver(destination, code, purpose, locale));

      try {
        if (!delivery.get(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
          throw new OtpDeliveryException("zalo-delivery-failed");
        }
      } catch (TimeoutException e) {
        delivery.cancel(true);
        throw new OtpDeliveryException("zalo-delivery-timeout");
      } catch (InterruptedException e) {
        delivery.cancel(true);
        Thread.currentThread().interrupt();
        throw new OtpDeliveryException("zalo-delivery-interrupted");
      } catch (ExecutionException e) {
        throw new OtpDeliveryException("zalo-delivery-failed");
      }

    } catch (RejectedExecutionException e) {
      throw new OtpDeliveryException("zalo-delivery-unavailable");
    }
  }
}
