package org.shp.clinical.app;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Port for notifying affected accounts when a profile link is established or revoked (ADR-0018;
 * CLN-38). Implementations must never emit PII (phone, email, name, or national ID) to logs.
 */
public interface ProfileLinkNotifier {

  /** Notify the patient record owner that a proxy link has been established. */
  void notifyLinked(String ownerSubject, String patientId, String scope, String establishedBy);

  /** Notify the affected account that an active profile link has been revoked. */
  void notifyRevoked(String recipientSubject, String patientId, String revokedByRole);

  /**
   * Default structured-logging implementation used until notification-service delivery is wired.
   * Logs only non-PII identifiers and link metadata.
   */
  @Component
  class LoggingProfileLinkNotifier implements ProfileLinkNotifier {
    private static final Logger LOG = LoggerFactory.getLogger(LoggingProfileLinkNotifier.class);

    @Override
    public void notifyLinked(
        String ownerSubject, String patientId, String scope, String establishedBy) {
      LOG.info(
          "event=profile_link.linked ownerSubject={} patientId={} scope={} establishedBy={}",
          ownerSubject,
          patientId,
          scope,
          establishedBy);
    }

    @Override
    public void notifyRevoked(String recipientSubject, String patientId, String revokedByRole) {
      LOG.info(
          "event=profile_link.revoked recipientSubject={} patientId={} revokedByRole={}",
          recipientSubject,
          patientId,
          revokedByRole);
    }
  }
}
