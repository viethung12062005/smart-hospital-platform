package org.shp.clinical.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.authz.Principal;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityResolver;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * CLN-33 (ADR-0018; AC-LK.4): clinical builds its own {@code Principal} from MongoDB instead of
 * calling C30, so its resolver must carry the account's {@code linkedProfiles} too; before, it
 * always returned none and no linked-profile rule could match inside clinical. Revoked and pending
 * links are never returned; an expired one is dropped wherever it is used, with the clock.
 */
class ClinicalIdentityLinksTest extends ClinicalApiTestBase {
  @Autowired IdentityResolver resolver;
  @Autowired Clock clock;

  Instant now;

  @BeforeEach
  void now() {
    now = clock.instant().truncatedTo(ChronoUnit.MILLIS); // MongoDB keeps milliseconds
  }

  void profileLink(
      String sub,
      String patientId,
      String relationship,
      String scope,
      String status,
      Instant expiresAt,
      int order) {
    mongo.insert(
        new Document("accountSub", sub)
            .append("patientId", patientId)
            .append("relationship", relationship)
            .append("scope", scope)
            .append("status", status)
            .append("establishedBy", "otp")
            .append("expiresAt", expiresAt == null ? null : Date.from(expiresAt))
            .append("createdAt", Date.from(now.minusSeconds(3600 - order))),
        MongoProfileLinks.COLLECTION);
  }

  String account(String sub) {
    link(sub, "Patient/self-" + sub);
    return sub;
  }

  @Test
  void theClientReturnsTheActiveLinksWithScopeAndExpiry() {
    String sub = account("cln33-a-" + System.nanoTime());
    profileLink(sub, "child-1", "guardian", "full", "active", null, 1);
    profileLink(sub, "parent-1", "proxy", "booking", "active", now.plusSeconds(86_400), 2);
    profileLink(sub, "pending-1", "proxy", "records", "pending", null, 3);
    profileLink(sub, "revoked-1", "proxy", "records", "revoked", null, 4);
    profileLink("someone-else", "child-9", "guardian", "full", "active", null, 5);

    IdentityLink link = new MongoIdentityLinkClient(mongo).find(sub).orElseThrow();
    assertThat(link.fhirUserType()).isEqualTo("Patient");
    assertThat(link.linkedProfiles())
        .containsExactly(
            new LinkedProfile("child-1", "guardian", "full", null),
            new LinkedProfile("parent-1", "proxy", "booking", now.plusSeconds(86_400)));
  }

  @Test
  void anExpiredLinkIsDroppedWhereItIsUsed() {
    String sub = account("cln33-b-" + System.nanoTime());
    profileLink(sub, "old-1", "proxy", "records", "active", now.minusSeconds(1), 1);
    profileLink(sub, "child-1", "guardian", "full", "active", null, 2);

    IdentityLink link = new MongoIdentityLinkClient(mongo).find(sub).orElseThrow();
    // the client has no clock: it returns what is marked active ...
    assertThat(link.linkedProfiles()).extracting(LinkedProfile::patientId).contains("old-1");
    // ... and the expiry is applied with the clock where the link is used
    assertThat(link.activeAt(now).linkedProfiles())
        .extracting(LinkedProfile::patientId)
        .containsExactly("child-1");
    Principal p =
        new Principal(sub, java.util.Set.of("patient"), "self-" + sub, link.linkedProfiles());
    assertThat(p.linkTo("old-1", now)).isEmpty();
    assertThat(p.linkTo("child-1", now)).isPresent();
  }

  /** The resolver clinical's IdentityInterceptor uses: the principal now carries the profiles. */
  @Test
  void clinicalsResolverCarriesTheLinkedProfiles() {
    String sub = account("cln33-c-" + System.nanoTime());
    profileLink(sub, "child-1", "guardian", "full", "active", null, 1);
    profileLink(sub, "revoked-1", "proxy", "records", "revoked", null, 2);

    assertThat(resolver.resolve(sub).orElseThrow().linkedProfiles())
        .extracting(LinkedProfile::patientId)
        .containsExactly("child-1");
  }

  @Test
  void anIncompleteOrUnknownLinkIsNeverGranted() {
    String sub = account("cln33-e-" + System.nanoTime());
    profileLink(sub, "bad-scope", "proxy", "everything", "active", null, 1);
    profileLink(sub, "bad-relationship", "friend", "full", "active", null, 2);
    profileLink(sub, "no-scope", "proxy", null, "active", null, 3);
    profileLink(sub, "no-relationship", null, "full", "active", null, 4);
    profileLink(sub, "", "proxy", "full", "active", null, 5);
    profileLink(sub, "child-1", "guardian", "full", "active", null, 6);

    assertThat(new MongoIdentityLinkClient(mongo).find(sub).orElseThrow().linkedProfiles())
        .extracting(LinkedProfile::patientId)
        .containsExactly("child-1");
  }

  @Test
  void anAccountWithoutLinksHasNone() {
    String sub = account("cln33-d-" + System.nanoTime());
    assertThat(new MongoIdentityLinkClient(mongo).find(sub).orElseThrow().linkedProfiles())
        .isEmpty();
    assertThat(new MongoIdentityLinkClient(mongo).find("not-linked-" + sub)).isEmpty();
  }
}
