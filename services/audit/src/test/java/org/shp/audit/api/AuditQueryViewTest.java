package org.shp.audit.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzMatrix;
import org.shp.authz.Principal;

/**
 * The audit search view comes from the {@code Audit/read} rules of {@code
 * contracts/authz/matrix.yaml} (AUDIT-READ-DPO, AUDIT-READ-ADM with {@code hide: [reason]}), not
 * from role names. Fake data only.
 */
class AuditQueryViewTest {

  final AuthorizationEngine engine =
      new AuthorizationEngine(
          AuthzMatrix.loadEmbedded(),
          Clock.fixed(Instant.parse("2026-12-03T02:00:00Z"), ZoneOffset.UTC));

  AuditQueryController.View view(String... roles) {
    return AuditQueryController.View.of(engine, new Principal("s", Set.of(roles), null));
  }

  @Test
  void theUnrestrictedRuleShowsTheReason() {
    assertThat(view("dpo")).isEqualTo(new AuditQueryController.View(false));
  }

  @Test
  void aRuleThatHidesTheReasonRedactsIt() {
    assertThat(view("admin")).isEqualTo(new AuditQueryController.View(true));
  }

  @Test
  void aMixedRoleAccountGetsTheMostRestrictiveView() {
    assertThat(view("admin", "dpo")).isEqualTo(new AuditQueryController.View(true));
  }

  @Test
  void rolesWithoutAnAuditReadRuleDoNotWidenTheView() {
    assertThat(view("nurse")).isEqualTo(new AuditQueryController.View(true));
    assertThat(view("nurse", "dpo")).isEqualTo(new AuditQueryController.View(false));
    assertThat(view("nurse", "admin")).isEqualTo(new AuditQueryController.View(true));
  }
}
