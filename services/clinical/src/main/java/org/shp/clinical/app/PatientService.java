package org.shp.clinical.app;

import com.mongodb.MongoException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import org.bson.Document;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Bundle.BundleType;
import org.hl7.fhir.r4.model.Bundle.HTTPVerb;
import org.hl7.fhir.r4.model.ContactPoint;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.Identifier;
import org.hl7.fhir.r4.model.Patient;
import org.shp.authz.AuthzDecision;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.clinical.infra.PatientRepository;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.data.mongo.MongoResourceStore.History;
import org.shp.data.mongo.search.SearchIndexes;
import org.shp.events.audit.AuditSink;
import org.shp.events.audit.AuthzAudit;
import org.shp.fhir.FhirJson;
import org.shp.servicedefaults.logging.PiiMaskingConverter;
import org.shp.web.errors.ShpException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionSystemException;

/**
 * Read, update and history of a Patient (C4, C5, C7; 09 §2). Who may call is decided by the
 * authorization matrix before this class runs; here live the rules that depend on the content of
 * the change: which elements a caller may modify and the versioning of every edit.
 */
@Service
public class PatientService {
  /** Elements the server owns: nobody changes them through C5 (MRN, merge state, merge links). */
  private static final Set<String> SERVER_MANAGED = Set.of("identifier", "active", "link");

  private static final Set<String> NEVER_COMPARED = Set.of("resourceType", "id", "meta");

  private final PatientRepository patients;
  private final AuditSink audit;
  private final Clock clock;
  private final NationalIdRules nationalIds;

  public PatientService(
      PatientRepository patients, AuditSink audit, Clock clock, NationalIdRules nationalIds) {
    this.patients = patients;
    this.audit = audit;
    this.clock = clock;
    this.nationalIds = nationalIds;
  }

  public Entry read(String id) {
    return patients.find(id).orElseThrow(() -> new ShpException("not-found"));
  }

  /**
   * Replace a patient (C5). {@code decision.fields()} lists the only top-level elements the caller
   * may change (a patient edits {@code telecom, address, contact, communication}); empty means the
   * rule has no field limit (nurse). {@code delegation} (null when the caller does not act for a
   * managed profile) goes on the audit record of a field-rule refusal.
   *
   * @throws ShpException {@code version-conflict} (412) when {@code expectedVersion} is stale;
   *     {@code forbidden} (403) when the change touches an element the caller may not modify;
   *     {@code validation-failed} (400) for a body that is not a valid Patient profile
   */
  public Entry update(
      Principal principal,
      String id,
      long expectedVersion,
      String body,
      AuthzDecision decision,
      ResourceContext.Delegation delegation,
      String clientIp) {
    Entry current = read(id);
    if (current.versionId() != expectedVersion) {
      throw new ShpException("version-conflict");
    }
    Patient incoming = FhirJson.parse(body, Patient.class);
    if (incoming.hasId() && !id.equals(incoming.getIdElement().getIdPart())) {
      throw new ShpException("validation-failed", "Patient.id must match the URL.");
    }
    incoming.setId(id);

    // CLN-30: the CCCD never stays in the resource. A masked value echoed back is "unchanged"; a
    // clear one is checked and turned into encrypted search fields.
    Document nationalId = null;
    List<Identifier> cccd =
        incoming.getIdentifier().stream()
            .filter(i -> NationalIdRules.SYSTEM.equals(i.getSystem()))
            .toList();
    if (cccd.size() > 1) {
      throw new ShpException(
          "validation-failed", "Patient.identifier[cccd] is allowed at most once.");
    }
    incoming.getIdentifier().removeIf(i -> NationalIdRules.SYSTEM.equals(i.getSystem()));
    if (cccd.size() == 1 && !NationalIdRules.isMasked(cccd.get(0))) {
      nationalId =
          nationalIds.accept(principal.roles().contains("nurse"), cccd.get(0), incoming, id);
    }

    Set<String> changed = changedElements(current.resource(), incoming);
    if (!decision.fields().isEmpty() && !decision.fields().containsAll(changed)) {
      auditFieldDenial(principal, id, clientIp, delegation);
      throw new ShpException("forbidden");
    }
    if (!Collections.disjoint(changed, SERVER_MANAGED)) {
      throw new ShpException(
          "validation-failed", "Patient.identifier, active and link are managed by the server.");
    }
    if (nationalId == null) {
      return patients.update(incoming, (int) expectedVersion, principal.subject(), null, null);
    }
    Document[] fields = {nationalId};
    return writeNationalId(
        () ->
            patients.update(incoming, (int) expectedVersion, principal.subject(), null, fields[0]),
        () -> {
          // the other write had time to commit: the number is now held by the other record
          // (accept → 422), or the record itself changed meanwhile (412)
          if (read(id).versionId() != expectedVersion) {
            throw new ShpException("version-conflict");
          }
          fields[0] =
              nationalIds.accept(principal.roles().contains("nurse"), cccd.get(0), incoming, id);
        });
  }

  static final int WRITE_CONFLICT_TRIES = 3;

  /**
   * A write that stores a CCCD, protected against two records saving the same number at once
   * (AC-ID.2). The check before the write can pass for both; the unique partial index refuses the
   * second, as a duplicate key, or inside the transaction as a transient WriteConflict (112).
   *
   * <ul>
   *   <li>duplicate key on the CCCD index → 422 {@code duplicate-patient-suspected};
   *   <li>WriteConflict → pause, {@code recheck} (which throws 422 or 412 once the other write has
   *       committed), and write again, at most {@link #WRITE_CONFLICT_TRIES} times;
   *   <li>still conflicting after the last try → 503 {@code dependency-unavailable}, so the client
   *       can retry later.
   * </ul>
   */
  static <T> T writeNationalId(Supplier<T> write, Runnable recheck) {
    for (int attempt = 1; ; attempt++) {
      try {
        return write.get();
      } catch (DuplicateKeyException race) {
        if (String.valueOf(race.getMessage())
            .contains(SearchIndexes.IX_PATIENTS_NATIONAL_ID_HASH)) {
          throw NationalIdRules.duplicate();
        }
        throw race;
      } catch (DataIntegrityViolationException | TransactionSystemException conflict) {
        if (!isWriteConflict(conflict)) {
          throw conflict;
        }
        pause(attempt);
        recheck.run();
        if (attempt >= WRITE_CONFLICT_TRIES) {
          throw new ShpException("dependency-unavailable", null, Duration.ofSeconds(1));
        }
      }
    }
  }

  /** MongoDB's transient transaction conflict (error 112, label TransientTransactionError). */
  static boolean isWriteConflict(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof MongoException m
          && (m.getCode() == 112
              || m.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL))) {
        return true;
      }
    }
    return false;
  }

  private static void pause(int attempt) {
    try {
      Thread.sleep(25L * attempt);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ShpException("dependency-unavailable", null, Duration.ofSeconds(1));
    }
  }

  /** Every version of a patient as a FHIR history Bundle, newest first (C7). */
  public Bundle history(String id) {
    read(id);
    List<History> versions = new ArrayList<>(patients.history(id));
    Collections.reverse(versions);
    Bundle bundle = new Bundle();
    bundle.setType(BundleType.HISTORY);
    bundle.setTotal(versions.size());
    for (History h : versions) {
      boolean created = "create".equals(h.operation());
      var entry = bundle.addEntry();
      entry.setFullUrl("Patient/" + id + "/_history/" + h.versionId());
      Patient snapshot = FhirJson.parse(h.resource().toJson(), Patient.class);
      // CLN-30 defense-in-depth: never expose any raw CCCD from legacy history snapshots.
      snapshot.getIdentifier().removeIf(i -> NationalIdRules.SYSTEM.equals(i.getSystem()));
      maskHistoryTelecom(snapshot.getTelecom());
      snapshot.getContact().forEach(contact -> maskHistoryTelecom(contact.getTelecom()));
      entry.setResource(snapshot);
      entry
          .getRequest()
          .setMethod(created ? HTTPVerb.POST : HTTPVerb.PUT)
          .setUrl(created ? "Patient" : "Patient/" + id);
      entry
          .getResponse()
          .setStatus(created ? "201" : "200")
          .setEtag("W/\"" + h.versionId() + "\"")
          .setLastModified(Date.from(h.changedAt()));
    }
    return bundle;
  }

  private static void maskHistoryTelecom(List<ContactPoint> telecom) {
    for (ContactPoint point : telecom) {
      if (point.hasValue()
          && (point.getSystem() == ContactPointSystem.PHONE
              || point.getSystem() == ContactPointSystem.EMAIL)) {
        point.setValue(PiiMaskingConverter.REDACTED);
      }
    }
  }

  /** Top-level elements whose value differs between the stored resource and the new one. */
  private static Set<String> changedElements(Document stored, Patient incoming) {
    Document next = Document.parse(FhirJson.serialize(incoming));
    Set<String> keys = new HashSet<>(stored.keySet());
    keys.addAll(next.keySet());
    keys.removeAll(NEVER_COMPARED);
    Set<String> changed = new TreeSet<>();
    for (String key : keys) {
      if (!Objects.equals(stored.get(key), next.get(key))) {
        changed.add(key);
      }
    }
    return changed;
  }

  /**
   * A field-rule refusal happens after the matrix allowed the request, so the interceptor would log
   * it as a success; record the refusal as the denial it is.
   */
  private void auditFieldDenial(
      Principal principal, String id, String clientIp, ResourceContext.Delegation delegation) {
    audit.emit(
        AuthzAudit.fromDecision(
            clock,
            "clinical",
            principal,
            AuthzAudit.fhirUserType(principal),
            "update",
            "Patient/" + id,
            AuthzDecision.deny("field-not-allowed"),
            UUID.fromString(id),
            null,
            clientIp,
            null,
            null,
            null,
            delegation));
  }
}
