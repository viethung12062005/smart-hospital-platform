package org.shp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.events.audit.InMemoryAuditSink;
import org.shp.web.auth.IdentityLink;
import org.shp.web.errors.ShpExceptionHandler;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/** Audit outcome of an allowed request whose client is gone when the body is written. */
@SpringBootTest(
    classes = TestApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.application.name=clinical",
      "shp.auth.authority=" + TestApp.ISSUER,
      "shp.auth.audience=" + TestApp.AUDIENCE
    })
@Import(DisconnectAuditTest.ClosedConnection.class)
class DisconnectAuditTest {
  static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

  @Autowired Environment env;
  @Autowired TestApp.FakeLinks links;
  @Autowired InMemoryAuditSink audit;

  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger handler = (Logger) LoggerFactory.getLogger(ShpExceptionHandler.class);
  private Level previousLevel;

  @BeforeEach
  void reset() {
    audit.clear();
    ClosedConnection.ARRIVED.drainPermits();
    ClosedConnection.DROPPED.drainPermits();
    links.links.put("pat", new IdentityLink("Patient", PATIENT, false));
    logs.list.clear();
    logs.start();
    previousLevel = handler.getLevel();
    handler.addAppender(logs);
    handler.setLevel(Level.DEBUG);
  }

  @AfterEach
  void restoreLogger() {
    handler.detachAppender(logs);
    handler.setLevel(previousLevel);
    logs.stop();
  }

  @Test
  void disconnectBeforeTheCommitIsAuditedAsSuccess() throws Exception {
    assertThat(outcomeWhenClientIsGone("before-commit")).isEqualTo("success");
    // Proof that the write really failed: without it the outcome says nothing.
    assertThat(logs.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.DEBUG);
  }

  /** No simulated stream: the client resets the connection while the request is being served. */
  @Test
  void droppedSocketIsAuditedAsSuccess() throws Exception {
    var head =
        "GET /api/v1/audited-entity HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer "
            + TestApp.token(List.of("patient"), "pat", null)
            + "\r\n"
            + ClosedConnection.HEADER
            + ": socket\r\n\r\n";
    int port = Integer.parseInt(env.getProperty("local.server.port"));
    try (var socket = new Socket("localhost", port)) {
      socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
      assertThat(ClosedConnection.ARRIVED.tryAcquire(10, TimeUnit.SECONDS)).isTrue();
      socket.setSoLinger(true, 0); // close with a reset, so the server's write fails
    } finally {
      ClosedConnection.DROPPED.release();
    }

    assertThat(onlyOutcome()).isEqualTo("success");
    // Proof that the write really failed: without it the outcome says nothing.
    assertThat(logs.list).extracting(ILoggingEvent::getLevel).containsExactly(Level.DEBUG);
  }

  private String outcomeWhenClientIsGone(String mode) throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/api/v1/patients/"
                        + PATIENT))
            .header("Authorization", "Bearer " + TestApp.token(List.of("patient"), "pat", null))
            .header(ClosedConnection.HEADER, mode)
            .build();
    try (var client = HttpClient.newHttpClient()) {
      client.send(request, HttpResponse.BodyHandlers.discarding());
    }
    return onlyOutcome();
  }

  private String onlyOutcome() {
    // The record is emitted after the response, which the client may see first.
    await().until(() -> !audit.records().isEmpty());
    assertThat(audit.records()).hasSize(1);
    return audit.records().getFirst().outcome();
  }

  @TestConfiguration
  static class ClosedConnection {
    static final String HEADER = "X-Test-Client-Gone";

    static final Semaphore ARRIVED = new Semaphore(0);
    static final Semaphore DROPPED = new Semaphore(0);

    @Bean
    Filter closedConnection() {
      return (req, res, chain) -> {
        String mode = ((HttpServletRequest) req).getHeader(HEADER);
        if ("socket".equals(mode)) {
          ARRIVED.release();
          awaitDrop();
          mode = null;
        }
        chain.doFilter(req, mode == null ? res : gone((HttpServletResponse) res));
      };
    }

    private static void awaitDrop() {
      try {
        if (!DROPPED.tryAcquire(10, TimeUnit.SECONDS)) {
          throw new IllegalStateException("the client did not disconnect");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }

    /** The container stream is opened as usual; then the first write fails. */
    private static HttpServletResponse gone(HttpServletResponse res) {
      return new HttpServletResponseWrapper(res) {
        @Override
        public ServletOutputStream getOutputStream() throws IOException {
          super.getOutputStream();
          return new ServletOutputStream() {
            @Override
            public void write(int b) throws IOException {
              throw new IOException("closed by the client");
            }

            @Override
            public boolean isReady() {
              return true;
            }

            @Override
            public void setWriteListener(WriteListener listener) {}
          };
        }
      };
    }
  }
}
