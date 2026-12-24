package org.shp.document.infra;

import java.util.UUID;
import org.shp.document.domain.EncounterLookup;
import org.shp.web.errors.ShpException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

/** Reads C12 on behalf of the authenticated doctor or nurse. */
public final class HttpEncounterLookup implements EncounterLookup {

  private final RestClient http;

  public HttpEncounterLookup(RestClient http) {
    this.http = http;
  }

  @Override
  public void requirePatient(UUID encounterId, UUID patientId, String callerToken) {
    JsonNode encounter;

    try {
      encounter =
          http.get()
              .uri("/fhir/Encounter/{id}", encounterId)
              .headers(headers -> headers.setBearerAuth(callerToken))
              .retrieve()
              .body(JsonNode.class);
    } catch (RestClientResponseException e) {
      int status = e.getStatusCode().value();

      if (status == 403) {
        throw new ShpException("forbidden");
      }

      if (status == 404) {
        throw new ShpException("validation-failed");
      }

      throw new ShpException("dependency-unavailable");
    } catch (RestClientException e) {
      throw new ShpException("dependency-unavailable");
    }

    if (encounter == null
        || !"Encounter".equals(encounter.path("resourceType").asString())
        || !encounterId.toString().equals(encounter.path("id").asString())
        || !encounter.path("subject").path("reference").isString()) {
      throw new ShpException("dependency-unavailable");
    }

    String reference = encounter.path("subject").path("reference").asString();

    if (!("Patient/" + patientId).equals(reference)) {
      throw new ShpException("validation-failed");
    }
  }
}
