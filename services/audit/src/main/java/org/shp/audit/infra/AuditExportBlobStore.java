package org.shp.audit.infra;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.options.BlockBlobSimpleUploadOptions;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.web.errors.ShpException;

/** Private CSV storage and short-lived read-only download links. */
public class AuditExportBlobStore {

  public static final String CONTAINER = "audit-exports";

  private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);

  private final BlobServiceClient service;
  private final boolean userDelegation;
  private final boolean createContainer;
  private final Clock clock;

  private volatile boolean containerReady;

  public AuditExportBlobStore(
      BlobServiceClient service, boolean userDelegation, boolean createContainer, Clock clock) {

    this.service = service;
    this.userDelegation = userDelegation;
    this.createContainer = createContainer;
    this.clock = clock;
  }

  public record SignedUrl(String url, Instant expiresAt) {}

  /** Deterministic blob name containing no patient or user information. */
  public static String blobName(String exportId) {
    return UUID.fromString(exportId).toString() + ".csv";
  }

  /** Uploads the generated CSV into the private export container. */
  public String put(String exportId, byte[] csv) {

    String name = blobName(exportId);

    try {
      blob(name)
          .getBlockBlobClient()
          .uploadWithResponse(
              new BlockBlobSimpleUploadOptions(new ByteArrayInputStream(csv), csv.length)
                  .setHeaders(
                      new BlobHttpHeaders()
                          .setContentType("text/csv; charset=utf-8")
                          .setContentDisposition("attachment; filename=\"audit-export.csv\"")
                          .setCacheControl("no-store")),
              null,
              null);

      return name;

    } catch (RuntimeException e) {
      throw unavailable();
    }
  }

  /**
   * Issues a read-only SAS for exactly one blob.
   *
   * <p>The link cannot outlive the export's retention deadline.
   */
  public SignedUrl downloadUrl(String blobName, Instant exportExpiresAt) {

    Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);

    Instant expiry = now.plus(AuditExportRequest.DOWNLOAD_TTL);

    if (exportExpiresAt.isBefore(expiry)) {
      expiry = exportExpiresAt.truncatedTo(ChronoUnit.SECONDS);
    }

    if (!expiry.isAfter(clock.instant())) {
      throw new ShpException("not-found", "Audit export has expired");
    }

    try {
      BlobClient blob = blob(blobName);

      if (!blob.exists()) {
        throw new ShpException("not-found");
      }

      OffsetDateTime start = OffsetDateTime.ofInstant(now.minus(CLOCK_SKEW), ZoneOffset.UTC);

      OffsetDateTime end = OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC);

      var permissions = new BlobSasPermission().setReadPermission(true);

      var values =
          new BlobServiceSasSignatureValues(end, permissions)
              .setStartTime(start)
              .setContentDisposition("attachment; filename=\"audit-export.csv\"")
              .setCacheControl("no-store");

      String sas;

      if (userDelegation) {

        var key = service.getUserDelegationKey(start, end);

        sas = blob.generateUserDelegationSas(values, key);

      } else {

        sas = blob.generateSas(values);
      }

      return new SignedUrl(blob.getBlobUrl() + "?" + sas, expiry);

    } catch (ShpException e) {
      throw e;
    } catch (RuntimeException e) {
      throw unavailable();
    }
  }

  /** Opens a streaming read of an export blob if it exists and has not expired. */
  public java.io.InputStream openStream(String blobName, Instant exportExpiresAt) {
    if (!exportExpiresAt.isAfter(clock.instant())) {
      throw new ShpException("not-found", "Audit export has expired");
    }
    try {
      BlobClient blob = blob(blobName);
      if (!blob.exists()) {
        throw new ShpException("not-found");
      }
      return blob.openInputStream();
    } catch (ShpException e) {
      throw e;
    } catch (RuntimeException e) {
      throw unavailable();
    }
  }

  /** Deletes a report. An already missing blob is harmless. */
  public boolean delete(String blobName) {

    try {
      return blob(blobName).deleteIfExists();

    } catch (BlobStorageException e) {

      if (e.getStatusCode() == 404) {
        return false;
      }

      throw unavailable();

    } catch (RuntimeException e) {
      throw unavailable();
    }
  }

  private BlobClient blob(String name) {

    if (name == null || !name.endsWith(".csv")) {
      throw new IllegalArgumentException("Invalid audit export blob name");
    }

    String id = name.substring(0, name.length() - 4);

    if (!blobName(id).equals(name)) {
      throw new IllegalArgumentException("Invalid audit export blob name");
    }

    BlobContainerClient container = service.getBlobContainerClient(CONTAINER);

    if (createContainer && !containerReady) {

      synchronized (this) {
        if (!containerReady) {
          container.createIfNotExists();
          containerReady = true;
        }
      }
    }

    return container.getBlobClient(name);
  }

  private static ShpException unavailable() {

    return new ShpException("dependency-unavailable", "Audit export storage is unavailable");
  }
}
