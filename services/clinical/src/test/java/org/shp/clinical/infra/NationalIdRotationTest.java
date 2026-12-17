package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.Base64;
import org.bson.Document;
import org.hl7.fhir.r4.model.BooleanType;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.HumanName.NameUse;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.StringType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.app.NationalIdRules;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * CLN-39: CCCD persistence across restarts and key rotation (v1 -> v2) on a real MongoDB 8. Proves
 * that explicit key versions survive restarts with identical keys and remain readable and
 * duplicate-protected after rotating to a new active key version while keeping previous keys.
 */
@SpringBootTest(
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Testcontainers
class NationalIdRotationTest {
  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static final String ENC_V1 = keyBytes((byte) 11);
  private static final String HASH_V1 = keyBytes((byte) 12);
  private static final String ENC_V2 = keyBytes((byte) 21);
  private static final String HASH_V2 = keyBytes((byte) 22);

  /** Male born 1985: digit 4 = 0 (male, 1900s), digits 5-6 = 85. */
  private static final String CCCD_AN = "001085012345";

  /** Female born 1990: digit 4 = 1 (female, 1900s), digits 5-6 = 90. */
  private static final String CCCD_BINH = "001190054321";

  @Autowired PatientRepository patients;
  @Autowired MongoTemplate mongo;

  @BeforeEach
  void clean() {
    mongo.remove(new Query(), "patients");
    mongo.remove(new Query(), "mrn_counters");
    mongo.remove(new Query(), "resource_history");
  }

  private static String keyBytes(byte fill) {
    byte[] bytes = new byte[NationalIdVault.KEY_BYTES];
    Arrays.fill(bytes, fill);
    return Base64.getEncoder().encodeToString(bytes);
  }

  private static MockEnvironment prodEnv() {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles("prod");
    return env;
  }

  private Entry createPatient(
      String family, String given, String phone, String birthDate, AdministrativeGender gender) {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText(family + " " + given)
        .setFamily(family)
        .addGiven(given);
    p.addTelecom().setSystem(ContactPointSystem.PHONE).setValue(phone);
    p.setGender(gender);
    p.setBirthDateElement(new DateType(birthDate));
    return patients.create(p, "User/test", null);
  }

  private static Identifier cccd(String number, String reason) {
    Identifier id = new Identifier().setSystem(NationalIdRules.SYSTEM).setValue(number);
    id.addExtension(new Extension(NationalIdRules.CONSENT, new BooleanType(true)));
    if (reason != null) {
      id.addExtension(new Extension(NationalIdRules.REASON, new StringType(reason)));
    }
    return id;
  }

  @Test
  void cccdSurvivesRestartAndKeyRotationFromV1ToV2() {
    Entry an =
        createPatient("Le", "Van An", "+84901000101", "1985-03-14", AdministrativeGender.MALE);
    Entry binh =
        createPatient(
            "Tran", "Thi Binh", "+84901000102", "1990-07-21", AdministrativeGender.FEMALE);
    Entry cuong =
        createPatient("Pham", "Van Cuong", "+84901000103", "1988-11-02", AdministrativeGender.MALE);

    // 1. Write a patient CCCD with explicit v1 keys -> assert search.nationalIdKeyVersion == "v1".
    NationalIdVault vault1a = new NationalIdVault(ENC_V1, HASH_V1, "v1", "", "", prodEnv());
    NationalIdRules rules1a = new NationalIdRules(vault1a, patients);
    Document anNationalId =
        rules1a.accept(true, cccd(CCCD_AN, null), PatientRepository.toFhir(an), an.id());
    Entry anWithCccd =
        patients.update(
            PatientRepository.toFhir(an), an.versionId(), "User/nurse", null, anNationalId);

    Document storedV1 = patients.find(an.id()).orElseThrow().search();
    assertThat(storedV1.getString("nationalIdKeyVersion")).isEqualTo("v1");
    assertThat(storedV1.getString("nationalIdLast4")).isEqualTo("2345");
    assertThat(storedV1.getString("nationalIdHash")).isEqualTo(vault1a.hash(CCCD_AN));
    assertThat(vault1a.decrypt(storedV1.getString("nationalIdEnc"), "v1")).isEqualTo(CCCD_AN);

    // 2. Simulate restart with the same v1 keys (new NationalIdVault against the same MongoDB):
    //    stored CCCD stays readable and duplicate check still rejects reuse.
    NationalIdVault vault1b = new NationalIdVault(ENC_V1, HASH_V1, "v1", "", "", prodEnv());
    Document afterSameKeyRestart = patients.find(an.id()).orElseThrow().search();
    String encV1 = afterSameKeyRestart.getString("nationalIdEnc");
    String keyVersionV1 = afterSameKeyRestart.getString("nationalIdKeyVersion");
    assertThat(keyVersionV1).isEqualTo("v1");
    assertThat(vault1b.decrypt(encV1, keyVersionV1)).isEqualTo(CCCD_AN);
    assertThat(patients.nationalIdHeldByAnother(vault1b.hashes(CCCD_AN), binh.id())).isTrue();
    assertThat(patients.nationalIdHeldByAnother(vault1b.hashes(CCCD_AN), an.id())).isFalse();

    NationalIdRules rules1b = new NationalIdRules(vault1b, patients);
    assertThatThrownBy(() ->
            rules1b.accept(
                true,
                cccd(CCCD_AN, "Card checked at the counter (test)"),
                PatientRepository.toFhir(binh),
                binh.id()))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> assertThat(ex.info().code()).isEqualTo("duplicate-patient-suspected"));

    // 3. Simulate restart with rotated v2 active keys + v1 in previous-enc-keys /
    //    previous-hash-keys.
    NationalIdVault vault2 =
        new NationalIdVault(ENC_V2, HASH_V2, "v2", "v1=" + ENC_V1, "v1=" + HASH_V1, prodEnv());

    // 3a. v1 record remains readable and its nationalIdKeyVersion == "v1" is preserved across
    //     non-CCCD updates.
    assertThat(vault2.decrypt(encV1, "v1")).isEqualTo(CCCD_AN);

    Patient anEdited = PatientRepository.toFhir(anWithCccd);
    anEdited.getTelecomFirstRep().setValue("+84901000199");
    patients.update(anEdited, anWithCccd.versionId(), "User/nurse", null);

    Document afterNonCccdUpdate = patients.find(an.id()).orElseThrow().search();
    assertThat(afterNonCccdUpdate.getString("phone")).isEqualTo("+84901000199");
    assertThat(afterNonCccdUpdate.getString("nationalIdKeyVersion")).isEqualTo("v1");
    assertThat(afterNonCccdUpdate.getString("nationalIdEnc")).isEqualTo(encV1);
    assertThat(afterNonCccdUpdate.getString("nationalIdHash")).isEqualTo(vault1a.hash(CCCD_AN));
    assertThat(vault2.decrypt(afterNonCccdUpdate.getString("nationalIdEnc"), "v1"))
        .isEqualTo(CCCD_AN);

    // 3b. Duplicate check with vault2.hashes(cccd) blocks another patient from claiming the
    //     v1-stored CCCD.
    assertThat(patients.nationalIdHeldByAnother(vault2.hashes(CCCD_AN), binh.id())).isTrue();
    assertThat(patients.nationalIdHeldByAnother(vault2.hashes(CCCD_AN), an.id())).isFalse();

    NationalIdRules rules2 = new NationalIdRules(vault2, patients);
    assertThatThrownBy(() ->
            rules2.accept(
                true,
                cccd(CCCD_AN, "Card checked at the counter (test)"),
                PatientRepository.toFhir(binh),
                binh.id()))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> assertThat(ex.info().code()).isEqualTo("duplicate-patient-suspected"));

    // 3c. New CCCD writes use v2, store nationalIdKeyVersion == "v2", and decrypt with v2.
    Document binhNationalId =
        rules2.accept(true, cccd(CCCD_BINH, null), PatientRepository.toFhir(binh), binh.id());
    patients.update(
        PatientRepository.toFhir(binh), binh.versionId(), "User/nurse", null, binhNationalId);

    Document storedV2 = patients.find(binh.id()).orElseThrow().search();
    assertThat(storedV2.getString("nationalIdKeyVersion")).isEqualTo("v2");
    assertThat(storedV2.getString("nationalIdLast4")).isEqualTo("4321");
    assertThat(storedV2.getString("nationalIdHash")).isEqualTo(vault2.hash(CCCD_BINH));
    assertThat(vault2.decrypt(storedV2.getString("nationalIdEnc"), "v2")).isEqualTo(CCCD_BINH);
    assertThat(vault2.decrypt(storedV2.getString("nationalIdEnc"))).isEqualTo(CCCD_BINH);
    assertThat(patients.nationalIdHeldByAnother(vault2.hashes(CCCD_BINH), cuong.id())).isTrue();
  }
}
