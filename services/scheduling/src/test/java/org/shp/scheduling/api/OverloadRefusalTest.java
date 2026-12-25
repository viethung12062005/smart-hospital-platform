package org.shp.scheduling.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.scheduling.config.OverloadConfig;
import org.shp.scheduling.config.OverloadResponder;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.domain.SlotSearchCriteria;
import org.shp.scheduling.infra.SlotSearchCache;
import org.shp.scheduling.infra.SlotSearchRepository;
import org.shp.web.errors.ShpException;
import org.shp.web.errors.ShpExceptionHandler;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * SCH-32 (US-068 / NFR-S2): overload answers against a real PostgreSQL instance and a genuinely
 * exhausted Hikari pool. Pool exhaustion and backend query timeouts must return 503 {@code
 * dependency-unavailable} with {@code Retry-After} and {@code Content-Length}, rate-limited warning
 * logs, and metrics, while constraint errors, bugs, authz errors, and domain/bug exceptions
 * wrapping a timeout stay unchanged and Redis timeouts fall back to PostgreSQL (or return 503 if
 * PostgreSQL is also exhausted, never 500).
 */
@Testcontainers
class OverloadRefusalTest {

  @Container
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  private static HikariDataSource pool;
  private static MutableClock clock;
  private static AnnotationConfigWebApplicationContext context;
  private static MockMvc mvc;
  private static SlotSearchCache failingRedisCache;

  @BeforeAll
  static void start() {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(DB.getJdbcUrl());
    config.setUsername(DB.getUsername());
    config.setPassword(DB.getPassword());
    config.setMaximumPoolSize(1);
    config.setConnectionTimeout(250);
    pool = new HikariDataSource(config);

    JdbcClient jdbc = JdbcClient.create(pool);
    jdbc.sql("CREATE TABLE overload_items (id INT PRIMARY KEY)").update();
    jdbc.sql("INSERT INTO overload_items (id) VALUES (1)").update();

    clock = new MutableClock(Instant.parse("2026-12-25T00:00:00Z"));
    context = new AnnotationConfigWebApplicationContext();
    context.setServletContext(new MockServletContext());
    context.register(TestApp.class);
    context.refresh();
    mvc = MockMvcBuilders.webAppContextSetup(context).build();

    failingRedisCache =
        new SlotSearchCache(
            new SlotSearchRepository(JdbcClient.create(pool)),
            redisProviderThrowingTimeout(),
            context.getBean(MeterRegistry.class),
            true,
            Duration.ofSeconds(5));
  }

  @AfterAll
  static void stop() {
    if (context != null) {
      context.close();
    }
    if (pool != null) {
      pool.close();
    }
  }

  @Test
  @DisplayName("TC-NFR-S2: exhausted Hikari pool on query -> 503 OperationOutcome with Retry-After")
  void queryWithExhaustedPool() throws Exception {
    double before = refused("db_unavailable");

    try (Connection held = pool.getConnection()) {
      assertThat(held.isValid(1)).isTrue();

      MockHttpServletResponse res = call("/fhir/query");

      assertThat(res.getStatus()).isEqualTo(503);
      assertThat(res.isCommitted()).isTrue();
      assertThat(res.getHeader("Retry-After")).isEqualTo("5");
      assertThat(res.getContentLength()).isEqualTo(res.getContentAsByteArray().length);
      assertThat(res.getContentType()).startsWith("application/fhir+json");
      assertThat(res.getContentAsString())
          .contains("OperationOutcome", "dependency-unavailable")
          .doesNotContain("Hikari", "jdbc:", "postgresql");
      assertThat(refused("db_unavailable")).isEqualTo(before + 1);
    }

    // Once the connection is returned to the pool, the same endpoint succeeds.
    MockHttpServletResponse recovered = call("/fhir/query");
    assertThat(recovered.getStatus()).isEqualTo(200);
  }

  @Test
  @DisplayName("TC-NFR-S2: exhausted Hikari pool on transaction -> 503 problem details")
  void transactionWithExhaustedPool() throws Exception {
    double before = refused("db_unavailable");

    try (Connection held = pool.getConnection()) {
      assertThat(held.isValid(1)).isTrue();

      MockHttpServletResponse res = call("/api/transaction");

      assertThat(res.getStatus()).isEqualTo(503);
      assertThat(res.getHeader("Retry-After")).isEqualTo("5");
      assertThat(res.getContentType()).startsWith("application/problem+json");
      assertThat(res.getContentAsString()).contains("dependency-unavailable");
      assertThat(refused("db_unavailable")).isEqualTo(before + 1);
    }
  }

  @Test
  @DisplayName("TC-NFR-S2: constraint violation stays 500 and is not counted as refused")
  void constraintViolationUnchanged() throws Exception {
    double beforeDb = refused("db_unavailable");
    double beforeTimeout = refused("query_timeout");

    MockHttpServletResponse res = call("/api/constraint");

    assertThat(res.getStatus()).isEqualTo(500);
    assertThat(res.getHeader("Retry-After")).isNull();
    assertThat(res.getContentAsString()).contains("internal-error");
    assertThat(refused("db_unavailable")).isEqualTo(beforeDb);
    assertThat(refused("query_timeout")).isEqualTo(beforeTimeout);
  }

  @Test
  @DisplayName("TC-NFR-S2: bug and authz errors stay unchanged and are not counted as refused")
  void bugAndAuthzFailuresUnchanged() throws Exception {
    double beforeDb = refused("db_unavailable");
    double beforeTimeout = refused("query_timeout");

    MockHttpServletResponse bugRes = call("/api/bug");
    assertThat(bugRes.getStatus()).isEqualTo(500);
    assertThat(bugRes.getHeader("Retry-After")).isNull();
    assertThat(bugRes.getContentAsString()).contains("internal-error");

    MockHttpServletResponse forbiddenRes = call("/api/forbidden");
    assertThat(forbiddenRes.getStatus()).isEqualTo(403);
    assertThat(forbiddenRes.getHeader("Retry-After")).isNull();
    assertThat(forbiddenRes.getContentAsString()).contains("forbidden");

    assertThat(refused("db_unavailable")).isEqualTo(beforeDb);
    assertThat(refused("query_timeout")).isEqualTo(beforeTimeout);
  }

  @Test
  @DisplayName("TC-NFR-S2: escaped query timeout -> 503 with Retry-After and query_timeout metric")
  void escapedQueryTimeoutReturns503() throws Exception {
    double before = refused("query_timeout");

    MockHttpServletResponse res = call("/api/timeout");

    assertThat(res.getStatus()).isEqualTo(503);
    assertThat(res.getHeader("Retry-After")).isEqualTo("5");
    assertThat(res.getContentAsString()).contains("dependency-unavailable");
    assertThat(refused("query_timeout")).isEqualTo(before + 1);
  }

  @Test
  @DisplayName("TC-NFR-S2: Redis timeout falls back to PostgreSQL, or gives 503 if pool exhausted")
  void redisTimeoutFallsBackOrGives503() throws Exception {
    Instant now = Instant.parse("2026-12-25T00:00:00Z");
    SlotSearchCriteria criteria =
        new SlotSearchCriteria(
            Set.of("free"),
            "cardiology",
            null,
            null,
            now,
            now.plus(Duration.ofDays(1)),
            null,
            null,
            21);

    // 1. Healthy DB path: Redis timeout is absorbed and falls back to the repository.
    SlotSearchRepository healthyRepo = mock(SlotSearchRepository.class);
    when(healthyRepo.search(criteria)).thenReturn(List.of());
    MeterRegistry localMeters = new SimpleMeterRegistry();
    SlotSearchCache healthyCache =
        new SlotSearchCache(
            healthyRepo, redisProviderThrowingTimeout(), localMeters, true, Duration.ofSeconds(5));

    List<SlotRecord> result = healthyCache.search(criteria, false, false, now);

    assertThat(result).isEmpty();
    assertThat(
            localMeters
                .get("shp_slot_cache_requests_total")
                .tag("outcome", "error")
                .counter()
                .count())
        .isEqualTo(1);

    // 2. Exhausted DB pool path: Redis timeout falls back to PostgreSQL -> 503, never 500.
    double before = refused("db_unavailable");
    try (Connection held = pool.getConnection()) {
      assertThat(held.isValid(1)).isTrue();

      MockHttpServletResponse res = call("/fhir/slots-cached");

      assertThat(res.getStatus()).isEqualTo(503);
      assertThat(res.isCommitted()).isTrue();
      assertThat(res.getHeader("Retry-After")).isEqualTo("5");
      assertThat(res.getContentLength()).isEqualTo(res.getContentAsByteArray().length);
      assertThat(res.getContentType()).startsWith("application/fhir+json");
      assertThat(res.getContentAsString()).contains("OperationOutcome", "dependency-unavailable");
      assertThat(refused("db_unavailable")).isEqualTo(before + 1);
    }
  }

  @Test
  @DisplayName(
      "TC-NFR-S2: only Spring/JDBC/transaction wrappers unwrap to 503; ShpException and"
          + " IllegalStateException wrapping overload keep their own handlers")
  void nestedExceptionUnwrappingIsRestrictedToSpringJdbcAndTransactionWrappers() throws Exception {
    double beforeDb = refused("db_unavailable");
    double beforeTimeout = refused("query_timeout");

    MockHttpServletResponse txCreate = call("/api/nested/cannot-create-tx");
    assertThat(txCreate.getStatus()).isEqualTo(503);
    assertThat(txCreate.getHeader("Retry-After")).isEqualTo("5");
    assertThat(txCreate.getContentAsString()).contains("dependency-unavailable");

    MockHttpServletResponse txSystem = call("/api/nested/tx-sql-transient");
    assertThat(txSystem.getStatus()).isEqualTo(503);
    assertThat(txSystem.getHeader("Retry-After")).isEqualTo("5");
    assertThat(txSystem.getContentAsString()).contains("dependency-unavailable");

    MockHttpServletResponse dataAccessTimeout = call("/api/nested/data-access-timeout");
    assertThat(dataAccessTimeout.getStatus()).isEqualTo(503);
    assertThat(dataAccessTimeout.getHeader("Retry-After")).isEqualTo("5");
    assertThat(dataAccessTimeout.getContentAsString()).contains("dependency-unavailable");

    assertThat(refused("db_unavailable")).isEqualTo(beforeDb + 2);
    assertThat(refused("query_timeout")).isEqualTo(beforeTimeout + 1);

    MockHttpServletResponse shpWrappingTimeout = call("/api/nested/shp-wrapping-timeout");
    assertThat(shpWrappingTimeout.getStatus()).isEqualTo(403);
    assertThat(shpWrappingTimeout.getHeader("Retry-After")).isNull();
    assertThat(shpWrappingTimeout.getContentAsString()).contains("forbidden");

    MockHttpServletResponse shpWrappingConn = call("/api/nested/shp-wrapping-conn");
    assertThat(shpWrappingConn.getStatus()).isEqualTo(403);
    assertThat(shpWrappingConn.getHeader("Retry-After")).isNull();
    assertThat(shpWrappingConn.getContentAsString()).contains("forbidden");

    MockHttpServletResponse iseWrappingTimeout = call("/api/nested/ise-wrapping-timeout");
    assertThat(iseWrappingTimeout.getStatus()).isEqualTo(500);
    assertThat(iseWrappingTimeout.getHeader("Retry-After")).isNull();
    assertThat(iseWrappingTimeout.getContentAsString()).contains("internal-error");

    MockHttpServletResponse iseWrappingConn = call("/api/nested/ise-wrapping-conn");
    assertThat(iseWrappingConn.getStatus()).isEqualTo(500);
    assertThat(iseWrappingConn.getHeader("Retry-After")).isNull();
    assertThat(iseWrappingConn.getContentAsString()).contains("internal-error");

    assertThat(refused("db_unavailable")).isEqualTo(beforeDb + 2);
    assertThat(refused("query_timeout")).isEqualTo(beforeTimeout + 1);
  }

  @Test
  @DisplayName("TC-NFR-S2: warning log is rate-limited under overload burst")
  void warningLogIsRateLimited() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(OverloadResponder.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      // Advance well past any prior test's warn window so the first call here emits a fresh WARN.
      clock.advance(Duration.ofSeconds(60));
      for (int i = 0; i < 4; i++) {
        MockHttpServletResponse res = call("/api/timeout");
        assertThat(res.getStatus()).isEqualTo(503);
      }

      List<ILoggingEvent> firstBurst =
          appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
      assertThat(firstBurst).hasSize(1);

      clock.advance(Duration.ofSeconds(10));
      MockHttpServletResponse afterWindow = call("/api/timeout");
      assertThat(afterWindow.getStatus()).isEqualTo(503);

      List<ILoggingEvent> afterAdvance =
          appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
      assertThat(afterAdvance).hasSize(2);
      assertThat(afterAdvance.get(1).getFormattedMessage())
          .contains("3 similar warnings suppressed");
    } finally {
      logger.detachAppender(appender);
    }
  }

  // Mockito mock of generic ValueOperations<String, String> for Redis timeout simulation.
  @SuppressWarnings("unchecked")
  private static ObjectProvider<StringRedisTemplate> redisProviderThrowingTimeout() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    when(values.multiGet(anyList())).thenThrow(new QueryTimeoutException("Redis timed out"));
    return new ObjectProvider<>() {
      @Override
      public StringRedisTemplate getObject() {
        return redis;
      }

      @Override
      public StringRedisTemplate getObject(Object... args) {
        return redis;
      }

      @Override
      public StringRedisTemplate getIfAvailable() {
        return redis;
      }

      @Override
      public StringRedisTemplate getIfUnique() {
        return redis;
      }
    };
  }

  private static MockHttpServletResponse call(String path) throws Exception {
    return mvc.perform(get(path).header("Accept-Language", "en")).andReturn().getResponse();
  }

  private static double refused(String reason) {
    return context
        .getBean(MeterRegistry.class)
        .get("shp_requests_refused_total")
        .tag("reason", reason)
        .counter()
        .count();
  }

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    void advance(Duration delta) {
      current.updateAndGet(t -> t.plus(delta));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableWebMvc
  @Import({OverloadConfig.class, ShpExceptionHandler.class, Endpoints.class})
  static class TestApp {
    @Bean
    MeterRegistry meters() {
      return new SimpleMeterRegistry();
    }

    @Bean
    Clock clock() {
      return clock;
    }
  }

  @RestController
  static class Endpoints {
    @GetMapping("/fhir/query")
    int query() {
      return JdbcClient.create(pool).sql("SELECT 1").query(Integer.class).single();
    }

    @GetMapping("/fhir/slots-cached")
    List<SlotRecord> slotsCached() {
      Instant now = Instant.parse("2026-12-25T00:00:00Z");
      SlotSearchCriteria criteria =
          new SlotSearchCriteria(
              Set.of("free"),
              "cardiology",
              null,
              null,
              now,
              now.plus(Duration.ofDays(1)),
              null,
              null,
              21);
      return failingRedisCache.search(criteria, false, false, now);
    }

    @GetMapping("/api/transaction")
    void transaction() {
      new TransactionTemplate(new DataSourceTransactionManager(pool))
          .executeWithoutResult(status -> {});
    }

    @GetMapping("/api/constraint")
    void constraint() {
      JdbcClient.create(pool).sql("INSERT INTO overload_items (id) VALUES (1)").update();
    }

    @GetMapping("/api/bug")
    void bug() {
      throw new IllegalStateException("bug");
    }

    @GetMapping("/api/forbidden")
    void forbidden() {
      throw new ShpException("forbidden");
    }

    @GetMapping("/api/timeout")
    void timeout() {
      throw new QueryTimeoutException("Redis command timed out");
    }

    @GetMapping("/api/nested/cannot-create-tx")
    void cannotCreateTx() {
      throw new CannotCreateTransactionException(
          "Could not open JDBC Connection", new SQLTransientConnectionException("pool exhausted"));
    }

    @GetMapping("/api/nested/tx-sql-transient")
    void txSqlTransient() {
      throw new TransactionSystemException(
          "Transaction failed",
          new SQLException("wrapper", new SQLTransientConnectionException("pool exhausted")));
    }

    @GetMapping("/api/nested/data-access-timeout")
    void dataAccessTimeout() {
      SQLException sql = new SQLException("cancelled");
      sql.initCause(new QueryTimeoutException("query timed out"));
      throw new UncategorizedSQLException("query", "SELECT 1", sql);
    }

    @GetMapping("/api/nested/shp-wrapping-timeout")
    void shpWrappingTimeout() {
      ShpException ex = new ShpException("forbidden");
      ex.initCause(new QueryTimeoutException("downstream timeout"));
      throw ex;
    }

    @GetMapping("/api/nested/shp-wrapping-conn")
    void shpWrappingConn() {
      ShpException ex = new ShpException("forbidden");
      ex.initCause(new CannotGetJdbcConnectionException("pool exhausted"));
      throw ex;
    }

    @GetMapping("/api/nested/ise-wrapping-timeout")
    void iseWrappingTimeout() {
      throw new IllegalStateException("bug", new QueryTimeoutException("query timed out"));
    }

    @GetMapping("/api/nested/ise-wrapping-conn")
    void iseWrappingConn() {
      throw new IllegalStateException("bug", new SQLTransientConnectionException("pool exhausted"));
    }
  }
}
