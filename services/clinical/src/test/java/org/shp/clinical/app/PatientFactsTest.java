package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzDecision;
import org.shp.authz.AuthzMatrix;
import org.shp.authz.Principal;
import org.shp.clinical.infra.PatientRepository;
import org.shp.data.mongo.MongoResourceStore;
import org.shp.events.audit.AuditSink;
import org.shp.web.errors.ShpException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Existence oracle on Patient read (15 §2, §6): an admin or dpo caller is refused on clinical data
 * whether or not the record exists, so both answers must be the same 403. Fake data only.
 */
class PatientFactsTest {
  static final String EXISTING = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
  static final String MISSING = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
  static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-24T02:00:00Z"), ZoneOffset.UTC);

  final PatientRepository patients = mock(PatientRepository.class);
  final MongoTemplate mongo = mock(MongoTemplate.class);
  final AuditSink audit = mock(AuditSink.class);
  final AuthorizationEngine engine = new AuthorizationEngine(AuthzMatrix.loadEmbedded(), CLOCK);

  PatientFacts facts() {
    return new PatientFacts(patients, mongo, audit, CLOCK, false);
  }

  AuthzDecision decide(Principal caller, String id) {
    var ctx = facts().resolve(new MockHttpServletRequest(), Map.of("id", id), caller);
    return engine.decide(caller, "Patient", "read", ctx);
  }

  void existing() {
    when(patients.find(EXISTING)).thenReturn(Optional.of(mock(MongoResourceStore.Entry.class)));
  }

  @Test
  void adminOrDpoGetTheSameRefusalForExistingAndMissingRecords() {
    existing();
    when(patients.find(MISSING)).thenReturn(Optional.empty());
    var callers =
        new Principal[] {
          new Principal("admin-sub", Set.of("admin"), null),
          new Principal("dpo-sub", Set.of("dpo"), null),
          new Principal("pat-admin", Set.of("patient", "admin"), EXISTING),
          new Principal("doc-admin", Set.of("doctor", "admin"), "d1"),
          new Principal("pat-dpo", Set.of("patient", "dpo"), "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e09")
        };
    for (Principal caller : callers) {
      AuthzDecision onExisting = decide(caller, EXISTING);
      AuthzDecision onMissing = decide(caller, MISSING);
      assertThat(onExisting.allowed()).as(caller.subject()).isFalse();
      assertThat(onMissing.allowed()).as(caller.subject()).isFalse();
      assertThat(onMissing.denyReason()).as(caller.subject()).isEqualTo(onExisting.denyReason());
    }
  }

  @Test
  void aPlainPatientStillGets404ForAMissingRecord() {
    when(patients.find(MISSING)).thenReturn(Optional.empty());
    var patient = new Principal("pat-sub", Set.of("patient"), EXISTING);
    assertThatThrownBy(() -> decide(patient, MISSING))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("not-found"));
  }
}
