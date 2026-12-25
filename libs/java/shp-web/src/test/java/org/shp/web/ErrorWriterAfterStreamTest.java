package org.shp.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvents;
import org.shp.web.auth.IdentityLink;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * ErrorWriter over real HTTP when a message converter has already opened the output stream and
 * buffered partial JSON before serialization fails.
 */
@SpringBootTest(
    classes = TestApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.application.name=clinical",
      "shp.auth.authority=" + TestApp.ISSUER,
      "shp.auth.audience=" + TestApp.AUDIENCE
    })
@Import(ErrorWriterAfterStreamTest.EarlierFilter.class)
class ErrorWriterAfterStreamTest {
  static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

  @Autowired Environment env;
  @Autowired TestApp.FakeLinks links;

  @BeforeEach
  void reset() {
    links.links.put("pat", new IdentityLink("Patient", PATIENT, false));
  }

  @Test
  void serializationFailureAfterStreamOpenWritesCleanProblemDetails() throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/api/v1/half-written"))
            .header("Authorization", "Bearer " + TestApp.token(List.of("patient"), "pat", null))
            .build();
    HttpResponse<String> response;
    try (var client = HttpClient.newHttpClient()) {
      response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    assertThat(response.statusCode()).isEqualTo(500);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValue("application/problem+json;charset=UTF-8");
    assertThat(response.headers().firstValue("X-Earlier-Filter")).hasValue("kept");
    assertThat(response.body()).doesNotContain("PARTIAL-LEAK-MARKER").doesNotContain("\"prefix\"");

    JsonNode body = CloudEvents.JSON.readTree(response.body());
    assertThat(body.get("code").asString()).isEqualTo("internal-error");
    assertThat(body.get("status").asInt()).isEqualTo(500);
    assertThat(body.get("detail").asString()).isEqualTo("Đã xảy ra lỗi hệ thống.");
  }

  @Test
  void directWriteAfterBufferedOutputDiscardsPartialBody() throws Exception {
    var req = new MockHttpServletRequest("GET", "/api/v1/half-written");
    var res = new MockHttpServletResponse();
    res.setHeader("X-Earlier-Filter", "kept");
    res.setContentLength(5);
    res.getOutputStream()
        .write("{\"prefix\":\"PARTIAL-LEAK-MARKER".getBytes(StandardCharsets.UTF_8));

    ErrorWriter.write(req, res, ErrorCatalog.get("internal-error"), null, null);

    assertThat(res.getStatus()).isEqualTo(500);
    assertThat(res.getHeader("X-Earlier-Filter")).isEqualTo("kept");
    String body = res.getContentAsString(StandardCharsets.UTF_8);
    assertThat(body).doesNotContain("PARTIAL-LEAK-MARKER").doesNotContain("\"prefix\"");

    JsonNode json = CloudEvents.JSON.readTree(body);
    assertThat(json.get("code").asString()).isEqualTo("internal-error");
    assertThat(json.get("status").asInt()).isEqualTo(500);
    assertThat(res.getContentLength()).isEqualTo(res.getContentAsByteArray().length);
  }

  @TestConfiguration
  static class EarlierFilter {
    @Bean
    Filter earlierHeaderAndBuffer() {
      return (req, res, chain) -> {
        var httpRes = (HttpServletResponse) res;
        httpRes.setBufferSize(32_768);
        httpRes.setHeader("X-Earlier-Filter", "kept");
        chain.doFilter(req, res);
      };
    }
  }
}
