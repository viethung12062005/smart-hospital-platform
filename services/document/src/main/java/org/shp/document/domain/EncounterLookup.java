package org.shp.document.domain;

import java.util.UUID;

/** Verifies the encounter against the requested patient using the caller's permissions. */
public interface EncounterLookup {

  void requirePatient(UUID encounterId, UUID patientId, String callerToken);
}
