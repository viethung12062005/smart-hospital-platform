package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.HumanName.NameUse;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.app.DependentProfiles.DependentRequest;
import org.shp.clinical.infra.MongoClinicalReads;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.clinical.infra.MrnGenerator;
import org.shp.clinical.infra.PatientRepository;
import org.shp.clinical.infra.TerminologyService;
import org.shp.data.mongo.MongoMessaging;
import org.shp.data.mongo.MongoOutbox;
import org.shp.data.mongo.MongoResourceStore;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Finding 3: contact lookup for a child dependent dynamically resolves the authorised guardian's
 * current email without copying it onto the child Patient, and returns none when guardianship is
 * revoked or expired. Synthetic data only.
 */
@Testcontainers
class DependentGuardianContactLookupTest {

  private static final Instant NOW = Instant.parse("2026-12-23T08:00:00Z");

  @Container
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static MongoTemplate mongo;
  static PatientRepository patients;
  static DependentProfiles dependentProfiles;
  static InternalLookups lookups;

  @BeforeAll
  static void setUpAll() {
    MongoDatabaseFactory factory =
        new SimpleMongoClientDatabaseFactory(MONGO.getConnectionString() + "/clinical_test");
    mongo = new MongoTemplate(factory);
    TransactionTemplate tx = new TransactionTemplate(new MongoTransactionManager(factory));
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    MongoResourceStore store = new MongoResourceStore(mongo, tx, new MongoOutbox(mongo), clock);
    patients =
        new PatientRepository(
            mongo,
            store,
            new MrnGenerator(mongo, clock),
            new ProfileValidator(new TerminologyService(mongo), clock),
            tx,
            clock);
    dependentProfiles = new DependentProfiles(patients, mongo, clock);
    lookups = new InternalLookups(new MongoClinicalReads(mongo), clock);
  }

  @BeforeEach
  void clean() {
    for (String c :
        List.of(
            "patients",
            MongoMessaging.RESOURCE_HISTORY,
            MrnGenerator.COLLECTION,
            "outbox",
            "identity_links",
            MongoProfileLinks.COLLECTION)) {
      mongo.dropCollection(c);
      mongo.createCollection(c);
    }
  }

  @Test
  void childContactResolvesGuardianCurrentEmailDynamicallyWithoutCopying() {
    String guardianId = createGuardian("guardian-v1@example.test");
    String accountSub = "acct-guardian-1";
    mongo.insert(
        new Document("_id", accountSub)
            .append("fhirUser", "Patient/" + guardianId)
            .append("disabled", false),
        "identity_links");

    var profile =
        dependentProfiles.createDependent(
            accountSub,
            guardianId,
            new DependentRequest("Nguyen", List.of("Minh"), "2018-04-10", "male", true),
            "User/test");

    // Child's own Patient document must NOT have the guardian's email copied onto it.
    Document childDoc = mongo.findById(profile.patientId(), Document.class, "patients");
    assertThat(childDoc).isNotNull();
    List<Document> childTelecom =
        childDoc.get("resource", Document.class).getList("telecom", Document.class, List.of());
    assertThat(childTelecom.stream().filter(t -> "email".equals(t.getString("system"))).toList())
        .isEmpty();

    // Lookup resolves guardian's current email.
    assertThat(lookups.contact(profile.patientId()))
        .contains(new InternalLookups.Contact("+84901234567", "guardian-v1@example.test", "vi"));

    // Updating guardian's email is reflected immediately without touching the child record.
    var guardianEntry = patients.find(guardianId).orElseThrow();
    Patient updatedGuardian = PatientRepository.toFhir(guardianEntry);
    updatedGuardian.getTelecom().stream()
        .filter(t -> t.getSystem() == ContactPointSystem.EMAIL)
        .forEach(t -> t.setValue("guardian-v2@example.test"));
    patients.update(updatedGuardian, guardianEntry.versionId(), "User/test", null);

    assertThat(lookups.contact(profile.patientId()))
        .contains(new InternalLookups.Contact("+84901234567", "guardian-v2@example.test", "vi"));
  }

  @Test
  void revokedOrExpiredGuardianshipReturnsNoEmail() {
    String guardianId = createGuardian("guardian@example.test");
    String accountSub = "acct-guardian-2";
    mongo.insert(
        new Document("_id", accountSub)
            .append("fhirUser", "Patient/" + guardianId)
            .append("disabled", false),
        "identity_links");

    var profile =
        dependentProfiles.createDependent(
            accountSub,
            guardianId,
            new DependentRequest("Tran", List.of("An"), "2019-06-15", "female", true),
            "User/test");

    // Revoked link -> no email.
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(profile.profileId())),
        new Update().set("status", "revoked"),
        MongoProfileLinks.COLLECTION);
    assertThat(lookups.contact(profile.patientId()))
        .contains(new InternalLookups.Contact("+84901234567", null, "vi"));

    // Reactivated but expired link -> no email.
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(profile.profileId())),
        new Update().set("status", "active").set("expiresAt", Date.from(NOW.minusSeconds(60))),
        MongoProfileLinks.COLLECTION);
    assertThat(lookups.contact(profile.patientId()))
        .contains(new InternalLookups.Contact("+84901234567", null, "vi"));
  }

  private String createGuardian(String email) {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText("Nguyen Van Cha")
        .setFamily("Nguyen")
        .addGiven("Van Cha");
    p.addTelecom().setSystem(ContactPointSystem.PHONE).setValue("+84901234567");
    if (email != null) {
      p.addTelecom().setSystem(ContactPointSystem.EMAIL).setValue(email);
    }
    p.setGender(AdministrativeGender.MALE);
    p.setBirthDateElement(new DateType("1985-01-15"));
    return patients.create(p, "User/test", null).id();
  }
}
