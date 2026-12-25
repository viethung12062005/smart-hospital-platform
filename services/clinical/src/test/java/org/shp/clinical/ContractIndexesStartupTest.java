package org.shp.clinical;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.IndexOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.shp.clinical.infra.LinkAttempts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.utility.MountableFile;

/**
 * Issue 737: the service starts on a database that {@code contracts/db/mongo-clinical.js}
 * initialized. MongoDB refuses the same keys under a second index name (error 85), so every index
 * the service creates must have the name of the contract.
 */
@SpringBootTest(
    properties = {
      "shp.auth.authority=" + ClinicalApiTestBase.ISSUER,
      "shp.auth.audience=" + ClinicalApiTestBase.AUDIENCE
    })
@Import(ClinicalApiTestBase.TestAuth.class)
class ContractIndexesStartupTest {
  private static final String DATABASE = "clinical_contract";
  private static final String SCRIPT = "/tmp/mongo-clinical.js";

  @Autowired MongoTemplate mongo;
  @Autowired LinkAttempts linkAttempts;

  @DynamicPropertySource
  static void databaseFromTheContract(DynamicPropertyRegistry registry) throws Exception {
    runContract(); // before the application starts
    registry.add("spring.mongodb.uri", () -> ClinicalApiTestBase.DB.getReplicaSetUrl(DATABASE));
    registry.add("spring.mongodb.database", () -> DATABASE); // application.yml sets it too
  }

  @Test
  void theServiceStartsOnAContractDatabaseAndKeepsEveryContractIndex() throws Exception {
    Map<String, Set<String>> afterStart = indexNames();
    mongo.getDb().drop();
    runContract();
    Map<String, Set<String>> contract = indexNames();

    assertThat(mongo.getDb().getName()).isEqualTo(DATABASE);
    assertThat(contract).containsKeys("patients", "link_attempts", "break_glass_sessions");
    contract.forEach((collection, names) ->
        assertThat(afterStart.get(collection)).as(collection).containsAll(names));
  }

  @Test
  void theContractScriptCanRunAgainAfterTheServiceStarted() throws Exception {
    linkAttempts.afterPropertiesSet();
    runContract();
  }

  @Test
  void indexesUnderTheirEarlierNamesAreRenamedAndTheDataStays() {
    var attempts = mongo.getCollection(LinkAttempts.COLLECTION);
    attempts.drop();
    attempts.createIndex(
        new Document("accountSub", 1).append("at", 1),
        new IndexOptions().name("ix_link_attempts_account_at"));
    attempts.createIndex(
        new Document("phoneHash", 1).append("at", 1),
        new IndexOptions().name("ix_link_attempts_phone_at"));
    attempts.createIndex(
        new Document("at", 1),
        new IndexOptions().name("ttl_link_attempts_at").expireAfter(1L, TimeUnit.DAYS));
    attempts.insertOne(
        new Document("accountSub", "fake-1").append("kind", "link").append("at", new Date()));

    linkAttempts.afterPropertiesSet();

    assertThat(indexNames().get(LinkAttempts.COLLECTION))
        .containsExactlyInAnyOrder(
            "_id_", "accountSub_1_at_1", "phoneHash_1_at_1", "ttl_link_attempts_24h");
    assertThat(attempts.countDocuments()).isEqualTo(1);
    assertThat(attempts.listIndexes())
        .filteredOn(i -> "ttl_link_attempts_24h".equals(i.getString("name")))
        .singleElement()
        .satisfies(i ->
            assertThat(i.get("expireAfterSeconds", Number.class).longValue()).isEqualTo(24 * 3600));
  }

  private Map<String, Set<String>> indexNames() {
    Map<String, Set<String>> names = new TreeMap<>();
    for (String collection : mongo.getCollectionNames()) {
      Set<String> of = new TreeSet<>();
      mongo.getCollection(collection).listIndexes().forEach(i -> of.add(i.getString("name")));
      names.put(collection, of);
    }
    return names;
  }

  /** The script itself, on a database of its own: the other API tests share this container. */
  private static void runContract() throws Exception {
    String script = Files.readString(Path.of("../../contracts/db/mongo-clinical.js"));
    assertThat(script).contains("getSiblingDB(\"clinical\")");
    var db = ClinicalApiTestBase.DB;
    Path copy = Files.createTempFile("mongo-clinical", ".js");
    Files.writeString(
        copy, script.replace("getSiblingDB(\"clinical\")", "getSiblingDB(\"" + DATABASE + "\")"));
    db.copyFileToContainer(MountableFile.forHostPath(copy), SCRIPT);
    Files.delete(copy);
    var run = db.execInContainer("mongosh", "--quiet", SCRIPT);
    assertThat(run.getExitCode()).as(run.getStdout() + run.getStderr()).isZero();
  }
}
