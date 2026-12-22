package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.IndexOperations;

/** Collection setup at startup, without MongoDB. */
class MongoPatientAccessLogStoreTest {

  private static final String PENDING = MongoPatientAccessLogStore.PENDING_COLLECTION;

  private final MongoTemplate mongo = mock(MongoTemplate.class);
  private final IndexOperations pendingIndexes = mock(IndexOperations.class);
  private final MongoPatientAccessLogStore store = new MongoPatientAccessLogStore(mongo);

  @BeforeEach
  void setUp() {
    when(mongo.indexOps(anyString())).thenReturn(mock(IndexOperations.class));
    when(mongo.indexOps(PENDING)).thenReturn(pendingIndexes);
    when(mongo.collectionExists(MongoPatientAccessLogStore.COLLECTION)).thenReturn(true);
    when(mongo.createCollection(PENDING))
        .thenThrow(new DataAccessResourceFailureException("simulated"));
  }

  @Test
  void aCollectionCreatedByAnotherReplicaIsAcceptedAndGetsItsIndexes() {
    when(mongo.collectionExists(PENDING)).thenReturn(false, true);

    store.ensureCollections();

    var indexes = ArgumentCaptor.forClass(IndexDefinition.class);
    verify(pendingIndexes, atLeastOnce()).createIndex(indexes.capture());
    var ttl =
        indexes.getAllValues().stream()
            .filter(i -> i.getIndexKeys().equals(new Document("occurredAt", 1)))
            .toList();
    assertThat(ttl).hasSize(1);
    assertThat(ttl.get(0).getIndexOptions().get("expireAfterSeconds"))
        .isEqualTo(MongoPatientAccessLogStore.RETENTION.toSeconds());
  }

  @Test
  void anyOtherCreationFailureStopsTheStart() {
    when(mongo.collectionExists(PENDING)).thenReturn(false);
    assertThatThrownBy(store::ensureCollections)
        .isInstanceOf(DataAccessResourceFailureException.class);
  }
}
