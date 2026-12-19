package org.shp.clinical.infra;

import java.util.ArrayList;
import java.util.List;
import org.bson.Document;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.index.IndexOperations;

/** Creates indexes under the names of {@code contracts/db/mongo-clinical.js}. */
final class NamedIndexes {
  private NamedIndexes() {}

  /**
   * Creates a named index, first dropping an existing index on the same keys that carries another
   * name. MongoDB refuses the same keys under a second name (error 85), so a database created by
   * CLN-03..05 — which left MongoDB to name the indexes {@code search.mrn_1}, ... — would otherwise
   * stop the new build from starting (seen on the local cluster). The same holds for a database
   * that {@code contracts/db/mongo-clinical.js} initialized. Dropping and recreating keeps the keys
   * and the options that matter (unique, order) and costs one index build.
   */
  static void create(IndexOperations indexes, Index index) {
    String name = index.getIndexOptions().getString("name");
    if (name == null) {
      throw new IllegalArgumentException("Every index must be named explicitly.");
    }
    Document keys = index.getIndexKeys();
    for (IndexInfo existing : indexes.getIndexInfo()) {
      if (!name.equals(existing.getName())
          && keysOf(existing).equals(new ArrayList<>(keys.keySet()))) {
        indexes.dropIndex(existing.getName());
      }
    }
    indexes.createIndex(index);
  }

  private static List<String> keysOf(IndexInfo index) {
    return index.getIndexFields().stream().map(field -> field.getKey()).toList();
  }
}
