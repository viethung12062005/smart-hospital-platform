package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** The sink and the query backend against a real Loki (same image as the local stack). */
@Testcontainers
class LokiRealQueryTest {

  @Container
  static final GenericContainer<?> LOKI =
      new GenericContainer<>(
              DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_LOKI_IMAGE", "grafana/loki:3.2.1")))
          .withExposedPorts(3100)
          .waitingFor(
              Wait.forHttp("/ready").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

  @Test
  void aShippedRecordIsQueriedBackWithEveryColumn() {
    String url = "http://" + LOKI.getHost() + ":" + LOKI.getMappedPort(3100);
    Instant now = Instant.now();
    String line =
        """
        {"eventId":"00000000-0000-0000-0000-000000000001","occurredAt":"%s","service":"clinical",\
        "action":"read","outcome":"success",\
        "actor":{"subject":"synthetic-guardian","role":"patient"},\
        "onBehalfOf":"Patient/synthetic-child","relationship":"guardian","patientId":null,\
        "resource":"Patient","purposeOfUse":"PATRQT",\
        "client":{"ip":"10.1.2.x","userAgent":"synthetic-agent/1.0"}}\
        """
            .formatted(now);

    new LokiAuditSink(url).ship(List.of(line));

    Map<String, String[]> parameters = new HashMap<>();
    parameters.put("from", new String[] {now.minus(Duration.ofHours(1)).toString()});
    parameters.put("to", new String[] {now.plus(Duration.ofMinutes(1)).toString()});
    var query = AuditQuery.fromParameters(parameters);
    var backend = new LokiAuditQueryBackend(url);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() ->
            assertThat(backend.search(query, null))
                .singleElement()
                .satisfies(row ->
                    assertThat(row)
                        .containsEntry("OnBehalfOf", "Patient/synthetic-child")
                        .containsEntry("Relationship", "guardian")
                        .containsEntry("ClientUserAgent", "synthetic-agent/1.0")));
  }
}
