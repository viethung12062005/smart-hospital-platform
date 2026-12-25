package org.shp.audit.infra;

import java.util.Optional;

/** Resolves clinical staff display name and department for {@code patient_access_log} (11 A7). */
public interface PractitionerDirectoryClient {

  record Summary(String displayName, String department) {}

  /**
   * Resolves a practitioner's display name and department from their FHIR id (not the {@code
   * Practitioner/} prefix). Returns empty when unknown or unavailable.
   */
  Optional<Summary> summary(String practitionerId);
}
