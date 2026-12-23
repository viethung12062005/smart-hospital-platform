package org.shp.notification.infra;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.shp.notification.app.AppointmentStatusClient;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP implementation of {@link AppointmentStatusClient} over S18 {@code GET
 * /internal/v1/appointments/{id}}. Only {@code status} and {@code start} are extracted; nothing is
 * cached, persisted or logged with PII.
 */
public class HttpAppointmentStatusClient implements AppointmentStatusClient {

  private static final Logger LOG = LoggerFactory.getLogger(HttpAppointmentStatusClient.class);
  private static final MediaType FHIR_JSON = MediaType.parseMediaType("application/fhir+json");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final RestClient restClient;

  public HttpAppointmentStatusClient(RestClient restClient) {
    this.restClient = Objects.requireNonNull(restClient, "restClient must not be null");
  }

  @Override
  public Optional<AppointmentStatus> findStatus(UUID appointmentId) {
    Objects.requireNonNull(appointmentId, "appointmentId must not be null");
    try {
      return restClient
          .get()
          .uri("/internal/v1/appointments/{id}", appointmentId)
          .accept(FHIR_JSON, MediaType.APPLICATION_JSON)
          .exchange((req, res) -> {
            int status = res.getStatusCode().value();
            if (status == 404) {
              return Optional.<AppointmentStatus>empty();
            }
            if (!res.getStatusCode().is2xxSuccessful()) {
              LOG.warn("Scheduling appointment lookup failed with status {}", status);
              throw new ShpException("dependency-unavailable");
            }
            String body = res.bodyTo(String.class);
            if (body == null || body.isBlank()) {
              throw new ShpException("dependency-unavailable");
            }
            JsonNode tree = JSON.readTree(body);
            String fhirStatus = text(tree, "status");
            Instant start = parseInstant(text(tree, "start"));
            return Optional.of(new AppointmentStatus(fhirStatus, start));
          });
    } catch (ShpException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warn("Scheduling appointment lookup failed: {}", e.getClass().getSimpleName());
      throw new ShpException("dependency-unavailable");
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode child = node == null ? null : node.get(field);
    return child == null || child.isNull() ? null : child.asString();
  }

  private static Instant parseInstant(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (DateTimeParseException e) {
      return Instant.parse(value);
    }
  }
}
