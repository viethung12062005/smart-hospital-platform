package org.shp.notification.infra;

import java.util.Objects;
import org.shp.notification.app.OtpChannel;

/** OTP delivery through a configurable SMS provider transport. */
public final class SmsOtpChannel implements OtpChannel {

  @FunctionalInterface
  public interface Transport {
    boolean deliver(String destination, String code, String purpose, String locale)
        throws OtpDeliveryException;
  }

  private final Transport transport;

  public SmsOtpChannel(Transport transport) {
    this.transport = Objects.requireNonNull(transport);
  }

  @Override
  public String name() {
    return "sms";
  }

  @Override
  public boolean handles(String destinationKind) {
    return "phone".equals(destinationKind);
  }

  @Override
  public void send(String destination, String code, String purpose, String locale)
      throws OtpDeliveryException {

    boolean delivered;

    try {
      delivered = transport.deliver(destination, code, purpose, locale);
    } catch (OtpDeliveryException | RuntimeException e) {
      throw new OtpDeliveryException("sms-delivery-failed");
    }

    if (!delivered) {
      throw new OtpDeliveryException("sms-delivery-failed");
    }
  }
}
