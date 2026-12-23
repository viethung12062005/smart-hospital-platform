package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzMatrix;
import org.shp.authz.AuthzTestCase;
import org.shp.authz.AuthzTestGenerator;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.web.authz.RequireShpAuthz;

/**
 * DOC-12: every {@code Document} cell of {@code contracts/authz/matrix.yaml} is decided as the
 * matrix says, the clinical-data rule (admin, dpo, ai and unknown roles never reach a document)
 * holds, and every {@link RequireShpAuthz} in this service names a resource and action of the
 * matrix.
 */
class DocumentAuthzMatrixTest {
  static final AuthzMatrix MATRIX = AuthzMatrix.loadEmbedded();
  static final Instant NOW = Instant.parse("2026-12-01T08:00:00Z");
  static final AuthorizationEngine ENGINE =
      new AuthorizationEngine(MATRIX, Clock.fixed(NOW, ZoneOffset.UTC));
  static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
  static final String OTHER_PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
  static final String PRACTITIONER = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e11";
  static final List<Class<?>> CONTROLLERS =
      List.of(
          DocumentUploadController.class,
          DocumentReadController.class,
          DocumentActionController.class,
          InternalDocumentController.class);

  static Stream<AuthzTestCase> generated() {
    return AuthzTestGenerator.embedded().generateFor("Document").stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("generated")
  void everyGeneratedDocumentCellIsDecidedAsTheMatrixSays(AuthzTestCase c) {
    var decision =
        ENGINE.decide(
            AuthzTestGenerator.principal(c),
            c.resource(),
            c.action(),
            AuthzTestGenerator.context(c, NOW));
    assertThat(decision.allowed()).as(c.description()).isEqualTo(c.allowed());
    if (c.allowed()) {
      assertThat(decision.ruleId()).isEqualTo(c.ruleId());
    }
  }

  /** Document is clinical data: an account holding admin or dpo is refused on every cell. */
  @ParameterizedTest(name = "{0} with admin/dpo added")
  @MethodSource("generated")
  void combinedAdminOrDpoIsRefusedOnEveryDocumentCell(AuthzTestCase c) {
    for (var staff : AuthzTestGenerator.staffCombinations()) {
      var decision =
          ENGINE.decide(
              AuthzTestGenerator.principal(c, staff),
              c.resource(),
              c.action(),
              AuthzTestGenerator.context(c, NOW));
      assertThat(decision.allowed()).as("%s with %s", c.description(), staff).isFalse();
    }
  }

  @Test
  void theMatrixDeclaresExactlyTheDocumentActionsThisServiceUses() {
    assertThat(MATRIX.actionsByResource().get("Document"))
        .containsExactlyInAnyOrder("upload", "download", "release");
    assertThat(MATRIX.clinicalByResource().get("Document")).isTrue();
    assertThat(generated()).isNotEmpty();
  }

  private static ResourceContext.Builder doc(String patient) {
    return ResourceContext.builder().patientId(patient);
  }

  private static Principal role(String role, String fhirUser) {
    return new Principal("sub-" + role, Set.of(role), fhirUser);
  }

  static Stream<Arguments> scenarios() {
    List<Arguments> rows = new ArrayList<>();
    // patient: own released only, never upload or release
    rows.add(
        row(
            "patient own released",
            "patient",
            PATIENT,
            "download",
            true,
            doc(PATIENT).releasedToPatient(true)));
    rows.add(
        row(
            "patient own unreleased",
            "patient",
            PATIENT,
            "download",
            false,
            doc(PATIENT).releasedToPatient(false)));
    rows.add(
        row(
            "patient foreign released",
            "patient",
            PATIENT,
            "download",
            false,
            doc(OTHER_PATIENT).releasedToPatient(true)));
    rows.add(
        row(
            "relative with records, released",
            "patient",
            PATIENT,
            "download",
            true,
            doc(OTHER_PATIENT).releasedToPatient(true).linkedProfile(true).linkedRecords(true)));
    rows.add(
        row(
            "relative with records, unreleased",
            "patient",
            PATIENT,
            "download",
            false,
            doc(OTHER_PATIENT).releasedToPatient(false).linkedProfile(true).linkedRecords(true)));
    rows.add(
        row(
            "relative with booking scope only",
            "patient",
            PATIENT,
            "download",
            false,
            doc(OTHER_PATIENT).releasedToPatient(true).linkedProfile(true).linkedRecords(false)));
    rows.add(row("patient upload", "patient", PATIENT, "upload", false, doc(PATIENT)));
    rows.add(
        row(
            "patient release",
            "patient",
            PATIENT,
            "release",
            false,
            doc(PATIENT).releasedToPatient(false)));
    // doctor: care, break-glass, no care
    for (String action : List.of("upload", "download", "release")) {
      rows.add(
          row(
              "doctor care " + action,
              "doctor",
              PRACTITIONER,
              action,
              true,
              doc(PATIENT).hasCareRelationship(true)));
      rows.add(
          row("doctor no care " + action, "doctor", PRACTITIONER, action, false, doc(PATIENT)));
    }
    rows.add(
        row(
            "doctor break-glass download",
            "doctor",
            PRACTITIONER,
            "download",
            true,
            doc(PATIENT).hasActiveBreakGlass(true)));
    rows.add(
        row(
            "doctor break-glass upload",
            "doctor",
            PRACTITIONER,
            "upload",
            false,
            doc(PATIENT).hasActiveBreakGlass(true)));
    rows.add(
        row(
            "doctor break-glass release",
            "doctor",
            PRACTITIONER,
            "release",
            false,
            doc(PATIENT).hasActiveBreakGlass(true)));
    // nurse: upload and download without care, never release
    rows.add(row("nurse upload", "nurse", PRACTITIONER, "upload", true, doc(PATIENT)));
    rows.add(row("nurse download", "nurse", PRACTITIONER, "download", true, doc(PATIENT)));
    rows.add(
        row(
            "nurse release",
            "nurse",
            PRACTITIONER,
            "release",
            false,
            doc(PATIENT).hasCareRelationship(true)));
    // admin, dpo, receptionist, ai, anonymous: never on a clinical document
    for (String r : List.of("admin", "dpo", "receptionist", "ai", "anonymous")) {
      for (String action : List.of("upload", "download", "release")) {
        rows.add(
            row(
                r + " " + action,
                r,
                PRACTITIONER,
                action,
                false,
                doc(PATIENT)
                    .hasCareRelationship(true)
                    .hasActiveBreakGlass(true)
                    .releasedToPatient(true)));
      }
    }
    return rows.stream();
  }

  private static Arguments row(
      String name,
      String role,
      String fhirUser,
      String action,
      boolean allowed,
      ResourceContext.Builder ctx) {
    return Arguments.of(name, role, fhirUser, action, allowed, ctx.build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scenarios")
  void documentScenarios(
      String name,
      String role,
      String fhirUser,
      String action,
      boolean allowed,
      ResourceContext ctx) {
    var decision = ENGINE.decide(role(role, fhirUser), "Document", action, ctx);
    assertThat(decision.allowed()).as(name + " -> " + decision.denyReason()).isEqualTo(allowed);
  }

  @Test
  void everyGuardedEndpointNamesAResourceAndActionOfTheMatrix() {
    int guarded = 0;
    for (Class<?> controller : CONTROLLERS) {
      for (Method m : controller.getDeclaredMethods()) {
        RequireShpAuthz meta = m.getAnnotation(RequireShpAuthz.class);
        if (meta == null) {
          continue;
        }
        guarded++;
        assertThat(MATRIX.actionsByResource())
            .as(controller.getSimpleName() + "." + m.getName())
            .containsKey(meta.resource());
        assertThat(MATRIX.actionsByResource().get(meta.resource()))
            .as(controller.getSimpleName() + "." + m.getName())
            .contains(meta.action());
        assertThat(MATRIX.rulesFor(meta.resource(), meta.action())).isNotEmpty();
      }
    }
    assertThat(guarded).isPositive();
  }
}
