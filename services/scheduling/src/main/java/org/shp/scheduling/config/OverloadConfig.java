package org.shp.scheduling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Answers a request that got no database connection (pool exhausted or database unreachable) or hit
 * a backend query timeout with 503 {@code dependency-unavailable} and {@code Retry-After} instead
 * of 500 (07 section 5).
 *
 * <p>A resolver placed before the {@code @ExceptionHandler} ones, because the shared advice already
 * has the highest order and catches every {@code Exception}. Warning logs are rate-limited so an
 * overload burst does not flood Loki.
 */
@Configuration(proxyBeanMethods = false)
public class OverloadConfig implements WebMvcConfigurer {
  private static final Logger LOG = LoggerFactory.getLogger(OverloadConfig.class);
  private static final String REASON_DB_UNAVAILABLE = "db_unavailable";
  private static final String REASON_QUERY_TIMEOUT = "query_timeout";
  static final Duration DEFAULT_WARN_INTERVAL = Duration.ofSeconds(10);

  private final Counter dbUnavailable;
  private final Counter queryTimeout;
  private final Clock clock;
  private final long warnIntervalMillis;
  private final AtomicLong lastWarnAtMillis = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong suppressedWarnings = new AtomicLong();

  @Autowired
  public OverloadConfig(MeterRegistry meters, ObjectProvider<Clock> clock) {
    this(meters, clock.getIfAvailable(Clock::systemUTC), DEFAULT_WARN_INTERVAL);
  }

  public OverloadConfig(MeterRegistry meters, Clock clock, Duration warnInterval) {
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

  @Override
  public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
    resolvers.add(0, this::refuse);
  }

  private ModelAndView refuse(
      HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    if (res.isCommitted()) {
      return null;
    }
    String reason = refusalReason(ex);
    if (reason == null) {
      return null;
    }
    counterFor(reason).increment();
    warnRateLimited(reason);
    try {
      ErrorWriter.write(req, res, ErrorCatalog.get("dependency-unavailable"), null, null);
    } catch (IOException e) {
      LOG.debug("Client gone before the 503 was written ({})", e.getClass().getSimpleName());
    }
    return new ModelAndView();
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

  private static String refusalReason(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 10; depth++) {
      if (cause instanceof SQLTransientConnectionException
          || cause instanceof CannotGetJdbcConnectionException) {
        return REASON_DB_UNAVAILABLE;
      }
      if (cause instanceof QueryTimeoutException) {
        return REASON_QUERY_TIMEOUT;
      }
      cause = cause.getCause();
    }
    return null;
  }
}
