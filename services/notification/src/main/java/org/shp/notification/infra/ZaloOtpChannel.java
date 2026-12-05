package org.shp.notification.infra;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import org.shp.notification.app.OtpChannel;

/** OTP delivery through a Zalo verification-message transport. */
public final class ZaloOtpChannel implements OtpChannel {

  @FunctionalInterface
  public interface Transport {
    boolean deliver(String destination, String code, String purpose, String locale)
        throws OtpDeliveryException;
  }

  private final Transport transport;
  private final BoundedDelivery bounded;

  public ZaloOtpChannel(Transport transport, ExecutorService executor, Duration timeout) {
    this.transport = Objects.requireNonNull(transport);
    this.bounded = new BoundedDelivery("zalo", executor, timeout);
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

    bounded.run(() -> transport.deliver(destination, code, purpose, locale));
  }
}
