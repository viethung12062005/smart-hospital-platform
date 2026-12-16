package org.shp.audit.domain;

/** Lifecycle of an asynchronous audit CSV export (A2/A3). */
public enum AuditExportStatus {
  PENDING,
  RUNNING,
  COMPLETED,
  FAILED,
  EXPIRED;

  public boolean active() {
    return this == PENDING || this == RUNNING;
  }
}
