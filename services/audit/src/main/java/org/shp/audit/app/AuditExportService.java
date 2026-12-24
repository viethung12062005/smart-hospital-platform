package org.shp.audit.app;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import org.shp.audit.domain.AuditExport;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.audit.domain.AuditExportStatus;
import org.shp.audit.infra.AuditExportBlobStore;
import org.shp.audit.infra.AuditExportRepository;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Application service for asynchronous audit report exports. */
@Service
public class AuditExportService {

  private final AuditExportRepository repository;
  private final ObjectProvider<AuditExportBlobStore> blobStore;
  private final Clock clock;

  public AuditExportService(
      AuditExportRepository repository,
      ObjectProvider<AuditExportBlobStore> blobStore,
      Clock clock) {

    this.repository = repository;
    this.blobStore = blobStore;
    this.clock = clock;
  }

  public record CreatedExport(String exportId) {}

  public record ExportState(
      String exportId,
      AuditExportStatus status,
      String downloadUrl,
      Instant downloadExpiresAt,
      Instant expiresAt,
      Long rowCount,
      String errorCode) {}

  /** Reserves a slot and persists the job before returning its ID. */
  public CreatedExport create(String owner, AuditExportRequest request, boolean hideReason) {

    AuditExport job = repository.create(owner, request, hideReason);

    return new CreatedExport(job.id());
  }

  /** Does not reveal whether a job belongs to another user. */
  public AuditExport findOwned(String id, String owner) {

    return repository.findOwned(id, owner).orElseThrow(() -> new ShpException("not-found"));
  }

  /**
   * Returns status and issues a fresh SAS only for a completed, unexpired export.
   *
   * <p>The caller must first verify ownership and current authorization.
   */
  public ExportState status(AuditExport job) {

    AuditExportStatus status = job.status();

    if (status == AuditExportStatus.COMPLETED) {

      if (job.expiresAt() == null || job.blobName() == null) {

        throw new ShpException("dependency-unavailable", "Invalid completed export state");
      }

      if (!job.expiresAt().isAfter(clock.instant())) {

        status = AuditExportStatus.EXPIRED;

      } else {

        var link = download(job);

        return new ExportState(
            job.id(), status, link.url(), link.expiresAt(), job.expiresAt(), job.rowCount(), null);
      }
    }

    return new ExportState(
        job.id(), status, null, null, job.expiresAt(), job.rowCount(), job.errorCode());
  }

  /**
   * Opens a download stream for a completed, unexpired export.
   *
   * <p>The caller must first verify ownership and current authorization.
   */
  public InputStream openDownload(AuditExport job) {

    if (job.status() != AuditExportStatus.COMPLETED) {
      throw new ShpException("invalid-state-transition", "Audit export is not ready for download");
    }

    if (job.expiresAt() == null || job.blobName() == null) {
      throw new ShpException("dependency-unavailable", "Invalid completed export state");
    }

    if (!job.expiresAt().isAfter(clock.instant())) {
      throw new ShpException("not-found", "Audit export has expired");
    }

    try {
      return blobStore.getObject().openStream(job.blobName(), job.expiresAt());

    } catch (ShpException e) {
      throw e;

    } catch (RuntimeException e) {
      throw new ShpException("dependency-unavailable", "Audit export storage is unavailable");
    }
  }

  private AuditExportBlobStore.SignedUrl download(AuditExport job) {

    try {
      return blobStore.getObject().downloadUrl(job.blobName(), job.expiresAt());

    } catch (ShpException e) {
      throw e;

    } catch (RuntimeException e) {

      throw new ShpException("dependency-unavailable", "Audit export storage is unavailable");
    }
  }
}
