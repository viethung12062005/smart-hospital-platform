package org.shp.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** SCH-32: V006 alters a table that the running relay holds locks on. */
@Testcontainers
class SchedulingMigrationV006Test {

  private static final String INSERT =
      "INSERT INTO scheduling.outbox (id, event_type, subject, payload, occurred_at)"
          + " VALUES (gen_random_uuid(), 'shp.test.v1', 'S/1', '{}'::jsonb, now())";

  @Container
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  @Test
  void givesUpOnAHeldLockSoThatInsertsGoOnAndSucceedsLater() throws Exception {
    var ds =
        new SimpleDriverDataSource(
            new org.postgresql.Driver(), DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    var config =
        Flyway.configure()
            .dataSource(ds)
            .defaultSchema("public")
            .locations("classpath:db/migration", "classpath:db/shp-messaging/postgres");
    config.target("005").load().migrate();
    var latest = config.target("latest").load();
    var jdbc = JdbcClient.create(ds);

    try (Connection relay = ds.getConnection()) {
      relay.setAutoCommit(false);
      execute(relay, "LOCK TABLE scheduling.outbox IN ROW EXCLUSIVE MODE");

      var migration = CompletableFuture.supplyAsync(latest::migrate);
      awaitLockWaiter(jdbc);
      var insert = CompletableFuture.supplyAsync(() -> jdbc.sql(INSERT).update());

      // Both finish while the relay still holds its lock.
      assertThat(insert.get(15, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(migration)
          .failsWithin(15, TimeUnit.SECONDS)
          .withThrowableThat()
          .havingRootCause()
          .withMessageContaining("lock timeout");
      relay.rollback();
    }

    assertThat(latest.migrate().success).isTrue();
    assertThat(latest.info().current().getVersion().getVersion()).isEqualTo("006");
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void awaitLockWaiter(JdbcClient jdbc) throws InterruptedException {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (jdbc.sql(
                "SELECT count(*) FROM pg_locks WHERE NOT granted AND mode = 'AccessExclusiveLock'")
            .query(Long.class)
            .single()
        == 0) {
      assertThat(System.nanoTime()).as("ALTER TABLE waits for the lock").isLessThan(deadline);
      Thread.sleep(10);
    }
  }
}
