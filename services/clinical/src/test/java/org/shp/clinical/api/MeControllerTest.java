package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.authz.Principal;
import org.shp.clinical.app.ProfileLinks;
import org.shp.clinical.infra.PatientRepository;
import org.shp.clinical.infra.PractitionerRepository;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.shp.web.auth.IdentityResolver;
import org.springframework.mock.web.MockHttpServletRequest;

/** Unit tests for {@link MeController} display name resolution across Patient and Practitioner. */
class MeControllerTest {
  static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");
  static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  IdentityLinkClient linkClient;
  IdentityResolver identity;
  ProfileLinks profileLinks;
  PatientRepository patients;
  PractitionerRepository practitioners;
  MeController controller;

  @BeforeEach
  void setUp() {
    linkClient = mock(IdentityLinkClient.class);
    identity = new IdentityResolver(linkClient, CLOCK);
    profileLinks = mock(ProfileLinks.class);
    patients = mock(PatientRepository.class);
    practitioners = mock(PractitionerRepository.class);
    controller = new MeController(identity, profileLinks, patients, practitioners, CLOCK);
  }

  private static MockHttpServletRequest requestAs(String subject, String fhirId, String... roles) {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setAttribute("shp.principal", new Principal(subject, Set.of(roles), fhirId, List.of()));
    return req;
  }

  @Test
  void returnsFormattedPatientNameFromTextOrFamilyAndGiven() {
    when(linkClient.find("pat-1"))
        .thenReturn(Optional.of(new IdentityLink("Patient", "p-1", false, List.of())));
    when(profileLinks.activeFor("pat-1", NOW)).thenReturn(List.of());
    when(patients.find("p-1"))
        .thenReturn(
            Optional.of(
                new Entry(
                    "Patient",
                    "p-1",
                    "p-1",
                    1,
                    NOW,
                    Document.parse(
                        """
                        {
                          "resourceType": "Patient",
                          "id": "p-1",
                          "name": [ { "text": "Nguyễn Văn An", "family": "Nguyễn", "given": ["Văn", "An"] } ]
                        }
                        """),
                    new Document())));

    MeController.Me me1 = controller.me(requestAs("pat-1", "p-1", "patient"));
    assertThat(me1.fhirUser()).isEqualTo("Patient/p-1");
    assertThat(me1.name()).isEqualTo("Nguyễn Văn An");

    when(linkClient.find("pat-2"))
        .thenReturn(Optional.of(new IdentityLink("Patient", "p-2", false, List.of())));
    when(profileLinks.activeFor("pat-2", NOW)).thenReturn(List.of());
    when(patients.find("p-2"))
        .thenReturn(
            Optional.of(
                new Entry(
                    "Patient",
                    "p-2",
                    "p-2",
                    1,
                    NOW,
                    Document.parse(
                        """
                        {
                          "resourceType": "Patient",
                          "id": "p-2",
                          "name": [ { "family": "Trần", "given": ["Thị", "Bình"] } ]
                        }
                        """),
                    new Document())));

    MeController.Me me2 = controller.me(requestAs("pat-2", "p-2", "patient"));
    assertThat(me2.fhirUser()).isEqualTo("Patient/p-2");
    assertThat(me2.name()).isEqualTo("Trần Thị Bình");
  }

  @Test
  void returnsFormattedPractitionerNameFromTextOrPrefixFamilyAndGiven() {
    when(linkClient.find("doc-1"))
        .thenReturn(Optional.of(new IdentityLink("Practitioner", "pr-1", false, List.of())));
    when(profileLinks.activeFor("doc-1", NOW)).thenReturn(List.of());
    when(practitioners.find("Practitioner", "pr-1"))
        .thenReturn(
            Optional.of(
                new Entry(
                    "Practitioner",
                    "pr-1",
                    null,
                    1,
                    NOW,
                    Document.parse(
                        """
                        {
                          "resourceType": "Practitioner",
                          "id": "pr-1",
                          "name": [ { "text": "BS.CKI Lê Minh Châu", "prefix": ["BS.CKI"] } ]
                        }
                        """),
                    new Document())));

    MeController.Me me1 = controller.me(requestAs("doc-1", "pr-1", "doctor"));
    assertThat(me1.fhirUser()).isEqualTo("Practitioner/pr-1");
    assertThat(me1.name()).isEqualTo("BS.CKI Lê Minh Châu");

    when(linkClient.find("doc-2"))
        .thenReturn(Optional.of(new IdentityLink("Practitioner", "pr-2", false, List.of())));
    when(profileLinks.activeFor("doc-2", NOW)).thenReturn(List.of());
    when(practitioners.find("Practitioner", "pr-2"))
        .thenReturn(
            Optional.of(
                new Entry(
                    "Practitioner",
                    "pr-2",
                    null,
                    1,
                    NOW,
                    Document.parse(
                        """
                        {
                          "resourceType": "Practitioner",
                          "id": "pr-2",
                          "name": [ { "prefix": ["TS.BS"], "family": "Phạm", "given": ["Quốc", "Hùng"] } ]
                        }
                        """),
                    new Document())));

    MeController.Me me2 = controller.me(requestAs("doc-2", "pr-2", "doctor"));
    assertThat(me2.fhirUser()).isEqualTo("Practitioner/pr-2");
    assertThat(me2.name()).isEqualTo("TS.BS Phạm Quốc Hùng");
  }

  @Test
  void returnsNullNameWhenUnlinkedOrResourceMissing() {
    when(linkClient.find("new-sub")).thenReturn(Optional.empty());
    when(profileLinks.activeFor("new-sub", NOW)).thenReturn(List.of());
    MeController.Me unlinked = controller.me(requestAs("new-sub", null, "patient"));
    assertThat(unlinked.fhirUser()).isNull();
    assertThat(unlinked.name()).isNull();

    when(linkClient.find("dangling-sub"))
        .thenReturn(Optional.of(new IdentityLink("Patient", "missing-p", false, List.of())));
    when(profileLinks.activeFor("dangling-sub", NOW)).thenReturn(List.of());
    when(patients.find("missing-p")).thenReturn(Optional.empty());
    MeController.Me missing = controller.me(requestAs("dangling-sub", "missing-p", "patient"));
    assertThat(missing.fhirUser()).isEqualTo("Patient/missing-p");
    assertThat(missing.name()).isNull();
  }
}
