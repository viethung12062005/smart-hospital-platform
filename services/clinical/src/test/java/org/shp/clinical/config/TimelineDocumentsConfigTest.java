package org.shp.clinical.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shp.security.ServiceTokenProvider;

class TimelineDocumentsConfigTest {

  @Test
  void requestsDocumentTargetAudienceTokenInsteadOfDefaultClinicalTarget() throws IOException {
    List<String> requestedTargets = new ArrayList<>();
    List<String> receivedAuthHeaders = new ArrayList<>();

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/internal/v1/documents",
        exchange -> {
          receivedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] body = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();

    try {
      ServiceTokenProvider tokens =
          new ServiceTokenProvider() {
            @Override
            public String token(String target) {
              requestedTargets.add(target);
              return "tok-" + target;
            }

            @Override
            public void invalidate(String target) {}
          };

      String url = "http://127.0.0.1:" + server.getAddress().getPort();
      var client =
          new TimelineDocumentsConfig().timelineDocuments(url, Duration.ofSeconds(2), tokens);
      var entries = client.list("p-001", 10);

      assertThat(entries).isEmpty();
      assertThat(requestedTargets).containsExactly("document");
      assertThat(receivedAuthHeaders).containsExactly("Bearer tok-document");
    } finally {
      server.stop(0);
    }
  }
}
