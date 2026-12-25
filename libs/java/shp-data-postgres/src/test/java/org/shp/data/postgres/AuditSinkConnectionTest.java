package org.shp.data.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** How the audit write uses the connection pool: cost, durability and failure behaviour. */
class AuditSinkConnectionTest extends PostgresTestBase {
  private final List<HikariDataSource> pools = new ArrayList<>();
  private final AtomicInteger commits = new AtomicInteger();

  @AfterEach
  void close() {
    pools.forEach(HikariDataSource::close);
    JDBC.sql("ALTER TABLE outbox DROP CONSTRAINT IF EXISTS reject_all").update();
  }

  @Test
  void writeOutsideATransactionIsOneAutocommitInsert() {
    var f = fixture(2, true);

    f.sink.emit(record());

    assertThat(commits).hasValue(0);
    assertThat(outboxRows()).isEqualTo(1);
  }

  @Test
  void writeInsideARolledBackTransactionKeepsOnlyTheAuditRecord() {
    var f = fixture(2, true);

    f.tx.executeWithoutResult(s -> {
      f.jdbc.sql("INSERT INTO thing VALUES (gen_random_uuid(), 'business')").update();
      f.sink.emit(record());
      s.setRollbackOnly();
    });

    assertThat(count("SELECT count(*) FROM thing")).isZero();
    assertThat(outboxRows()).isEqualTo(1);
  }

  @Test
  void poolWithoutAutocommitStillCommitsTheRecord() {
    var f = fixture(1, false);

    f.sink.emit(record());
    f.sink.emit(record());

    assertThat(commits).hasValue(2);
    assertThat(outboxRows()).isEqualTo(2);
  }

  @Test
  void failedWriteThrowsAndStoresNothing() {
    var f = fixture(1, true);
    JDBC.sql("ALTER TABLE outbox ADD CONSTRAINT reject_all CHECK (false)").update();

    assertThatThrownBy(() -> f.sink.emit(record())).isInstanceOf(DataAccessException.class);

    assertThat(outboxRows()).isZero();
  }

  @Test
  void concurrentWritesNeedOnlyOneConnectionEach() throws Exception {
    var f = fixture(1, true);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var writes = new ArrayList<Future<?>>();
      for (int i = 0; i < 50; i++) {
        writes.add(executor.submit(() -> f.sink.emit(record())));
      }
      for (var write : writes) {
        write.get(30, TimeUnit.SECONDS);
      }
    }

    assertThat(outboxRows()).isEqualTo(50);
  }

  private static long outboxRows() {
    return count("SELECT count(*) FROM outbox WHERE event_type = 'shp.audit.recorded.v1'");
  }

  private record Fixture(PostgresOutboxAuditSink sink, TransactionTemplate tx, JdbcClient jdbc) {}

  private Fixture fixture(int poolSize, boolean autoCommit) {
    var config = new HikariConfig();
    config.setJdbcUrl(PG.getJdbcUrl());
    config.setUsername(PG.getUsername());
    config.setPassword(PG.getPassword());
    config.setMaximumPoolSize(poolSize);
    config.setAutoCommit(autoCommit);
    config.setConnectionTimeout(5_000);
    var pool = new HikariDataSource(config);
    pools.add(pool);
    var ds = countingCommits(pool);
    var jdbc = JdbcClient.create(ds);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    var sink = new PostgresOutboxAuditSink(new PostgresOutbox(jdbc), tx, Clock.systemUTC());
    return new Fixture(sink, tx, jdbc);
  }

  private DataSource countingCommits(DataSource target) {
    return new DelegatingDataSource(target) {
      @Override
      public Connection getConnection() throws java.sql.SQLException {
        var connection = super.getConnection();
        return (Connection)
            Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                  if ("commit".equals(method.getName())) {
                    commits.incrementAndGet();
                  }
                  try {
                    return method.invoke(connection, args);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
      }
    };
  }

  private static AuditRecord record() {
    return AuditRecordBuilder.build(
        Clock.systemUTC(),
        "scheduling",
        "read",
        "success",
        new AuditRecord.Actor("s", "patient", null),
        "Slot",
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
