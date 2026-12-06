package org.shp.notification.infra;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.shp.notification.app.OtpChannel;

/**
 * Fake OTP channel for development and tests. Never contacts an external provider or logs OTP data.
 */
public class FakeOtpChannel implements OtpChannel {

  private final String channelName;
  private final Set<String> destinationKinds;
  private final Map<String, String> lastCodes = new ConcurrentHashMap<>();

  private volatile boolean failing;

  public FakeOtpChannel() {
    this("fake", Set.of("phone", "email"));
  }

  public FakeOtpChannel(String channelName, Set<String> destinationKinds) {

    if (!Set.of("fake", "zalo", "sms", "email").contains(channelName)) {
      throw new IllegalArgumentException("Invalid OTP channel");
    }

    this.channelName = channelName;
    this.destinationKinds = Set.copyOf(destinationKinds);
  }

  @Override
  public boolean simulated() {
    return true;
  }

  @Override
  public String name() {
    return channelName;
  }

  @Override
  public boolean handles(String destinationKind) {
    return destinationKinds.contains(destinationKind);
  }

  @Override
  public void send(String destination, String code, String purpose, String locale)
      throws OtpDeliveryException {

    if (failing) {
      throw new OtpDeliveryException("fake-delivery-failed");
    }

    lastCodes.put(destination, code);
  }

  public String lastCode(String destination) {
    return lastCodes.get(destination);
  }

  public void setFailing(boolean failing) {
    this.failing = failing;
  }

  public void clear() {
    lastCodes.clear();
  }
}
