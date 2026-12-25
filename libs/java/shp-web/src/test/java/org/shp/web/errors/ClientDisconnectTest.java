package org.shp.web.errors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

/** A client that closes its connection is not a server fault; every other exception still is. */
class ClientDisconnectTest {
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
  private final Logger handler = (Logger) LoggerFactory.getLogger(ShpExceptionHandler.class);

  /** How often the response body was opened for writing. */
  private final AtomicInteger bodyAccess = new AtomicInteger();

  @BeforeEach
  void capture() {
    logs.start();
    root.addAppender(logs);
    handler.setLevel(Level.DEBUG);
  }

  @AfterEach
  void release() {
    root.detachAppender(logs);
    handler.setLevel(null);
  }

  @Test
  void disconnectIsOneDebugLineAndNoBody() throws Exception {
    var res = perform("/gone", false);

    assertDisconnect(res);
    assertThat(bodyAccess).hasValue(0);
  }

  /** The converter wraps the failed write, so the disconnect is only a cause here. */
  @Test
  void disconnectWhileWritingTheBodyIsOneDebugLine() throws Exception {
    var res = perform("/data", true);

    assertDisconnect(res);
    // The converter's own attempt only: no error body after it.
    assertThat(bodyAccess).hasValue(1);
  }

  @Test
  void plainIoExceptionIsStillAnError() throws Exception {
    assertServerError(perform("/io", false), IOException.class);
  }

  @Test
  void otherExceptionIsStillAnError() throws Exception {
    assertServerError(perform("/boom", false), IllegalStateException.class);
  }

  @Test
  void serverFailureThatOnlyWrapsADisconnectIsStillAnError() throws Exception {
    assertServerError(perform("/rollback", false), IllegalStateException.class);
  }

  /** Called directly: the loop under test must end whatever the cause chain looks like. */
  @Test
  @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void cyclicCauseChainEndsAsAnError() throws Exception {
    var first = new IllegalStateException("first");
    var second = new IllegalStateException("second", first);
    first.initCause(second);
    var res = new MockHttpServletResponse();

    new ShpExceptionHandler()
        .unexpected(
            new HttpMessageNotWritableException("cycle", first),
            new MockHttpServletRequest("GET", "/api/v1/x"),
            res);

    assertServerError(res, HttpMessageNotWritableException.class);
  }

  private void assertDisconnect(MockHttpServletResponse res) throws Exception {
    assertThat(logs.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.WARN));
    assertThat(logs.list)
        .filteredOn(e -> e.getLoggerName().equals(handler.getName()))
        .singleElement()
        .satisfies(e -> {
          assertThat(e.getLevel()).isEqualTo(Level.DEBUG);
          assertThat(e.getThrowableProxy()).isNull();
        });
    assertThat(res.getStatus()).isNotEqualTo(500);
    assertThat(res.getContentAsString()).isEmpty();
  }

  private void assertServerError(MockHttpServletResponse res, Class<? extends Exception> type)
      throws Exception {
    assertThat(logs.list)
        .filteredOn(e -> e.getLevel() == Level.ERROR)
        .singleElement()
        .satisfies(e -> assertThat(e.getThrowableProxy().getClassName()).isEqualTo(type.getName()));
    assertThat(res.getStatus()).isEqualTo(500);
    assertThat(res.getContentType()).startsWith("application/problem+json");
    assertThat(res.getContentAsString()).contains("\"code\":\"internal-error\"");
  }

  private MockHttpServletResponse perform(String path, boolean clientClosed) throws Exception {
    Filter connection =
        (req, res, chain) ->
            chain.doFilter(req, new Connection((HttpServletResponse) res, clientClosed));
    MockMvc mvc =
        MockMvcBuilders.standaloneSetup(new Endpoints())
            .setControllerAdvice(new ShpExceptionHandler())
            .addFilters(connection)
            .build();
    return mvc.perform(get(path)).andReturn().getResponse();
  }

  /** Counts body access; when the client is gone, writing fails like a closed socket. */
  private final class Connection extends HttpServletResponseWrapper {
    private final boolean closed;

    Connection(HttpServletResponse res, boolean closed) {
      super(res);
      this.closed = closed;
    }

    @Override
    public java.io.PrintWriter getWriter() throws IOException {
      bodyAccess.incrementAndGet();
      return super.getWriter();
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
      bodyAccess.incrementAndGet();
      if (!closed) {
        return super.getOutputStream();
      }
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
  }

  @RestController
  static class Endpoints {
    @GetMapping("/gone")
    void gone() throws IOException {
      throw new AsyncRequestNotUsableException("Response not usable");
    }

    @GetMapping("/data")
    Map<String, String> data() {
      return Map.of("id", "1");
    }

    @GetMapping("/io")
    void io() throws IOException {
      throw new IOException("Broken pipe");
    }

    @GetMapping("/rollback")
    void rollback() {
      throw new IllegalStateException(
          "rollback failed", new AsyncRequestNotUsableException("Response not usable"));
    }

    @GetMapping("/boom")
    void boom() {
      throw new IllegalStateException("boom");
    }
  }
}
