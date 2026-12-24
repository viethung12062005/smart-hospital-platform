package org.shp.document.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.web.errors.ShpException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpEncounterLookupTest {

  private static final UUID ENCOUNTER = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e21");

  private static final UUID PATIENT = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01");

  private static final UUID OTHER_PATIENT = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e22");

  private static final String TOKEN = "synthetic-caller-token";

  private static final String URL = "http://clinical.test/fhir/Encounter/" + ENCOUNTER;

  private static final MediaType FHIR_JSON = MediaType.parseMediaType("application/fhir+json");

  private MockRestServiceServer server;
  private HttpEncounterLookup lookup;

  @BeforeEach
  void setup() {
    var builder = RestClient.builder().baseUrl("http://clinical.test");
    server = MockRestServiceServer.bindTo(builder).build();
    lookup = new HttpEncounterLookup(builder.build());
  }

  private static String encounterBody(UUID patient) {
    return """
    {
      "resourceType": "Encounter",
      "id": "%s",
      "subject": {
        "reference": "Patient/%s"
      }
    }
    """
        .formatted(ENCOUNTER, patient);
  }

  @Test
  void forwardsTheCallerTokenAndAcceptsTheMatchingPatient() {
    server
        .expect(requestTo(URL))
        .andExpect(method(HttpMethod.GET))
        .andExpect(header("Authorization", "Bearer " + TOKEN))
        .andRespond(withSuccess(encounterBody(PATIENT), FHIR_JSON));

    lookup.requirePatient(ENCOUNTER, PATIENT, TOKEN);

    server.verify();
  }

  @Test
  void rejectsAnEncounterBelongingToAnotherPatient() {
    server.expect(requestTo(URL)).andRespond(withSuccess(encounterBody(OTHER_PATIENT), FHIR_JSON));

    assertRejected("validation-failed");
    server.verify();
  }

  @Test
  void mapsNotFoundToGenericValidationFailure() {
    server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.NOT_FOUND));

    assertRejected("validation-failed");
    server.verify();
  }

  @Test
  void preservesAnExplicitForbiddenResponse() {
    server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.FORBIDDEN));

    assertRejected("forbidden");
    server.verify();
  }

  @Test
  void failsClosedWhenClinicalIsUnavailable() {
    server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

    assertRejected("dependency-unavailable");
    server.verify();
  }

  @Test
  void failsClosedWhenClinicalReturnsMalformedData() {
    server
        .expect(requestTo(URL))
        .andRespond(withSuccess("{\"resourceType\":\"Encounter\"}", FHIR_JSON));

    assertRejected("dependency-unavailable");
    server.verify();
  }

  @Test
  void failsClosedWhenTheReturnedEncounterIdDoesNotMatch() {
    String malformed =
        encounterBody(PATIENT).replace(ENCOUNTER.toString(), OTHER_PATIENT.toString());

    server.expect(requestTo(URL)).andRespond(withSuccess(malformed, FHIR_JSON));

    assertRejected("dependency-unavailable");
    server.verify();
  }

  private void assertRejected(String expectedCode) {
    assertThatThrownBy(() -> lookup.requirePatient(ENCOUNTER, PATIENT, TOKEN))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo(expectedCode));
  }
}
