package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.bson.Document;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.authz.Principal;
import org.shp.clinical.api.RegistrationRequest;
import org.shp.clinical.infra.IdentityLinkRepository;
import org.shp.clinical.infra.LinkAttempts;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.clinical.infra.PatientRepository;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.events.audit.AuditSink;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.shp.web.auth.IdentityResolver;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * Standalone unit tests (no Docker) for Bugs 3, 9, and 12: {@link IdentityResolver} cache eviction
 * on link mutations, {@code AdultRelativeLinks.Linked.displayName}, {@code
 * DependentProfiles.Profile.status}, and revoking {@code pending} OTP links.
 */
class IdentityEvictionAndLinksTest {
  static final Instant NOW = Instant.parse("2026-12-21T03:00:00Z");
  static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  IdentityLinkClient linkClient;
  IdentityResolver identityResolver;

  @BeforeEach
  void setUp() {
    linkClient = mock(IdentityLinkClient.class);
    identityResolver = new IdentityResolver(linkClient, CLOCK);
  }

  @Test
  @SuppressWarnings("unchecked")
  void registrationServiceEvictsIdentityResolverCacheAfterCreatingPatient() {
    PatientRepository patients = mock(PatientRepository.class);
    DuplicatePatientCheck duplicates = mock(DuplicatePatientCheck.class);
    IdentityLinkRepository links = mock(IdentityLinkRepository.class);

    when(linkClient.find("sub-reg"))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(new IdentityLink("Patient", "pat-new", false, List.of())));
    // Warm cache with empty miss
    assertThat(identityResolver.resolve("sub-reg")).isEmpty();

    Entry createdEntry =
        new Entry(
            "Patient",
            "pat-new",
            "pat-new",
            1,
            NOW,
            new Document("resourceType", "Patient"),
            new Document("mrn", "BN-2026-000001"));
    when(patients.create(any(Patient.class), eq("sub-reg"), any(), any(Consumer.class)))
        .thenAnswer(inv -> {
          Consumer<Entry> cb = inv.getArgument(3);
          cb.accept(createdEntry);
          return createdEntry;
        });

    var svc = new RegistrationService(patients, duplicates, links, identityResolver);
    var req =
        new RegistrationRequest(
            new RegistrationRequest.Name("Nguyễn", List.of("Văn", "An")),
            "0901234567",
            null,
            "male",
            "1990-05-10",
            null,
            "vi");

    var res = svc.register("sub-reg", "https://idp.test/realms/shp", false, req);
    assertThat(res.patientId()).isEqualTo("pat-new");

    // Because cache was evicted, resolve() re-queries linkClient immediately
    assertThat(identityResolver.resolve("sub-reg")).isPresent();
    verify(linkClient, times(2)).find("sub-reg");
  }

  @Test
  void recordClaimsVerifyEvictsIdentityResolverCache() {
    MongoTemplate mongo = mock(MongoTemplate.class);
    LinkAttempts attempts = mock(LinkAttempts.class);
    OtpClient otp = mock(OtpClient.class);
    IdentityLinkRepository links = mock(IdentityLinkRepository.class);
    AuditSink audit = mock(AuditSink.class);

    when(linkClient.find("sub-claim"))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(new IdentityLink("Patient", "pat-claimed", false, List.of())));
    assertThat(identityResolver.resolve("sub-claim")).isEmpty();

    when(attempts.latestOpen(eq("sub-claim"), eq("claim"), any()))
        .thenReturn(
            Optional.of(
                new Document("_id", "att-1")
                    .append("failures", 0)
                    .append("challengeId", "ch-1")
                    .append("patientId", "pat-claimed")));
    when(otp.verify("ch-1", "123456")).thenReturn(OtpClient.Result.OK);
    when(attempts.use("att-1")).thenReturn(true);
    when(mongo.exists(any(Query.class), eq(IdentityLinkRepository.COLLECTION))).thenReturn(false);

    var claims = new RecordClaims(mongo, attempts, otp, links, audit, CLOCK, identityResolver);
    String claimedId = claims.verify("sub-claim", "https://idp.test/realms/shp", false, "123456");

    assertThat(claimedId).isEqualTo("pat-claimed");
    assertThat(identityResolver.resolve("sub-claim")).isPresent();
    verify(linkClient, times(2)).find("sub-claim");
  }

  @Test
  @SuppressWarnings("unchecked")
  void dependentProfilesExposesActiveAndPendingStatusAndEvictsCacheOnCreate() {
    PatientRepository patients = mock(PatientRepository.class);
    MongoTemplate mongo = mock(MongoTemplate.class);

    when(linkClient.find("sub-guard"))
        .thenReturn(Optional.of(new IdentityLink("Patient", "pat-self", false, List.of())))
        .thenReturn(
            Optional.of(
                new IdentityLink(
                    "Patient",
                    "pat-self",
                    false,
                    List.of(new LinkedProfile("pat-child", "guardian", "full", null)))));
    assertThat(identityResolver.resolve("sub-guard").orElseThrow().linkedProfiles()).isEmpty();

    Entry selfEntry =
        new Entry(
            "Patient",
            "pat-self",
            "pat-self",
            1,
            NOW,
            Document.parse(
                """
                {
                  "resourceType": "Patient",
                  "id": "pat-self",
                  "name": [ { "text": "Lê Thị Mai" } ],
                  "telecom": [ { "system": "phone", "value": "+84901234567" } ]
                }
                """),
            new Document());
    Entry relEntry =
        new Entry(
            "Patient",
            "pat-rel",
            "pat-rel",
            1,
            NOW,
            Document.parse(
                """
                {
                  "resourceType": "Patient",
                  "id": "pat-rel",
                  "name": [ { "text": "Nguyễn Văn Bình" } ]
                }
                """),
            new Document());
    when(patients.find("pat-self")).thenReturn(Optional.of(selfEntry));
    when(patients.find("pat-rel")).thenReturn(Optional.of(relEntry));
    when(mongo.find(any(Query.class), eq(Document.class), eq(MongoProfileLinks.COLLECTION)))
        .thenReturn(
            List.of(
                new Document("_id", "link-pending")
                    .append("accountSub", "sub-guard")
                    .append("patientId", "pat-rel")
                    .append("relationship", "proxy")
                    .append("scope", "records")
                    .append("status", "pending")));

    var profiles = new DependentProfiles(patients, mongo, CLOCK, identityResolver);
    List<DependentProfiles.Profile> listed = profiles.list("sub-guard", "pat-self");
    assertThat(listed).hasSize(2);
    assertThat(listed.get(0).status()).isEqualTo("active");
    assertThat(listed.get(1).status()).isEqualTo("pending");
    assertThat(listed.get(1).displayName()).isEqualTo("N. V. Bình");

    when(mongo.find(any(Query.class), eq(Document.class), eq(MongoProfileLinks.COLLECTION)))
        .thenReturn(List.of());
    when(mongo.exists(any(Query.class), eq("patients"))).thenReturn(false);
    Entry childEntry =
        new Entry("Patient", "pat-child", "pat-child", 1, NOW, new Document(), new Document());
    when(patients.create(any(Patient.class), eq("User/sub-guard"), any(), any(Consumer.class)))
        .thenAnswer(inv -> {
          Consumer<Entry> cb = inv.getArgument(3);
          cb.accept(childEntry);
          return childEntry;
        });

    String birthDate = LocalDate.of(2020, 1, 15).toString();
    DependentProfiles.Profile created =
        profiles.createDependent(
            "sub-guard",
            "pat-self",
            new DependentProfiles.DependentRequest(
                "Lê", List.of("Văn", "Nam"), birthDate, "male", true),
            "User/sub-guard");
    assertThat(created.status()).isEqualTo("active");
    assertThat(identityResolver.resolve("sub-guard").orElseThrow().linkedProfiles()).hasSize(1);
    verify(linkClient, times(2)).find("sub-guard");
  }

  @Test
  void adultRelativeLinksConfirmPopulatesDisplayNameEvictsCacheAndRevokeAcceptsPendingLink() {
    MongoTemplate mongo = mock(MongoTemplate.class);
    LinkAttempts attempts = mock(LinkAttempts.class);
    OtpClient otp = mock(OtpClient.class);
    AuditSink audit = mock(AuditSink.class);
    ProfileLinkNotifier notifier = mock(ProfileLinkNotifier.class);

    when(linkClient.find("sub-mgr"))
        .thenReturn(Optional.of(new IdentityLink("Patient", "pat-mgr", false, List.of())))
        .thenReturn(
            Optional.of(
                new IdentityLink(
                    "Patient",
                    "pat-mgr",
                    false,
                    List.of(new LinkedProfile("pat-rel", "proxy", "records", null)))));
    assertThat(identityResolver.resolve("sub-mgr").orElseThrow().linkedProfiles()).isEmpty();

    when(attempts.find("req-1", "sub-mgr", "profile-link"))
        .thenReturn(
            Optional.of(
                new Document("_id", "req-1")
                    .append("at", Date.from(NOW.minusSeconds(30)))
                    .append("failures", 0)
                    .append("challengeId", "ch-rel-1")));
    when(otp.verify("ch-rel-1", "654321")).thenReturn(OtpClient.Result.OK);
    when(attempts.use("req-1")).thenReturn(true);
    when(mongo.findAndModify(
            any(Query.class),
            any(Update.class),
            any(FindAndModifyOptions.class),
            eq(Document.class),
            eq(MongoProfileLinks.COLLECTION)))
        .thenReturn(
            new Document("_id", "req-1")
                .append("accountSub", "sub-mgr")
                .append("patientId", "pat-rel")
                .append("scope", "records")
                .append("status", "active"));
    when(mongo.findById("pat-rel", Document.class, "patients"))
        .thenReturn(
            new Document("_id", "pat-rel")
                .append(
                    "resource",
                    new Document("name", List.of(new Document("text", "Trần Thị Bình")))));

    var links =
        new AdultRelativeLinks(mongo, attempts, otp, audit, CLOCK, identityResolver, notifier);
    AdultRelativeLinks.Linked linked = links.confirm("sub-mgr", "req-1", "654321");

    assertThat(linked.displayName()).isEqualTo("Trần Thị Bình");
    assertThat(linked.status()).isEqualTo("active");
    assertThat(identityResolver.resolve("sub-mgr").orElseThrow().linkedProfiles()).hasSize(1);
    verify(linkClient, times(2)).find("sub-mgr");

    // Revoking a pending link succeeds without 404 and does not notify relative
    Document pendingDoc =
        new Document("_id", "req-pending")
            .append("accountSub", "sub-mgr")
            .append("patientId", "pat-rel")
            .append("status", "pending");
    when(mongo.findOne(any(Query.class), eq(Document.class), eq(MongoProfileLinks.COLLECTION)))
        .thenReturn(pendingDoc);
    when(mongo.findAndModify(
            any(Query.class),
            any(Update.class),
            any(FindAndModifyOptions.class),
            eq(Document.class),
            eq(MongoProfileLinks.COLLECTION)))
        .thenReturn(pendingDoc.append("status", "revoked"));

    links.revoke(new Principal("sub-mgr", Set.of("patient"), "pat-mgr", List.of()), "req-pending");
    verify(notifier, times(0)).notifyRevoked(any(), any(), any());
  }
}
