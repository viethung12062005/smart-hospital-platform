package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.NationalIdRules;
import org.shp.clinical.infra.MongoClinicalReads;
import org.shp.clinical.infra.PatientRepository;
import org.shp.fhir.FhirJson;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * CLN-32 / AC-ID.4 (US-075; NFR-SEC10): once a CCCD is stored, it appears in no output of clinical
 * except the audited reveal a nurse asks for. A fake number with the province prefix {@code 000}
 * (no such province) goes through every path that carries patient data: the write and the refused
 * writes, reads by each role, the version history, patient search (including a search for the
 * number itself), the reads the AI service makes with a doctor's token (Condition, Observation,
 * Encounter, AllergyIntolerance), the internal lookups other services call, the events and audit
 * records in the outbox, every collection of the database and the application log.
 */
@ExtendWith(OutputCaptureExtension.class)
class NationalIdLeakTest extends ClinicalApiTestBase {
  /** Province 000 (fake), male born 1985: digit 4 = 0, digits 5-6 = 85. */
  static final String NUMBER = "000085067890";

  @Autowired PatientRepository patients;

  /** Every response body by what produced it, so a failure names the leaking path. */
  final Map<String, String> outputs = new LinkedHashMap<>();

  String newPatient(String family, String given, String phone, String birth) {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText(family + " " + given)
        .setFamily(family)
        .addGiven(given);
    p.addTelecom().setSystem(ContactPointSystem.PHONE).setValue(phone);
    p.setGender(AdministrativeGender.MALE);
    p.setBirthDateElement(new DateType(birth));
    return patients.create(p, "User/test", null).id();
  }

  HttpResponse<String> record(String what, HttpResponse<String> res) {
    outputs.put(what + " -> " + res.statusCode(), res.body());
    return res;
  }

  HttpResponse<String> putNumber(String nurse, String id, String number, String reason)
      throws Exception {
    var current = call("GET", "/fhir/Patient/" + id, token(nurse, "nurse"), null);
    Patient p = FhirJson.parse(current.body(), Patient.class);
    p.getIdentifier().removeIf(i -> NationalIdRules.SYSTEM.equals(i.getSystem()));
    Identifier cccd = new Identifier().setSystem(NationalIdRules.SYSTEM).setValue(number);
    cccd.addExtension(new Extension(NationalIdRules.CONSENT, new BooleanType(true)));
    if (reason != null) {
      cccd.addExtension(new Extension(NationalIdRules.REASON, new StringType(reason)));
    }
    p.addIdentifier(cccd);
    p.setMeta(null);
    return call(
        "PUT",
        "/fhir/Patient/" + id,
        token(nurse, "nurse"),
        FhirJson.serialize(p),
        "Content-Type",
        "application/fhir+json",
        "If-Match",
        current.headers().firstValue("ETag").orElseThrow());
  }

  HttpResponse<String> search(String token, String param, String value) throws Exception {
    return call(
        "POST",
        "/fhir/Patient/_search",
        token,
        param + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8),
        "Content-Type",
        "application/x-www-form-urlencoded");
  }

  @Test
  void theNumberAppearsInNoOutputExceptTheAuditedReveal(CapturedOutput log) throws Exception {
    String an = newPatient("Le", "Van An", "+84901000081", "1985-03-14");
    String binh = newPatient("Ngo", "Van Binh", "+84901000082", "1985-09-09");
    long n = System.nanoTime();
    String nurse = "nurse-leak-" + n;
    String owner = "pat-leak-" + n;
    String doctor = "doc-leak-" + n;
    link(nurse, "Practitioner/prac-nurse-leak");
    link(owner, "Patient/" + an);
    link(doctor, "Practitioner/prac-doc-leak");
    // the doctor treats the patient, so the reads below return data as they do for the AI service
    mongo.save(
        new Document("_id", MongoClinicalReads.careId("prac-doc-leak", an))
            .append("practitionerId", "prac-doc-leak")
            .append("patientId", an)
            .append("sources", List.of())
            .append("validUntil", Date.from(Instant.now().plusSeconds(3600))),
        "care_relationships");

    // writes: stored, then refused for another record, malformed, and without a needed reason
    assertThat(record("C5 store", putNumber(nurse, an, NUMBER, null)).statusCode()).isEqualTo(200);
    assertThat(
            record("C5 duplicate", putNumber(nurse, binh, NUMBER, "Same card shown (test)"))
                .statusCode())
        .isEqualTo(422);
    record("C5 malformed", putNumber(nurse, binh, NUMBER.substring(0, 11), null));
    record("C5 mismatch", putNumber(nurse, binh, "000185067890", null)); // female digit, no reason

    // the one place the number may appear: the reveal a nurse asks for, which is audited
    var reveal =
        call("GET", "/fhir/Patient/" + an + "?reveal=national-id", token(nurse, "nurse"), null);
    assertThat(reveal.statusCode()).isEqualTo(200);
    assertThat(reveal.body()).contains(NUMBER);

    // reads and history by each role
    record("C4 nurse", call("GET", "/fhir/Patient/" + an, token(nurse, "nurse"), null));
    record("C4 owner", call("GET", "/fhir/Patient/" + an, token(owner, "patient"), null));
    record("C4 doctor", call("GET", "/fhir/Patient/" + an, token(doctor, "doctor"), null));
    record(
        "C7 history",
        call("GET", "/fhir/Patient/" + an + "/_history", token(nurse, "nurse"), null));

    // search, including a nurse typing the number into the search
    record("C6 name", search(token(nurse, "nurse"), "name", "van an"));
    record("C6 identifier=number", search(token(nurse, "nurse"), "identifier", NUMBER));
    record("C6 name=number", search(token(nurse, "nurse"), "name", NUMBER));
    record("C6 doctor", search(token(doctor, "doctor"), "name", "van an"));

    // what the AI service reads with the doctor's token (12 §summary)
    for (String type : List.of("Condition", "Observation", "Encounter", "AllergyIntolerance")) {
      record(
          "AI " + type,
          call("GET", "/fhir/" + type + "?patient=" + an, token(doctor, "doctor"), null));
    }

    // internal lookups other services call (notification, document, scheduling)
    record(
        "contact",
        call(
            "GET",
            "/internal/v1/patients/" + an + "/contact",
            IdentityApiTest.serviceToken(
                "svc-notification-sa", "svc-notification", "internal.clinical"),
            null));
    record(
        "age-band",
        call(
            "GET",
            "/internal/v1/patients/" + an + "/age-band",
            IdentityApiTest.serviceToken(
                "svc-scheduling-sa", "svc-scheduling", "internal.clinical"),
            null));
    record(
        "identity",
        call(
            "GET",
            "/internal/v1/identity/" + owner,
            IdentityApiTest.serviceToken(
                "svc-scheduling-sa", "svc-scheduling", "internal.clinical"),
            null));

    List<String> forms = List.of(NUMBER, spaced(NUMBER), NUMBER.substring(0, 8));
    List<String> leaks = new ArrayList<>();
    outputs.forEach(
        (what, body) -> forms.stream().filter(body::contains).forEach(f -> leaks.add(what)));
    for (String c : mongo.getCollectionNames()) {
      for (Document d : mongo.findAll(Document.class, c)) {
        String json = d.toJson();
        forms.stream().filter(json::contains).forEach(f -> leaks.add("collection " + c));
      }
    }
    forms.stream().filter(log.getAll()::contains).forEach(f -> leaks.add("application log"));

    assertThat(outputs).hasSizeGreaterThan(15);
    // every read path answered with data (a refusal would scan nothing)
    assertThat(outputs.keySet())
        .filteredOn(k -> !k.startsWith("C5 "))
        .allSatisfy(k -> assertThat(k).endsWith("-> 200"));
    assertThat(auditRecords()).isNotEmpty();
    // the capture sees what the application logs (same logback appenders as the service)
    org.slf4j.LoggerFactory.getLogger(PatientRepository.class).warn("leak-scan marker");
    assertThat(log.getAll()).as("the log was captured").contains("leak-scan marker");
    assertThat(mongo.findAll(Document.class, "outbox")).isNotEmpty();
    assertThat(leaks).as("outputs that contain the national ID number").isEmpty();
    // the masked form is what everyone else sees
    assertThat(outputs.get("C4 owner -> 200")).contains("********7890");
  }

  static String spaced(String number) {
    return number.substring(0, 4) + " " + number.substring(4, 8) + " " + number.substring(8);
  }
}
