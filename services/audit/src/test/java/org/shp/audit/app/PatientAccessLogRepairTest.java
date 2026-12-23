package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.data.mongo.MongoInbox;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.json.JsonMapper;

/** A projection that fails after the audit commit is repaired without operator action. */
@Testcontainers
class PatientAccessLogRepairTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final Instant NOW = Instant.parse("2026-12-22T09:00:00Z");
  private static final Instant LATER = NOW.plusSeconds(60);
  private static final String INSTANCE = "audit-0";

  private static MongoClient client;

  private final Set<String> failing = new HashSet<>();
  private MongoTemplate mongo;
  private MongoInbox inbox;
  private MongoPatientAccessLogStore store;
  private AuditSpool spool;
  private AuditIntake intake;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
  }

  @AfterAll
  static void close() {
    if (client != null) {
      client.close();
    }
  }

  @BeforeEach
  void setUp() {
    var factory = new SimpleMongoClientDatabaseFactory(client, "audit_repair_test");
    mongo = new MongoTemplate(factory);
    mongo.getDb().drop();
    mongo.createCollection(MongoMessaging.INBOX);
    MongoMessaging.ensureIndexes(mongo, MongoMessaging.Store.INBOX);
    var tx = new TransactionTemplate(new MongoTransactionManager(factory));
    inbox = new MongoInbox(mongo, tx, at(NOW));
    spool = new AuditSpool(mongo, at(NOW));
    spool.ensureCollections();
    store =
        new MongoPatientAccessLogStore(mongo) {
          @Override
          public boolean add(PatientAccessLogEntry entry) {
            if (failing.contains(entry.eventId())) {
              throw new DataAccessResourceFailureException("simulated stepdown");
            }
            return super.add(entry);
          }
        };
    store.ensureCollections();
    intake = new AuditIntake(spool, INSTANCE, mock(BreakGlassReviewService.class), service(NOW));
  }

  @Test
  void aFailedProjectionIsRepairedEvenAfterItsRecordLeftTheSpool() {
    failing.add("ev-1");
    assertThat(receive("ev-1", "doctor")).isTrue();
    assertThat(spool.count(INSTANCE)).isEqualTo(1);
    assertThat(projected()).isZero();
    assertThat(pending()).isEqualTo(1);

    // The WORM flush removes the record from the spool whatever the projection does.
    mongo.remove(new Query(), AuditSpool.SPOOL);
    failing.clear();

    assertThat(service(NOW).repairDue()).isZero(); // not due yet
    assertThat(service(LATER).repairDue()).isEqualTo(1);
    assertThat(projected()).isEqualTo(1);
    assertThat(pending()).isZero();
    assertThat(service(LATER).repairDue()).isZero();
  }

  @Test
  void onlyRecordsOfThePatientAccessLogWaitAndASuccessLeavesNothingPending() {
    receive("ev-1", "doctor");
    assertThat(projected()).isEqualTo(1);
    assertThat(pending()).isZero();

    failing.add("ev-2");
    receive("ev-2", "admin");
    assertThat(pending()).isZero();
  }

  @Test
  void aRolledBackIntakeLeavesNothingPending() {
    CloudEvent event = event("ev-1", "doctor");
    Runnable failAfterIntake =
        () -> {
          intake.onRecorded(event);
          throw new IllegalStateException("simulated failure before the commit");
        };

    assertThatThrownBy(() -> intake.handleOnce(inbox::handleOnce, "audit", event, failAfterIntake))
        .isInstanceOf(IllegalStateException.class);

    assertThat(pending()).isZero();
    assertThat(spool.count(INSTANCE)).isZero();
    assertThat(projected()).isZero();
  }

  @Test
  void aRecordSpooledBeforeTheRepairExistedIsNeverRetried() {
    spool.add("ev-old", INSTANCE, "{\"eventId\":\"ev-old\"}");
    assertThat(service(LATER).repairDue()).isZero();
    assertThat(pending()).isZero();
    assertThat(spool.count(INSTANCE)).isEqualTo(1);
  }

  @Test
  void aFailingEntryIsPostponedAndDoesNotHoldUpTheOthers() {
    store.addPending(entry("ev-bad"), NOW);
    store.addPending(entry("ev-good"), NOW.plusSeconds(1));
    failing.add("ev-bad");

    assertThat(service(LATER).repairDue()).isZero();
    assertThat(service(LATER).repairDue()).isEqualTo(1);
    assertThat(service(LATER).repairDue()).isZero(); // ev-bad waits for its next attempt
    var waiting = store.duePending(LATER.plus(PatientAccessLogService.REPAIR_DELAY), 10);
    assertThat(waiting).hasSize(1);
    assertThat(waiting.get(0).entry()).isEqualTo(entry("ev-bad"));
    assertThat(waiting.get(0).attempts()).isEqualTo(1);

    failing.clear();
    assertThat(service(LATER.plus(Duration.ofMinutes(5))).repairDue()).isEqualTo(1);
    assertThat(pending()).isZero();
  }

  @Test
  void onePassHandlesALimitedNumberOfEntries() {
    int limit = PatientAccessLogService.REPAIR_LIMIT;
    for (int i = 0; i <= limit; i++) {
      store.addPending(entry("ev-" + i), NOW);
    }
    assertThat(service(LATER).repairDue()).isEqualTo(limit);
    assertThat(service(LATER).repairDue()).isEqualTo(1);
    assertThat(projected()).isEqualTo(limit + 1L);
  }

  private boolean receive(String eventId, String role) {
    CloudEvent event = event(eventId, role);
    return intake.handleOnce(inbox::handleOnce, "audit", event, () -> intake.onRecorded(event));
  }

  private PatientAccessLogService service(Instant now) {
    return new PatientAccessLogService(
        store, new MongoBreakGlassReviewStore(mongo), id -> Optional.empty(), at(now));
  }

  private long projected() {
    return mongo.count(new Query(), MongoPatientAccessLogStore.COLLECTION);
  }

  private long pending() {
    return mongo.count(new Query(), MongoPatientAccessLogStore.PENDING_COLLECTION);
  }

  private static Clock at(Instant now) {
    return Clock.fixed(now, ZoneOffset.UTC);
  }

  private static PatientAccessLogEntry entry(String eventId) {
    return new PatientAccessLogEntry(
        eventId, "p1", NOW, "doctor", "Practitioner/d1", "read", "TREAT", false);
  }

  private static CloudEvent event(String eventId, String role) {
    CloudEvent base = CloudEvents.parse(AuditEvents.json(UUID.randomUUID()));
    var data =
        JsonMapper.builder()
            .build()
            .readTree(
                """
                {"eventId":"%s","occurredAt":"2026-12-22T08:00:00Z","action":"read",
                 "outcome":"success","patientId":"p1",
                 "actor":{"role":"%s","fhirUser":"Practitioner/d1"}}
                """
                    .formatted(eventId, role));
    return new CloudEvent(
        base.specVersion(),
        eventId,
        base.source(),
        base.type(),
        base.subject(),
        base.time(),
        base.dataContentType(),
        base.dataSchema(),
        base.traceParent(),
        data);
  }
}
