package org.shp.notification.app;

import java.util.function.Supplier;

/**
 * Abstraction for an outbound notification channel.
 *
 * <p>Implementations may connect to push, SMS or email providers.
 */
public interface NotificationChannel {

  /** Returns the channel identifier: push, sms or email. */
  String channelName();

  /** True for fake adapters that do not contact a real provider. */
  default boolean simulated() {
    return false;
  }

  /** Sends a notification and returns the provider result. */
  NotificationResult send(NotificationMessage message);

  /**
   * Does the part of a send that cannot reach the provider, such as obtaining credentials or
   * building the request. The reminder worker marks the send as in progress only afterwards, so an
   * interruption here never counts as a possibly accepted send. The default has no such part.
   */
  default Preparation prepare(NotificationMessage message) {
    return Preparation.ready(() -> send(message));
  }

  /**
   * A prepared send: either {@code failure}, when preparation failed and nothing may be sent, or
   * the {@code transmission} that calls the provider.
   */
  record Preparation(NotificationResult failure, Supplier<NotificationResult> transmission) {

    public Preparation {
      if ((failure == null) == (transmission == null)) {
        throw new IllegalArgumentException("A preparation either failed or can be transmitted");
      }
      if (failure != null && (failure.successful() || failure.outcomeUnknown())) {
        throw new IllegalArgumentException("A preparation failure must be definite");
      }
    }

    public static Preparation ready(Supplier<NotificationResult> transmission) {
      return new Preparation(null, transmission);
    }

    public static Preparation failed(String errorCode) {
      return new Preparation(NotificationResult.definiteFailure(errorCode), null);
    }

    /** Runs the whole remaining send. */
    public NotificationResult complete() {
      return failure != null ? failure : transmission.get();
    }
  }
}
