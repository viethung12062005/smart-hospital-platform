package org.shp.document.app;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.TimeZone;
import org.bson.Document;
import org.hl7.fhir.r4.model.Attachment;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.DocumentReference;
import org.hl7.fhir.r4.model.InstantType;
import org.hl7.fhir.r4.model.Reference;
import org.shp.fhir.FhirJson;

/**
 * The stored document as the {@code DocumentReference} that D3 and D4 return (01 §4.10). The
 * attachment describes the file and never carries a URL: download links are issued by D5 only. No
 * content is returned until the scan has made the file {@code available} (10 §D2).
 */
public final class DocumentResources {
  private static final String AVAILABLE = "available";

  private DocumentResources() {}

  public static DocumentReference toResource(Document stored) {
    DocumentReference out =
        FhirJson.parse(
            stored.get("resource", Document.class).toJson(), DocumentReference.class);
    out.setId(stored.getString("_id"));
    out.getMeta()
        .setVersionId(String.valueOf(stored.get("versionId", Number.class).longValue()));
    out.getMeta().setLastUpdatedElement(instant(stored.getDate("lastUpdated")));
    Document search = stored.get("search", Document.class);
    out.setDateElement(instant(search.getDate("date")));
    String encounter = search.getString("encounterId");
    if (encounter != null) {
      out.getContext()
          .setEncounter(new ArrayList<>())
          .addEncounter(new Reference("Encounter/" + encounter));
    }
    out.setContent(new ArrayList<>());
    if (AVAILABLE.equals(stored.get("processing", Document.class).getString("state"))) {
      out.addContent().setAttachment(attachment(stored, out.getDescription()));
    }
    return out;
  }

  private static Attachment attachment(Document stored, String title) {
    Document blob = stored.get("blob", Document.class);
    Attachment a = new Attachment();
    a.setContentType(blob.getString("contentType"));
    a.setSize(blob.get("size", Number.class).intValue());
    String sha1 = blob.getString("sha1");
    if (sha1 != null) {
      a.setHash(Base64.getDecoder().decode(sha1));
    }
    a.setTitle(title);
    DateTimeType creation = new DateTimeType(stored.getDate("createdAt"));
    creation.setTimeZone(TimeZone.getTimeZone("UTC"));
    a.setCreationElement(creation);
    return a;
  }

  private static InstantType instant(Date value) {
    InstantType out = new InstantType(value);
    out.setTimeZone(TimeZone.getTimeZone("UTC"));
    return out;
  }
}
