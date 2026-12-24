package org.shp.authz;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * Allow/Deny decision based on {@link AuthzMatrix}. Deny by DEFAULT: allow only when a rule matches
 * the role and every predicate holds. Multiple matching rules: take the first in file order (the
 * regular rule comes before break-glass, so purpose is TREAT when both match).
 */
public final class AuthorizationEngine {
  static final Duration CANCEL_WINDOW = Duration.ofHours(2);

  /**
   * Deny reason when a caller holding admin or dpo is refused clinical data through another role.
   */
  static final String CLINICAL_ROLE_BARRED = "clinical-role-barred";

  private static final Set<String> ADMIN_OR_DPO = Set.of("admin", "dpo");

  private final AuthzMatrix matrix;
  private final Clock clock;

  public AuthorizationEngine(AuthzMatrix matrix, Clock clock) {
    this.matrix = Objects.requireNonNull(matrix);
    this.clock = Objects.requireNonNull(clock);
  }

  /**
   * Decide one request. On a clinical resource ({@code clinical: true}) a caller holding admin or
   * dpo gets nothing from its other roles: rules of those roles are not evaluated, and when one of
   * them would have matched the deny reason is {@code clinical-role-barred}. Rules that the matrix
   * gives to admin or dpo themselves still apply. Callers without admin or dpo, and non-clinical
   * resources, are evaluated exactly as before.
   */
  public AuthzDecision decide(
      Principal principal, String resource, String action, ResourceContext ctx) {
    Objects.requireNonNull(principal);
    Objects.requireNonNull(ctx);
    var rules = matrix.rulesFor(resource, action);
    if (rules.isEmpty()) {
      return AuthzDecision.deny("no-rule");
    }
    boolean barredCaller =
        matrix.clinicalByResource().getOrDefault(resource, false)
            && principal.roles().stream().anyMatch(ADMIN_OR_DPO::contains);
    String firstUnmet = null;
    boolean roleMatched = false;
    boolean barredRoleMatched = false;
    for (AuthzRule rule : rules) {
      if (!principal.roles().contains(rule.role())) {
        continue;
      }
      if (barredCaller && !ADMIN_OR_DPO.contains(rule.role())) {
        barredRoleMatched = true;
        continue;
      }
      roleMatched = true;
      String unmet =
          rule.when().stream().filter(p -> !holds(p, principal, ctx)).findFirst().orElse(null);
      if (unmet == null) {
        return AuthzDecision.allow(rule);
      }
      if (firstUnmet == null) {
        firstUnmet = unmet;
      }
    }
    if (barredRoleMatched) {
      return AuthzDecision.deny(CLINICAL_ROLE_BARRED);
    }
    if (!roleMatched) {
      return AuthzDecision.deny("role-not-allowed");
    }
    return AuthzDecision.deny(
        Predicates.CARE.equals(firstUnmet) ? "no-care-relationship" : "unmet-" + firstUnmet);
  }

  private boolean holds(String predicate, Principal p, ResourceContext c) {
    return switch (predicate) {
      case Predicates.OWN -> same(c.patientId(), p.fhirUserId());
      case Predicates.LINKED -> c.linkedProfile();
      case Predicates.LINKED_RECORDS -> c.linkedRecords();
      case Predicates.GUARDIAN -> c.guardianLink();
      case Predicates.SELF_PRACTITIONER -> same(c.practitionerId(), p.fhirUserId());
      case Predicates.CARE -> c.hasCareRelationship();
      case Predicates.BREAK_GLASS -> c.hasActiveBreakGlass();
      case Predicates.NOT_CARE -> !c.hasCareRelationship();
      case Predicates.RELEASED -> Boolean.TRUE.equals(c.releasedToPatient());
      case Predicates.ENCOUNTER_FINISHED -> Boolean.TRUE.equals(c.encounterFinished());
      case Predicates.UNFINISHED_ENCOUNTER -> Boolean.FALSE.equals(c.encounterFinished());
      case Predicates.BEFORE_2H ->
          c.appointmentStart() != null
              && Duration.between(clock.instant(), c.appointmentStart()).compareTo(CANCEL_WINDOW)
                  >= 0;
      default -> false; // unknown predicate: deny (the loader already rejected it)
    };
  }

  private static boolean same(String a, String b) {
    return a != null && a.equals(b);
  }
}
