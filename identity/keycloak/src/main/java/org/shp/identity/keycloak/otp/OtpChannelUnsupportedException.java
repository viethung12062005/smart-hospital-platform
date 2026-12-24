package org.shp.identity.keycloak.otp;

/** Thrown when the requested OTP channel (for example phone/SMS/Zalo) is not enabled. */
public class OtpChannelUnsupportedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public OtpChannelUnsupportedException(String message) {
    super(message);
  }
}
