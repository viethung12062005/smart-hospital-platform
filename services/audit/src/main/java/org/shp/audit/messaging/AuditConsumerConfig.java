package org.shp.audit.messaging;

import com.azure.storage.blob.BlobContainerClient;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import java.time.Duration;
import java.util.function.Consumer;
import org.shp.audit.app.AuditBatchFlusher;
import org.shp.audit.app.AuditIntake;
import org.shp.audit.app.AuditSinkShipper;
import org.shp.audit.app.BreakGlassReviewService;
import org.shp.audit.app.PatientAccessLogBackfill;
import org.shp.audit.app.PatientAccessLogRepairJob;
import org.shp.audit.app.PatientAccessLogService;
import org.shp.audit.config.AuditBatchProperties;
import org.shp.audit.config.AuditBlobProperties;
import org.shp.audit.config.AuditSinkProperties;
import org.shp.audit.infra.AuditSink;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.WormAuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.messaging.Message;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Audit pipeline (05-storage-audit-blob §1.2, 13-events E11): the consumer validates each {@code
 * shp.audit.recorded.v1} event against its schema, deduplicates by eventId through the inbox and
 * spools the record in the same transaction; a timer writes the spooled records to the WORM log in
 * batches of at most 5,000 records or 60 seconds.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(AuditBatchProperties.class)
class AuditConsumerConfig {

  private static final Duration BACKFILL_RETRY = Duration.ofMinutes(5);
  private static final Duration REPAIR_INTERVAL = Duration.ofSeconds(5);
  private static final Logger log = LoggerFactory.getLogger(AuditConsumerConfig.class);

  // Indexes first: the listener and the flush job use the spool as soon as the context starts.
  @Bean(initMethod = "ensureCollections")
  AuditSpool auditSpool(MongoTemplate mongo, Clock clock) {
    return new AuditSpool(mongo, clock);
  }

  @Bean
  AuditIntake auditIntake(
      AuditSpool spool,
      AuditBlobProperties blob,
      BreakGlassReviewService reviews,
      PatientAccessLogService accessLog) {
    return new AuditIntake(spool, blob.instance(), reviews, accessLog);
  }

  @Bean
  AuditBatchConsumer auditBatchConsumer(
      OpenTelemetry telemetry,
      MongoTemplate mongo,
      TransactionTemplate tx,
      Clock clock,
      AuditIntake intake,
      @Value("${spring.cloud.stream.default.consumer.max-attempts:5}") int maxAttempts) {
    return new AuditBatchConsumer(
        telemetry, mongo, tx, clock, intake, maxAttempts, Duration.ofSeconds(1));
  }

  /** Bound to {@code shp-events} in batch mode (application.yml). */
  @Bean
  Consumer<Message<Object>> auditEvents(AuditBatchConsumer consumer) {
    return consumer::receive;
  }

  /** One message through the same code, not bound: a failure is thrown to the caller. */
  @Bean
  Consumer<Message<byte[]>> auditEvent(AuditBatchConsumer consumer) {
    return consumer::receiveOne;
  }

  @Bean
  PatientAccessLogBackfill patientAccessLogBackfill(
      MongoTemplate mongo,
      PatientAccessLogService accessLog,
      AuditBlobProperties blob,
      @Qualifier("auditContainerClient") ObjectProvider<BlobContainerClient> container,
      @Value("${shp.patient-access-log.backfill-run-id:initial}") String runId,
      Clock clock) {
    // The container client is resolved inside run(): creating it may call the storage account.
    return new PatientAccessLogBackfill(
        mongo, accessLog, blob.configured() ? container::getObject : null, runId, clock);
  }

  @Bean
  PatientAccessLogRepairJob patientAccessLogRepairJob(PatientAccessLogService accessLog) {
    return new PatientAccessLogRepairJob(accessLog, REPAIR_INTERVAL);
  }

  @Bean
  ApplicationRunner auditCollections(
      AuditBlobProperties blob,
      MongoBreakGlassReviewStore reviews,
      MongoPatientAccessLogStore accessLogStore,
      PatientAccessLogBackfill backfill,
      PatientAccessLogRepairJob repair,
      @Value("${shp.patient-access-log.backfill-enabled:false}") boolean backfillEnabled) {
    return args -> {
      reviews.ensureCollections();
      accessLogStore.ensureCollections();
      repair.start();
      if (!blob.configured()) {
        log.warn(
            "Audit blob storage is not configured: records are kept in the spool but no batch is"
                + " written to the WORM log");
      }
      if (backfillEnabled) {
        Thread.ofVirtual().name("patient-access-log-backfill").start(() -> runBackfill(backfill));
      }
    };
  }

  /** Until the run is finished, by this replica or another one; readiness never waits for it. */
  private static void runBackfill(PatientAccessLogBackfill backfill) {
    try {
      while (true) {
        try {
          var result = backfill.run();
          log.info("Patient access log backfill: {}", result);
          if (result.finished()) {
            return;
          }
        } catch (RuntimeException e) {
          log.warn(
              "Patient access log backfill failed, will retry: {}", e.getClass().getSimpleName());
        }
        Thread.sleep(BACKFILL_RETRY);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Bean
  AuditFlushJob auditFlushJob(
      AuditSpool spool,
      ObjectProvider<WormAuditLog> worm,
      ObjectProvider<AuditSink> sink,
      AuditSinkProperties sinkProps,
      AuditBlobProperties blob,
      AuditBatchProperties batch,
      Clock clock) {
    return new AuditFlushJob(spool, worm, sink, sinkProps, blob, batch, clock);
  }

  /** Checks every {@code poll-interval} whether a batch is due. */
  static class AuditFlushJob {
    private final AuditSpool spool;
    private final ObjectProvider<WormAuditLog> worm;
    private final ObjectProvider<AuditSink> sink;
    private final AuditSinkProperties sinkProps;
    private final AuditBlobProperties blob;
    private final AuditBatchProperties batch;
    private final Clock clock;
    private AuditBatchFlusher flusher;
    private AuditSinkShipper shipper;

    AuditFlushJob(
        AuditSpool spool,
        ObjectProvider<WormAuditLog> worm,
        ObjectProvider<AuditSink> sink,
        AuditSinkProperties sinkProps,
        AuditBlobProperties blob,
        AuditBatchProperties batch,
        Clock clock) {
      this.spool = spool;
      this.worm = worm;
      this.sink = sink;
      this.sinkProps = sinkProps;
      this.blob = blob;
      this.batch = batch;
      this.clock = clock;
    }

    /** Ships new records to the query sink every poll interval (NFR-SEC5: queryable in 1 min). */
    @Scheduled(fixedDelayString = "${shp.audit-batch.poll-interval:1s}")
    void ship() {
      if (!sinkProps.enabled()) {
        return;
      }
      try {
        sinkShipper().shipDue();
      } catch (RuntimeException e) {
        // Nothing is marked shipped and the records stay in the spool: the next run retries.
        log.error("Audit sink shipping failed, will retry: {}", e.toString());
      }
    }

    private AuditSinkShipper sinkShipper() {
      if (shipper == null) {
        shipper =
            new AuditSinkShipper(spool, sink.getObject(), blob.instance(), batch.maxRecords());
      }
      return shipper;
    }

    @Scheduled(fixedDelayString = "${shp.audit-batch.poll-interval:1s}")
    void run() {
      if (!blob.configured()) {
        return;
      }
      try {
        if (flusher == null) {
          flusher =
              new AuditBatchFlusher(
                  spool,
                  worm.getObject(),
                  blob.instance(),
                  batch.maxRecords(),
                  batch.maxAge(),
                  clock,
                  sinkProps.enabled() ? sinkShipper() : null);
        }
        flusher
            .flushIfDue()
            .ifPresent(
                r -> log.info("Audit batch {} written ({} records)", r.blobName(), r.count()));
      } catch (RuntimeException e) {
        // Records stay in the spool and the flush plan is kept: the next run retries the same
        // batch.
        log.error("Audit batch write failed, will retry: {}", e.toString());
      }
    }
  }
}
