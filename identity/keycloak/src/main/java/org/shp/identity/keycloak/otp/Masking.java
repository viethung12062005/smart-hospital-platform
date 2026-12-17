package org.shp.identity.keycloak.otp;

/** Masks phone numbers and email addresses before they reach a log line. */
public final class Masking {
  private Masking() {}

  public static String mask(String destination) {
    if (destination == null || destination.length() < 4) {
      return "***";
    }
    int at = destination.indexOf('@');
    return at > 0
        ? destination.charAt(0) + "***" + destination.substring(at)
        : "***" + destination.substring(destination.length() - 2);
  }
}
