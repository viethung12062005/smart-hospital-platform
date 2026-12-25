package org.shp.scheduling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.TransactionException;

/**
 * Classifies database pool exhaustion and backend query timeouts, records overload metrics and
 * rate-limited warning logs, and flushes a complete {@code 503 dependency-unavailable} response
 * with {@code Retry-After} and {@code Content-Length}.
 *
 * <p>Shared by both the Spring MVC {@code HandlerExceptionResolver} in {@link OverloadConfig} and
 * pre-MVC servlet filters such as {@code InternalAppointmentFilter}. Flushing the complete response
 * with an explicit {@code Content-Length} ensures HTTP clients receive the 503 immediately instead
 * of waiting for post-handler cleanup (such as {@code AuthzInterceptor.afterCompletion}) when the
 * database pool remains exhausted.
 */
public final class OverloadResponder {
  private static final Logger LOG = LoggerFactory.getLogger(OverloadResponder.class);
  static final String REASON_DB_UNAVAILABLE = "db_unavailable";
  static final String REASON_QUERY_TIMEOUT = "query_timeout";
  static final Duration DEFAULT_WARN_INTERVAL = Duration.ofSeconds(10);

  private final Counter dbUnavailable;
  private final Counter queryTimeout;
  private final Clock clock;
  private final long warnIntervalMillis;
  private final AtomicLong lastWarnAtMillis = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong suppressedWarnings = new AtomicLong();

  public OverloadResponder(MeterRegistry meters, Clock clock, Duration warnInterval) {
    Objects.requireNonNull(meters, "meters must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
    Objects.requireNonNull(warnInterval, "warnInterval must not be null");
    this.warnIntervalMillis = Math.max(0L, warnInterval.toMillis());
    this.dbUnavailable =
        Counter.builder("shp_requests_refused_total")
            .description("Requests refused with 503 because of overload or a missing dependency")
            .tag("reason", REASON_DB_UNAVAILABLE)
            .register(meters);
    this.queryTimeout =
        Counter.builder("shp_requests_refused_total")
            .description("Requests refused with 503 because of overload or a missing dependency")
            .tag("reason", REASON_QUERY_TIMEOUT)
            .register(meters);
  }

  /**
   * Attempts to answer {@code failure} with {@code 503 dependency-unavailable}.
   *
   * @return {@code true} if {@code failure} was classified as overload and answered (the response
   *     has been flushed with {@code Content-Length}); {@code false} if the response was already
   *     committed or the failure should keep its normal handler.
   */
  public boolean tryRefuse(HttpServletRequest req, HttpServletResponse res, Throwable failure) {
    if (res.isCommitted()) {
      return false;
    }
    String reason = refusalReason(failure);
    if (reason == null) {
      return false;
    }
    counterFor(reason).increment();
    warnRateLimited(reason);
    try {
      writeAndFlush503(req, res);
    } catch (IOException e) {
      LOG.debug("Client gone before the 503 was written ({})", e.getClass().getSimpleName());
    }
    return true;
  }

  private void writeAndFlush503(HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    var buffered = new BufferingResponse(res);
    ErrorWriter.write(req, buffered, ErrorCatalog.get("dependency-unavailable"), null, null);
    byte[] body = buffered.utf8Bytes();
    res.setContentLength(body.length);
    res.getOutputStream().write(body);
    res.flushBuffer();
  }

  private Counter counterFor(String reason) {
    return REASON_QUERY_TIMEOUT.equals(reason) ? queryTimeout : dbUnavailable;
  }

  private void warnRateLimited(String reason) {
    long now = clock.millis();
    long prev = lastWarnAtMillis.get();
    if (prev == Long.MIN_VALUE || now - prev >= warnIntervalMillis) {
      if (lastWarnAtMillis.compareAndSet(prev, now)) {
        long suppressed = suppressedWarnings.getAndSet(0);
        if (suppressed > 0) {
          LOG.warn(
              "Service overloaded ({}); request refused with 503 ({} similar warnings suppressed)",
              reason,
              suppressed);
        } else {
          LOG.warn("Service overloaded ({}); request refused with 503", reason);
        }
        return;
      }
    }
    suppressedWarnings.incrementAndGet();
  }

  /**
   * Unwraps only Spring data-access, Spring transaction (including {@code
   * CannotCreateTransactionException}), and JDBC {@link SQLException} wrappers so domain or bug
   * exceptions (such as {@code ShpException} or {@code IllegalStateException}) that happen to wrap
   * a timeout or connection error keep their own handlers.
   */
  static String refusalReason(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 10; depth++) {
      if (cause instanceof SQLTransientConnectionException
          || cause instanceof CannotGetJdbcConnectionException) {
        return REASON_DB_UNAVAILABLE;
      }
      if (cause instanceof QueryTimeoutException) {
        return REASON_QUERY_TIMEOUT;
      }
      if (!isUnwrappableWrapper(cause)) {
        return null;
      }
      Throwable next = cause.getCause();
      if (next == cause) {
        return null;
      }
      cause = next;
    }
    return null;
  }

  private static boolean isUnwrappableWrapper(Throwable cause) {
    return cause instanceof DataAccessException
        || cause instanceof TransactionException
        || cause instanceof SQLException;
  }

  private static final class BufferingResponse extends HttpServletResponseWrapper {
    private final StringWriter buffer = new StringWriter(256);
    private final PrintWriter writer = new PrintWriter(buffer);

    BufferingResponse(HttpServletResponse response) {
      super(response);
    }

    @Override
    public PrintWriter getWriter() {
      return writer;
    }

    @Override
    public ServletOutputStream getOutputStream() {
      throw new IllegalStateException("BufferingResponse captures writer output only");
    }

    byte[] utf8Bytes() {
      writer.flush();
      return buffer.toString().getBytes(StandardCharsets.UTF_8);
    }
  }
}
