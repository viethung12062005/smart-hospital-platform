package org.shp.clinical.config;

import java.util.Optional;
import java.util.Set;
import org.bson.Document;
import org.shp.authz.LinkedProfile;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Clinical's own identity resolver source (it owns the data, so it reads MongoDB instead of calling
 * C30): {@code identity_links} (03 §2: {@code _id} = OIDC subject, {@code fhirUser}, {@code
 * disabled}) and the account's {@code profile_links} (CLN-33, ADR-0018), so a {@code Principal}
 * built in clinical carries the same {@code linkedProfiles} as one built in another service from
 * C30.
 *
 * <p>Only {@code status=active} links are returned; a link past its {@code expiresAt} is dropped
 * where it is used, with the service's clock ({@code IdentityLink.activeAt} in the 60-second cache,
 * {@code Principal.linkTo} in every decision).
 */
final class MongoIdentityLinkClient implements IdentityLinkClient {
  private final MongoTemplate mongo;
  private final MongoProfileLinks profileLinks;

  private static final Set<String> RELATIONSHIPS = Set.of("guardian", "proxy");
  private static final Set<String> SCOPES = Set.of("booking", "records", "full");

  MongoIdentityLinkClient(MongoTemplate mongo) {
    this.mongo = mongo;
    this.profileLinks = new MongoProfileLinks(mongo);
  }

  /** As {@code HttpIdentityLinkClient}: an incomplete or unknown entry is never granted. */
  private static boolean grantable(org.shp.clinical.domain.LinkedProfile l) {
    return l.patientId() != null
        && !l.patientId().isEmpty()
        && l.relationship() != null
        && RELATIONSHIPS.contains(l.relationship())
        && l.scope() != null
        && SCOPES.contains(l.scope());
  }

  @Override
  public Optional<IdentityLink> find(String subject) {
    Document d = mongo.findById(subject, Document.class, "identity_links");
    if (d == null) {
      return Optional.empty();
    }
    String[] parts = d.getString("fhirUser").split("/", 2);
    var linked =
        profileLinks.markedActive(subject).stream()
            .filter(MongoIdentityLinkClient::grantable)
            .map(l -> new LinkedProfile(l.patientId(), l.relationship(), l.scope(), l.expiresAt()))
            .toList();
    return Optional.of(
        new IdentityLink(
            parts[0], parts[1], Boolean.TRUE.equals(d.getBoolean("disabled")), linked));
  }
}
