package org.shp.data.postgres;

import java.sql.SQLException;
import java.time.Clock;
import javax.sql.DataSource;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditSink;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Write the audit record as an E11 event to the outbox in its OWN transaction (REQUIRES_NEW): the
 * audit of one access is still stored even when the business transaction rolls back, and is not
 * lost when the bus fails (the relay publishes it later).
 *
 * <p>With no transaction on the thread (the usual case: the interceptor writes after the handler)
 * that own transaction is a single autocommit INSERT, which saves the separate COMMIT round trip.
 */
public final class PostgresOutboxAuditSink implements AuditSink {
  private final PostgresOutbox outbox;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final DataSource dataSource;
  private volatile Boolean poolAutoCommits;

  public PostgresOutboxAuditSink(PostgresOutbox outbox, TransactionTemplate tx, Clock clock) {
    this.outbox = outbox;
    this.tx = new TransactionTemplate(tx.getTransactionManager());
    this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.dataSource =
        tx.getTransactionManager() instanceof DataSourceTransactionManager m
            ? m.getDataSource()
            : null;
  }

  @Override
  public void emit(AuditRecord record) {
    var event = record.toCloudEvent(clock);
    if (canAutoCommit()) {
      outbox.insert(event);
    } else {
      tx.executeWithoutResult(s -> outbox.add(event));
    }
  }

  private boolean canAutoCommit() {
    return dataSource != null
        && !TransactionSynchronizationManager.isSynchronizationActive()
        && !TransactionSynchronizationManager.hasResource(dataSource)
        && poolAutoCommits();
  }

  /** A pool setting, so read once. Without autocommit a bare INSERT would be rolled back. */
  private boolean poolAutoCommits() {
    Boolean known = poolAutoCommits;
    if (known == null) {
      try (var connection = dataSource.getConnection()) {
        known = connection.getAutoCommit();
      } catch (SQLException e) {
        throw new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection", e);
      }
      poolAutoCommits = known;
    }
    return known;
  }
}
