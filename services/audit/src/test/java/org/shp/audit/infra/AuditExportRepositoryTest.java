package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.audit.domain.AuditExportStatus;
import org.shp.web.errors.ShpException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
class AuditExportRepositoryTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");

  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final AuditExportRequest REQUEST =
      new AuditExportRequest(
          NOW.minus(Duration.ofDays(366)), NOW, null, "csv", "Synthetic regulatory report");

  private static MongoClient client;

  private MongoTemplate mongo;

  private AuditExportRepository repository;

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
  void reset() {

    mongo = new MongoTemplate(client, "audit_export_test");

    repository = new AuditExportRepository(mongo, CLOCK);

    repository.ensureCollections();

    mongo.remove(new Query(), AuditExportRepository.COLLECTION);
  }

  @Test
  void createsPendingJobWithValidatedRequest() {

    var job = repository.create("synthetic-dpo", REQUEST, false);

    assertThat(job.id()).isNotBlank();
    assertThat(job.owner()).isEqualTo("synthetic-dpo");
    assertThat(job.request()).isEqualTo(REQUEST);
    assertThat(job.status()).isEqualTo(AuditExportStatus.PENDING);
    assertThat(job.createdAt()).isEqualTo(NOW);
    assertThat(job.hideReason()).isFalse();
  }

  @Test
  void preservesRestrictedView() {

    var job = repository.create("synthetic-admin", REQUEST, true);

    var found = repository.findOwned(job.id(), "synthetic-admin").orElseThrow();

    assertThat(found.hideReason()).isTrue();
  }

  @Test
  void ownerCanFindOwnExport() {

    var job = repository.create("synthetic-dpo", REQUEST, false);

    assertThat(repository.findOwned(job.id(), "synthetic-dpo")).contains(job);
  }

  @Test
  void anotherUserCannotFindExport() {

    var job = repository.create("synthetic-dpo", REQUEST, false);

    assertThat(repository.findOwned(job.id(), "another-user")).isEmpty();
  }

  @Test
  void unknownExportIsNotFound() {

    assertThat(repository.findOwned("unknown", "synthetic-dpo")).isEmpty();
  }

  @Test
  void allowsThreeActiveExportsButRejectsFourth() {

    for (int i = 0; i < 3; i++) {
      repository.create("synthetic-dpo", REQUEST, false);
    }

    assertThatThrownBy(() -> repository.create("synthetic-dpo", REQUEST, false))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void quotaIsIndependentForEachUser() {

    for (int i = 0; i < 3; i++) {
      repository.create("user-a", REQUEST, false);
      repository.create("user-b", REQUEST, true);
    }

    assertThat(mongo.count(new Query(), AuditExportRepository.COLLECTION)).isEqualTo(6);
  }

  @Test
  void runningJobStillConsumesItsSlot() {

    for (int i = 0; i < 3; i++) {
      repository.create("synthetic-dpo", REQUEST, false);
    }

    repository.claimNext().orElseThrow();

    assertThatThrownBy(() -> repository.create("synthetic-dpo", REQUEST, false))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void claimsPendingJobOnlyOnce() {

    var created = repository.create("synthetic-dpo", REQUEST, false);

    var claimed = repository.claimNext().orElseThrow();

    assertThat(claimed.id()).isEqualTo(created.id());
    assertThat(claimed.status()).isEqualTo(AuditExportStatus.RUNNING);
    assertThat(claimed.startedAt()).isEqualTo(NOW);

    assertThat(repository.claimNext()).isEmpty();
  }

  @Test
  void returnsEmptyWhenThereIsNoPendingJob() {

    assertThat(repository.claimNext()).isEmpty();
  }

  @Test
  void completionReleasesSlot() {

    for (int i = 0; i < 3; i++) {
      repository.create("synthetic-dpo", REQUEST, false);
    }

    var claimed = repository.claimNext().orElseThrow();

    assertThat(repository.complete(claimed.id(), claimed.id() + ".csv", 100)).isTrue();

    var completed = repository.findOwned(claimed.id(), claimed.owner()).orElseThrow();

    assertThat(completed.status()).isEqualTo(AuditExportStatus.COMPLETED);

    assertThat(completed.rowCount()).isEqualTo(100L);
    assertThat(completed.completedAt()).isEqualTo(NOW);
    assertThat(completed.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(24)));

    assertThat(repository.create("synthetic-dpo", REQUEST, false)).isNotNull();
  }

  @Test
  void failureReleasesSlot() {

    for (int i = 0; i < 3; i++) {
      repository.create("synthetic-dpo", REQUEST, false);
    }

    var claimed = repository.claimNext().orElseThrow();

    assertThat(repository.fail(claimed.id(), "dependency-unavailable")).isTrue();

    var failed = repository.findOwned(claimed.id(), claimed.owner()).orElseThrow();

    assertThat(failed.status()).isEqualTo(AuditExportStatus.FAILED);
    assertThat(failed.errorCode()).isEqualTo("dependency-unavailable");

    assertThat(repository.create("synthetic-dpo", REQUEST, false)).isNotNull();
  }

  @Test
  void cannotCompletePendingJob() {

    var job = repository.create("synthetic-dpo", REQUEST, false);

    assertThat(repository.complete(job.id(), "report.csv", 0)).isFalse();
  }

  @Test
  void cannotOverwriteCompletedJob() {

    repository.create("synthetic-dpo", REQUEST, false);

    var job = repository.claimNext().orElseThrow();

    assertThat(repository.complete(job.id(), "report.csv", 1)).isTrue();

    assertThat(repository.fail(job.id(), "internal-error")).isFalse();

    assertThat(repository.complete(job.id(), "another.csv", 2)).isFalse();
  }

  @Test
  void rejectsInvalidCompletionData() {

    assertThatThrownBy(() -> repository.complete("id", null, 0))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> repository.complete("id", "report.csv", -1))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> repository.complete("id", "report.csv", 100_001))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnsafeErrorCodes() {

    assertThatThrownBy(() -> repository.fail("id", "unsafe error message"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void completedExportExpiresAfter24Hours() {

    repository.create("synthetic-dpo", REQUEST, false);

    var job = repository.claimNext().orElseThrow();

    repository.complete(job.id(), "report.csv", 10);

    assertThat(repository.findExpired()).isEmpty();
    assertThat(repository.markExpired(job.id())).isFalse();

    var later =
        new AuditExportRepository(
            mongo, Clock.fixed(NOW.plus(Duration.ofHours(24)), ZoneOffset.UTC));

    assertThat(later.findExpired()).isPresent();

    assertThat(later.markExpired(job.id())).isTrue();

    var expired = later.findOwned(job.id(), job.owner()).orElseThrow();

    assertThat(expired.status()).isEqualTo(AuditExportStatus.EXPIRED);
    assertThat(expired.blobName()).isNull();

    assertThat(later.findExpired()).isEmpty();
  }

  @Test
  void concurrentRequestsAcrossRepositoriesNeverExceedThree() throws Exception {

    int requests = 12;

    CountDownLatch start = new CountDownLatch(1);

    List<Callable<Boolean>> calls = new ArrayList<>();

    for (int i = 0; i < requests; i++) {

      calls.add(() -> {

        // A separate repository instance simulates another replica.
        var replica = new AuditExportRepository(mongo, CLOCK);

        start.await();

        try {
          replica.create("synthetic-dpo", REQUEST, false);
          return true;
        } catch (ShpException e) {
          return false;
        }
      });
    }

    try (var pool = Executors.newFixedThreadPool(requests)) {

      var futures = calls.stream().map(pool::submit).toList();

      start.countDown();

      int accepted = 0;

      for (var future : futures) {
        if (future.get(20, TimeUnit.SECONDS)) {
          accepted++;
        }
      }

      assertThat(accepted).isEqualTo(3);
    }

    assertThat(mongo.count(new Query(), AuditExportRepository.COLLECTION)).isEqualTo(3);
  }

  @Test
  void concurrentWorkersCannotClaimTheSameJob() throws Exception {

    repository.create("synthetic-dpo", REQUEST, false);

    try (var pool = Executors.newFixedThreadPool(4)) {

      List<Callable<Boolean>> calls =
          List.of(
              () -> repository.claimNext().isPresent(),
              () -> repository.claimNext().isPresent(),
              () -> repository.claimNext().isPresent(),
              () -> repository.claimNext().isPresent());

      var futures = pool.invokeAll(calls);

      int claimed = 0;

      for (var future : futures) {
        if (future.get()) {
          claimed++;
        }
      }

      assertThat(claimed).isEqualTo(1);
    }
  }

  @Test
  void abandonedJobReleasesItsSlot() {

    for (int i = 0; i < 3; i++) {
      repository.create("synthetic-dpo", REQUEST, false);
    }

    var running = repository.claimNext().orElseThrow();

    var later =
        new AuditExportRepository(
            mongo, Clock.fixed(NOW.plus(Duration.ofMinutes(31)), ZoneOffset.UTC));

    assertThat(later.recoverAbandoned(NOW.plus(Duration.ofMinutes(1)))).isEqualTo(1);

    var recovered = later.findOwned(running.id(), running.owner()).orElseThrow();

    assertThat(recovered.status()).isEqualTo(AuditExportStatus.FAILED);

    assertThat(recovered.errorCode()).isEqualTo("dependency-unavailable");

    assertThat(later.create("synthetic-dpo", REQUEST, false)).isNotNull();

    assertThat(repository.complete(running.id(), "stale.csv", 1)).isFalse();
  }

  @Test
  void recoveryDoesNotFailRecentlyStartedJob() {

    repository.create("synthetic-dpo", REQUEST, false);

    var running = repository.claimNext().orElseThrow();

    assertThat(repository.recoverAbandoned(NOW.minus(Duration.ofMinutes(30)))).isZero();

    assertThat(repository.findOwned(running.id(), running.owner()).orElseThrow().status())
        .isEqualTo(AuditExportStatus.RUNNING);
  }

  @Test
  void recoveryDoesNotFailPendingJobs() {

    repository.create("synthetic-dpo", REQUEST, false);

    assertThat(repository.recoverAbandoned(NOW.plus(Duration.ofHours(1)))).isZero();

    assertThat(repository.claimNext()).isPresent();
  }

  @Test
  void failedJobsRemainAvailableUntilCleanupSucceeds() {

    repository.create("synthetic-dpo", REQUEST, false);

    var job = repository.claimNext().orElseThrow();

    assertThat(repository.fail(job.id(), "dependency-unavailable")).isTrue();

    assertThat(repository.findFailedForCleanup()).isPresent();

    assertThat(repository.markFailedCleaned(job.id())).isTrue();

    assertThat(repository.findFailedForCleanup()).isEmpty();

    assertThat(repository.findOwned(job.id(), job.owner()).orElseThrow().status())
        .isEqualTo(AuditExportStatus.FAILED);
  }
}
