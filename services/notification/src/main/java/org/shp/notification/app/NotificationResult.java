package org.shp.notification.app;

/** Result returned by a notification channel after a send attempt. */
public record NotificationResult(
    boolean successful, String providerMessageId, String errorCode, boolean outcomeUnknown) {

  public NotificationResult(boolean successful, String providerMessageId, String errorCode) {
    this(successful, providerMessageId, errorCode, !successful);
  }

  public NotificationResult {
    if (successful && outcomeUnknown) {
      throw new IllegalArgumentException("A successful result cannot have an unknown outcome");
    }
    if (successful && errorCode != null) {
      throw new IllegalArgumentException("A successful result must not contain an error code");
    }

    if (!successful && (errorCode == null || errorCode.isBlank())) {
      throw new IllegalArgumentException("A failed result must contain an error code");
    }
  }

  public static NotificationResult success(String providerMessageId) {
    return new NotificationResult(true, providerMessageId, null, false);
  }

  public static NotificationResult failure(String errorCode) {
    return new NotificationResult(false, null, errorCode, true);
  }

  /** A provider explicitly rejected the message or no request was sent. */
  public static NotificationResult definiteFailure(String errorCode) {
    return new NotificationResult(false, null, errorCode, false);
  }
}
