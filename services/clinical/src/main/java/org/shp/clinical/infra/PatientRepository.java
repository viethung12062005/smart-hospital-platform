package org.shp.clinical.infra;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.bson.Document;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.shp.clinical.app.NationalIdRules;
import org.shp.clinical.app.ProfileValidator;
import org.shp.clinical.domain.PatientNormalizer;
import org.shp.data.mongo.MongoMessaging;
import org.shp.data.mongo.MongoResourceStore;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.data.mongo.MongoResourceStore.History;
import org.shp.data.mongo.MongoResourceStore.ResourceInput;
import org.shp.events.CloudEvent;
import org.shp.events.Uuids;
import org.shp.fhir.FhirJson;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Patient persistence (03 §2.2, §2.3). Builds the stored document: server-generated id, MRN, {@code
 * active} and {@code meta}, plus the normalized {@code search} fields. The profile (01 §4.1) is
 * validated before anything is written. Every write goes through {@link MongoResourceStore}, so the
 * resource, its history entry and the outbox event share one transaction.
 */
@Repository
public class PatientRepository {
  static final String TYPE = "Patient";
  static final String MRN_SYSTEM = "urn:shp:mrn";

  private final MongoTemplate mongo;
  private final MongoResourceStore store;
  private final MrnGenerator mrns;
  private final ProfileValidator validator;
  private final TransactionTemplate tx;
  private final Clock clock;

  public PatientRepository(
      MongoTemplate mongo,
      MongoResourceStore store,
      MrnGenerator mrns,
      ProfileValidator validator,
      TransactionTemplate tx,
      Clock clock) {
    this.mongo = mongo;
    this.store = store;
    this.mrns = mrns;
    this.validator = validator;
    this.tx = tx;
    this.clock = clock;
  }

  /**
   * Create a patient at version 1. The caller supplies the demographic elements; id, MRN and {@code
   * active=true} are generated here and any value the caller sent for them is replaced.
   *
   * @param event outbox event written in the same transaction, or null
   */
  public Entry create(Patient draft, String changedBy, CloudEvent event) {
    return create(draft, changedBy, event, entry -> {});
  }

  /**
   * Like {@link #create(Patient, String, CloudEvent)}, and runs {@code sameTransaction} with the
   * stored entry inside the same transaction as the patient, its history and the event. If it
   * throws, everything rolls back (for example the identity link of C1).
   */
  public Entry create(
      Patient draft, String changedBy, CloudEvent event, Consumer<Entry> sameTransaction) {
    return create(draft, changedBy, event, null, sameTransaction);
  }

  /**
   * Like {@link #create(Patient, String, CloudEvent, Consumer)} with encrypted CCCD search fields
   * ({@link #NATIONAL_ID_FIELDS}); any raw {@code urn:shp:cccd} identifier on {@code draft} is
   * stripped so plaintext national IDs never reach the stored FHIR resource (CLN-30).
   */
  public Entry create(
      Patient draft,
      String changedBy,
      CloudEvent event,
      Document nationalId,
      Consumer<Entry> sameTransaction) {
    Patient patient = draft.copy();
    String id = Uuids.v7(clock).toString();
    String mrn = mrns.next(); // outside the transaction, see MrnGenerator
    patient.setId(id);
    List<Identifier> others =
        patient.getIdentifier().stream()
            .filter(i ->
                !MRN_SYSTEM.equals(i.getSystem()) && !NationalIdRules.SYSTEM.equals(i.getSystem()))
            .toList();
    patient.setIdentifier(new ArrayList<>(others));
    patient.addIdentifier().setSystem(MRN_SYSTEM).setValue(mrn);
    patient.setActive(true);
    ResourceInput input = input(patient, 1);
    if (nationalId != null) {
      input.search().putAll(nationalId);
    }
    return MongoMessaging.inTransaction(
        tx,
        () -> {
          Entry entry = store.create(input, changedBy, event);
          sameTransaction.accept(entry);
          return entry;
        });
  }

  /**
   * Check a registration draft against the profile (01 §4.1) before an MRN is spent on it. The
   * server-generated elements are filled with placeholders, as {@link #create} would.
   */
  public void validateDraft(Patient draft) {
    Patient probe = draft.copy();
    probe.setIdentifier(new ArrayList<>());
    probe.addIdentifier().setSystem(MRN_SYSTEM).setValue("BN-0000-000000");
    probe.setActive(true);
    validator.validate(probe);
  }

  /**
   * Replace a patient with optimistic concurrency. The caller passes the complete new resource; the
   * stored MRN is kept by the caller.
   */
  public Entry update(Patient patient, int expectedVersion, String changedBy, CloudEvent event) {
    return update(patient, expectedVersion, changedBy, event, null);
  }

  /** The CCCD fields of {@code search} (CLN-30); never part of the stored FHIR resource. */
  public static final List<String> NATIONAL_ID_FIELDS =
      List.of("nationalIdEnc", "nationalIdLast4", "nationalIdHash", "nationalIdKeyVersion");

  /**
   * Like {@link #update(Patient, int, String, CloudEvent)} with new CCCD search fields ({@link
   * #NATIONAL_ID_FIELDS}); {@code null} keeps the stored ones, so an edit that does not touch the
   * number (or a merge) never loses it.
   */
  public Entry update(
      Patient patient,
      int expectedVersion,
      String changedBy,
      CloudEvent event,
      Document nationalId) {
    ResourceInput input = input(patient, expectedVersion + 1);
    Document keep = nationalId;
    if (keep == null) {
      keep = new Document();
      Document stored =
          find(patient.getIdElement().getIdPart()).map(Entry::search).orElse(new Document());
      for (String f : NATIONAL_ID_FIELDS) {
        if (stored.containsKey(f)) {
          keep.append(f, stored.get(f));
        }
      }
    }
    input.search().putAll(keep);
    return store.update(input, expectedVersion, changedBy, event);
  }

  /**
   * C8 {@code $merge} persistence (CLN-09, CLN-30): atomically deactivates {@code source} without
   * keeping {@link #NATIONAL_ID_FIELDS} on the inactive record (preventing unique-index deadlocks
   * on {@code search.nationalIdHash}) and transfers {@code source}'s encrypted CCCD to {@code
   * target} when {@code target} has none.
   */
  public Entry merge(
      Entry source, Patient updatedSource, Entry target, String changedBy, CloudEvent event) {
    Document sourceNationalId = extractNationalId(source.search());
    Document targetNationalId = extractNationalId(target.search());
    ResourceInput sourceInput = input(updatedSource, source.versionId() + 1);
    return MongoMessaging.inTransaction(
        tx,
        () -> {
          Entry updated = store.update(sourceInput, source.versionId(), changedBy, event);
          if (!sourceNationalId.isEmpty() && targetNationalId.isEmpty()) {
            Patient targetFhir = toFhir(target);
            ResourceInput targetInput = input(targetFhir, target.versionId() + 1);
            targetInput.search().putAll(sourceNationalId);
            store.update(targetInput, target.versionId(), changedBy, null);
          }
          return updated;
        });
  }

  private static Document extractNationalId(Document search) {
    Document found = new Document();
    if (search == null) {
      return found;
    }
    for (String f : NATIONAL_ID_FIELDS) {
      if (search.containsKey(f)) {
        found.append(f, search.get(f));
      }
    }
    return found;
  }

  /** True when another patient already holds this CCCD hash (03 §2.2; unique partial index). */
  public boolean nationalIdHeldByAnother(String hash, String exceptId) {
    return nationalIdHeldByAnother(List.of(hash), exceptId);
  }

  /**
   * True when another patient already holds any of these CCCD hashes (active and rotated keys
   * during key-rotation cutover).
   */
  public boolean nationalIdHeldByAnother(Collection<String> hashes, String exceptId) {
    if (hashes.isEmpty()) {
      return false;
    }
    Criteria criteria = Criteria.where("search.nationalIdHash").in(hashes);
    if (exceptId != null) {
      criteria = criteria.and("_id").ne(exceptId);
    }
    return mongo.exists(Query.query(criteria), "patients");
  }

  public Optional<Entry> find(String id) {
    return store.find(TYPE, id);
  }

  /**
   * True when an active patient has this E.164 phone and birth date (03 §2.6; index {@code
   * search.phone, search.birthDate}). Returns only a boolean so no caller can read another record.
   */
  public boolean existsActiveByPhoneAndBirthDate(String phoneE164, String birthDate) {
    return mongo.exists(
        Query.query(
            Criteria.where("search.phone")
                .is(phoneE164)
                .and("search.birthDate")
                .is(birthDate)
                .and("search.active")
                .is(true)),
        "patients");
  }

  /** Every stored version of a patient, oldest first. */
  public List<History> history(String id) {
    return store.history(TYPE, id);
  }

  /** Parse the stored FHIR JSON of an entry. */
  public static Patient toFhir(Entry entry) {
    return FhirJson.parse(entry.resource().toJson(), Patient.class);
  }

  private ResourceInput input(Patient patient, int version) {
    validator.validate(patient);
    patient.getMeta().setVersionId(String.valueOf(version));
    patient.getMeta().setLastUpdated(Date.from(clock.instant()));
    Document resource = Document.parse(FhirJson.serialize(patient));
    return new ResourceInput(
        TYPE,
        patient.getIdElement().getIdPart(),
        patient.getIdElement().getIdPart(),
        resource,
        search(patient));
  }

  /** The normalized {@code search} fields of 03 §2.2. Server-written only. */
  static Document search(Patient patient) {
    String mrn =
        patient.getIdentifier().stream()
            .filter(i -> MRN_SYSTEM.equals(i.getSystem()))
            .findFirst()
            .orElseThrow()
            .getValue();
    String phone =
        patient.getTelecom().stream()
            .filter(t -> t.getSystem() == ContactPointSystem.PHONE)
            .findFirst()
            .map(t -> t.getValue())
            .orElseThrow();
    return new Document("mrn", mrn)
        .append("nameTokens", PatientNormalizer.nameTokens(patient.getNameFirstRep().getText()))
        .append("phone", PatientNormalizer.normalizePhone(phone).orElse(phone))
        .append("birthDate", patient.getBirthDateElement().getValueAsString())
        .append("gender", patient.getGender().toCode())
        .append("active", patient.getActive());
  }
}
