package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.domain.BreakGlassReview;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Testcontainers
class MongoBreakGlassReviewStoreTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final Instant NOW = Instant.parse("2026-12-12T15:00:00Z");

  @Autowired MongoBreakGlassReviewStore store;
  @Autowired MongoTemplate mongo;

  @BeforeEach
  void cleanReviews() {
    mongo.remove(new Query(), MongoBreakGlassReviewStore.COLLECTION);
  }

  @Test
  void createsNewReview() {
    String id = newId();

    store.add(review(id, NOW));

    BreakGlassReview saved = store.find(id).orElseThrow();

    assertThat(saved.id()).isEqualTo(id);
    assertThat(saved.status()).isEqualTo("new");
    assertThat(saved.occurredAt()).isEqualTo(NOW);
    assertThat(saved.reason()).isEqualTo("Fake emergency reason");
    assertThat(saved.decision()).isNull();
    assertThat(saved.reviewedAt()).isNull();
  }

  @Test
  void duplicateEventDoesNotCreateSecondReview() {
    String id = newId();

    store.add(review(id, NOW));
    store.add(review(id, NOW));
    store.add(review(id, NOW));

    assertThat(count()).isEqualTo(1);
    assertThat(store.pending(100)).hasSize(1);
  }

  @Test
  void unknownReviewReturnsEmpty() {
    assertThat(store.find(newId())).isEmpty();
  }

  @Test
  void pendingReturnsOnlyNewReviews() {
    String first = newId();
    String second = newId();

    store.add(review(first, NOW));
    store.add(review(second, NOW));

    store.acknowledge(first, "justified", "Reviewed", "dpo-1", NOW.plusSeconds(10));

    assertThat(store.pending(100)).extracting(BreakGlassReview::id).containsExactly(second);
  }

  @Test
  void pendingOrdersReviewsByOccurredAt() {
    String older = newId();
    String newer = newId();
    String latest = newId();

    store.add(review(older, NOW.minusSeconds(60)));
    store.add(review(latest, NOW.plusSeconds(60)));
    store.add(review(newer, NOW));

    assertThat(store.pending(100))
        .extracting(BreakGlassReview::id)
        .containsExactly(latest, newer, older);
  }

  @Test
  void pendingRespectsLimit() {
    String first = newId();
    String second = newId();

    store.add(review(first, NOW));
    store.add(review(second, NOW.plusSeconds(1)));

    assertThat(store.pending(1)).extracting(BreakGlassReview::id).containsExactly(second);
  }

  @Test
  void acknowledgesReviewAtomically() {
    String id = newId();

    store.add(review(id, NOW));

    BreakGlassReview acknowledged =
        store
            .acknowledge(
                id, "justified", "Emergency access was appropriate", "dpo-1", NOW.plusSeconds(30))
            .orElseThrow();

    assertThat(acknowledged.status()).isEqualTo("acknowledged");
    assertThat(acknowledged.decision()).isEqualTo("justified");
    assertThat(acknowledged.note()).isEqualTo("Emergency access was appropriate");
    assertThat(acknowledged.reviewedBy()).isEqualTo("dpo-1");
    assertThat(acknowledged.reviewedAt()).isEqualTo(NOW.plusSeconds(30));

    assertThat(store.find(id)).contains(acknowledged);
    assertThat(store.pending(100)).isEmpty();
  }

  @Test
  void supportsUnjustifiedDecision() {
    String id = newId();

    store.add(review(id, NOW));

    var result =
        store
            .acknowledge(id, "unjustified", "Access was not justified", "dpo-2", NOW)
            .orElseThrow();

    assertThat(result.decision()).isEqualTo("unjustified");
    assertThat(result.status()).isEqualTo("acknowledged");
  }

  @Test
  void acknowledgedReviewCannotBeOverwritten() {
    String id = newId();

    store.add(review(id, NOW));

    var first = store.acknowledge(id, "justified", "First decision", "dpo-1", NOW);

    var second = store.acknowledge(id, "unjustified", "Second decision", "dpo-2", NOW);

    assertThat(first).isPresent();
    assertThat(second).isEmpty();
    assertThat(store.find(id)).isEqualTo(first);
  }

  @Test
  void redeliveryDoesNotResetAcknowledgedReview() {
    String id = newId();

    store.add(review(id, NOW));

    var original = store.acknowledge(id, "justified", "Reviewed", "dpo-1", NOW);

    store.add(review(id, NOW.plusSeconds(60)));

    assertThat(count()).isEqualTo(1);
    assertThat(store.find(id)).isEqualTo(original);
    assertThat(store.pending(100)).isEmpty();
  }

  @Test
  void cannotAcknowledgeUnknownReview() {
    assertThat(store.acknowledge(newId(), "justified", "Reviewed", "dpo-1", NOW)).isEmpty();
  }

  @Test
  void concurrentReviewsCannotOverwriteDecision() throws Exception {
    String id = newId();

    store.add(review(id, NOW));

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(() -> {
            ready.countDown();
            start.await();

            return store.acknowledge(id, "justified", "First decision", "dpo-1", NOW);
          });

      var second =
          executor.submit(() -> {
            ready.countDown();
            start.await();

            return store.acknowledge(id, "unjustified", "Second decision", "dpo-2", NOW);
          });

      boolean bothReady = ready.await(5, TimeUnit.SECONDS);
      start.countDown();
      assertThat(bothReady).isTrue();

      List<Optional<BreakGlassReview>> results =
          List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));

      List<BreakGlassReview> winners = results.stream().flatMap(Optional::stream).toList();

      assertThat(winners).hasSize(1);
      assertThat(store.find(id)).contains(winners.getFirst());
      assertThat(count()).isEqualTo(1);
    }
  }

  @Test
  void reviewCollectionHasNoTtlIndex() {
    store.ensureCollections();

    for (Document index :
        mongo.getCollection(MongoBreakGlassReviewStore.COLLECTION).listIndexes()) {

      assertThat(index.containsKey("expireAfterSeconds")).isFalse();
    }
  }

  private long count() {
    return mongo.count(new Query(), MongoBreakGlassReviewStore.COLLECTION);
  }

  private static String newId() {
    return UUID.randomUUID().toString();
  }

  private static BreakGlassReview review(String id, Instant occurredAt) {

    return new BreakGlassReview(
        id,
        "patient-demo",
        "doctor-demo",
        "Practitioner/doctor-demo",
        "Fake emergency reason",
        occurredAt,
        "new",
        null,
        null,
        null,
        null);
  }
}
