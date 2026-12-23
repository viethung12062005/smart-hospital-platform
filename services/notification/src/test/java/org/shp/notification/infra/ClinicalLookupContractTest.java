package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.ContactClient.Contact;
import org.shp.web.errors.ShpException;
import org.springframework.web.client.RestClient;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.json.JsonMapper;

/**
 * CLN-12: notification's client of clinical's contact lookup against the published operation C39 of
 * {@code contracts/openapi/clinical.yaml}: the path it calls, the examples it reads, and the
 * published errors. Fake data.
 */
class ClinicalLookupContractTest {
  private static final String CONTACT = "/internal/v1/patients/{id}/contact";

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final UUID ID = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01");

  private HttpServer server;
  private RestClient http;
  private volatile int status;
  private volatile String body;
  private volatile String requested;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requested = exchange.getRequestMethod() + " " + exchange.getRequestURI();
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    http =
        RestClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void answer(int status, String body) {
    this.status = status;
    this.body = body;
  }

  @Test
  void contactIsReadFromThePublishedAnswer() throws Exception {
    var client = new HttpContactClient(http);

    answer(200, example(CONTACT, "contact"));
    assertThat(client.findContact(ID))
        .contains(new Contact("+84900000001", "synthetic.patient@example.org", "vi"));
    assertThat(requested).isEqualTo("GET " + CONTACT.replace("{id}", ID.toString()));

    answer(200, example(CONTACT, "noEmail"));
    assertThat(client.findContact(ID)).contains(new Contact("+84900000002", null, "en"));
  }

  @Test
  void everyPublishedErrorIsHandled() throws Exception {
    var client = new HttpContactClient(http);
    assertThat(((Map<?, ?>) operation(CONTACT).get("responses")).keySet())
        .extracting(Object::toString)
        .containsExactlyInAnyOrder("200", "401", "403", "404");

    answer(404, "{}");
    assertThat(client.findContact(ID)).isEmpty();
    for (int refused : List.of(401, 403)) {
      answer(refused, "{}");
      assertThatThrownBy(() -> client.findContact(ID)).isInstanceOf(ShpException.class);
    }
  }

  /** The published operation of {@code contracts/openapi/clinical.yaml} (09 §4). */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> operation(String path) throws Exception {
    Map<String, Object> spec;
    try (var in = Files.newInputStream(Path.of("../../contracts/openapi/clinical.yaml"))) {
      spec = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
    }
    var item = (Map<String, Object>) ((Map<String, Object>) spec.get("paths")).get(path);
    assertThat(item).as(path + " is published").isNotNull();
    return (Map<String, Object>) item.get("get");
  }

  /** The published example of the 200 answer, as JSON. */
  private static String example(String path, String name) throws Exception {
    Object at = operation(path);
    for (String key :
        List.of("responses", "200", "content", "application/json", "examples", name, "value")) {
      at = ((Map<?, ?>) at).get(key);
      assertThat(at).as(path + " " + key).isNotNull();
    }
    return JSON.writeValueAsString(at);
  }
}
