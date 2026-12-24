package org.shp.authz;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Accounts that hold a clinical-data role AND admin or dpo. The generated grid covers every
 * (resource, action) of the matrix with every combination of {@code patient}, {@code doctor} or
 * {@code nurse} with a non-empty subset of {@code admin}/{@code dpo}, with every predicate of the
 * pair holding.
 */
class CombinedRoleAuthzTest {
  static final AuthzMatrix MATRIX = MatrixDrivenTest.MATRIX;
  static final AuthorizationEngine ENGINE = MatrixDrivenTest.ENGINE;
  static final String CLINICAL_ROLE_BARRED = "clinical-role-barred";
  static final Set<String> STAFF = Set.of("admin", "dpo");

  /** patient, doctor or nurse, each with admin, with dpo, or with both. */
  static List<Set<String>> combinations() {
    List<Set<String>> out = new ArrayList<>();
    for (String base : List.of("patient", "doctor", "nurse")) {
      for (Set<String> staff : List.of(Set.of("admin"), Set.of("dpo"), Set.of("admin", "dpo"))) {
        Set<String> roles = new TreeSet<>(staff);
        roles.add(base);
        out.add(Set.copyOf(roles));
      }
    }
    return out;
  }

  static Stream<Arguments> clinicalCells() {
    return cells(true);
  }

  static Stream<Arguments> nonClinicalCells() {
    return cells(false);
  }

  static Stream<Arguments> cells(boolean clinical) {
    List<Arguments> out = new ArrayList<>();
    MATRIX
        .actionsByResource()
        .forEach((resource, actions) -> {
          if (MATRIX.clinicalByResource().get(resource) != clinical) {
            return;
          }
          for (String action : actions) {
            for (Set<String> roles : combinations()) {
              out.add(Arguments.of(resource, action, roles));
            }
          }
        });
    return out.stream();
  }

  /** Predicates the pair's rules use, sorted. */
  static Set<String> relevant(String resource, String action) {
    return MATRIX.rulesFor(resource, action).stream()
        .flatMap(r -> r.when().stream())
        .collect(java.util.stream.Collectors.toCollection(TreeSet::new));
  }

  /**
   * Every relevant predicate holds, except the two that cannot hold together with others: {@code
   * not-care} is the complement of {@code care}, and {@code unfinished-encounter} excludes {@code
   * encounter-finished}.
   */
  static Set<String> allTrue(String resource, String action) {
    Set<String> holding = new LinkedHashSet<>(relevant(resource, action));
    holding.remove(Predicates.NOT_CARE);
    holding.remove(Predicates.UNFINISHED_ENCOUNTER);
    return holding;
  }

  static ResourceContext context(String resource, String action, Set<String> holding) {
    Set<String> failing = new LinkedHashSet<>(relevant(resource, action));
    failing.removeAll(holding);
    return AuthzTestGenerator.context(
        new AuthzTestCase(resource, action, "patient", holding, failing, false, null),
        MatrixDrivenTest.NOW);
  }

  static Principal principal(Set<String> roles) {
    return new Principal("subject-1", roles, "me");
  }

  /** Rules of the matrix for the pair whose role is one of the caller's non-staff roles. */
  static boolean nonStaffRoleHasRule(Set<String> roles, String resource, String action) {
    return roles.stream()
        .filter(r -> !STAFF.contains(r))
        .anyMatch(r ->
            MATRIX.rulesFor(resource, action).stream().anyMatch(rule -> rule.role().equals(r)));
  }

  @ParameterizedTest(name = "{0}.{1} as {2} with every predicate true -> DENY")
  @MethodSource("clinicalCells")
  void clinicalResourceDeniesCombinedAdminOrDpoEvenWhenEveryPredicateHolds(
      String resource, String action, Set<String> roles) {
    var d =
        ENGINE.decide(
            principal(roles),
            resource,
            action,
            context(resource, action, allTrue(resource, action)));
    assertThat(d.allowed()).as("%s.%s as %s", resource, action, roles).isFalse();
    assertThat(d.denyReason())
        .as("%s.%s as %s", resource, action, roles)
        .isEqualTo(
            nonStaffRoleHasRule(roles, resource, action)
                ? CLINICAL_ROLE_BARRED
                : "role-not-allowed");
  }

  @ParameterizedTest(name = "{0}.{1} as {2} with no predicate true -> DENY")
  @MethodSource("clinicalCells")
  void clinicalResourceDeniesCombinedAdminOrDpoWithNoPredicateTrue(
      String resource, String action, Set<String> roles) {
    var d = ENGINE.decide(principal(roles), resource, action, context(resource, action, Set.of()));
    assertThat(d.allowed()).as("%s.%s as %s", resource, action, roles).isFalse();
  }

  /** Control: the same context allows the non-staff role alone, so the combination is the cause. */
  @ParameterizedTest(
      name = "{0}.{1} as {2} alone is allowed when all true -> the combination is denied")
  @MethodSource("clinicalCells")
  void sameContextAllowsTheNonStaffRoleAlone(String resource, String action, Set<String> roles) {
    Set<String> holding = allTrue(resource, action);
    var ctx = context(resource, action, holding);
    for (String role : roles) {
      if (STAFF.contains(role)) {
        continue;
      }
      var alone = ENGINE.decide(principal(Set.of(role)), resource, action, ctx);
      if (alone.allowed()) {
        assertThat(ENGINE.decide(principal(roles), resource, action, ctx).allowed())
            .as("%s.%s: %s alone allowed, combined %s", resource, action, role, roles)
            .isFalse();
      }
    }
  }

  @ParameterizedTest(name = "{0}.{1} as {2} keeps the union of its roles")
  @MethodSource("nonClinicalCells")
  void nonClinicalResourceKeepsTheUnionOfItsRoles(
      String resource, String action, Set<String> roles) {
    for (Set<String> holding : List.of(allTrue(resource, action), Set.<String>of())) {
      var ctx = context(resource, action, holding);
      boolean union =
          roles.stream()
              .anyMatch(r -> ENGINE.decide(principal(Set.of(r)), resource, action, ctx).allowed());
      assertThat(ENGINE.decide(principal(roles), resource, action, ctx).allowed())
          .as("%s.%s as %s with %s", resource, action, roles, holding)
          .isEqualTo(union);
    }
  }

  @Test
  void nurseWithAdminLosesAppointmentAccess() {
    var ctx = context("Appointment", "read", Set.of());
    assertThat(ENGINE.decide(principal(Set.of("nurse")), "Appointment", "read", ctx).allowed())
        .isTrue();
    var combined = ENGINE.decide(principal(Set.of("nurse", "admin")), "Appointment", "read", ctx);
    assertThat(combined.allowed()).isFalse();
    assertThat(combined.denyReason()).isEqualTo(CLINICAL_ROLE_BARRED);
    var booking = context("Appointment", "book", Set.of());
    assertThat(
            ENGINE
                .decide(principal(Set.of("nurse", "dpo")), "Appointment", "book", booking)
                .denyReason())
        .isEqualTo(CLINICAL_ROLE_BARRED);
  }

  @Test
  void doctorWithAdminLosesPatientRecordEvenWithCareAndBreakGlass() {
    var ctx = context("Patient", "read", Set.of(Predicates.CARE, Predicates.BREAK_GLASS));
    assertThat(ENGINE.decide(principal(Set.of("doctor")), "Patient", "read", ctx).allowed())
        .isTrue();
    var d = ENGINE.decide(principal(Set.of("doctor", "admin")), "Patient", "read", ctx);
    assertThat(d.allowed()).isFalse();
    assertThat(d.denyReason()).isEqualTo(CLINICAL_ROLE_BARRED);
  }

  @Test
  void singleAdminOrDpoKeepsItsReasonOnClinicalResources() {
    var ctx = context("Patient", "read", allTrue("Patient", "read"));
    assertThat(ENGINE.decide(principal(Set.of("admin")), "Patient", "read", ctx).denyReason())
        .isEqualTo("role-not-allowed");
    assertThat(ENGINE.decide(principal(Set.of("dpo")), "Patient", "read", ctx).denyReason())
        .isEqualTo("role-not-allowed");
    assertThat(
            ENGINE.decide(principal(Set.of("admin", "dpo")), "Patient", "read", ctx).denyReason())
        .isEqualTo("role-not-allowed");
  }

  @Test
  void dpoKeepsAuditReadBecauseAuditIsNotClinical() {
    var ctx = context("Audit", "read", allTrue("Audit", "read"));
    var d = ENGINE.decide(principal(Set.of("patient", "dpo")), "Audit", "read", ctx);
    assertThat(d.allowed()).isTrue();
    assertThat(d.ruleId()).isEqualTo("AUDIT-READ-DPO");
  }
}
