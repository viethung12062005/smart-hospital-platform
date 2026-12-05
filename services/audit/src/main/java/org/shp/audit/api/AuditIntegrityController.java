package org.shp.audit.api;

import java.time.Instant;
import java.util.List;
import org.shp.audit.app.AuditIntegrityCheck;
import org.shp.audit.domain.ChainVerifier;
import org.shp.audit.domain.IntegrityResult;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A4: result of the most recent hash chain check (11-api-notification-audit-ml §2, US-050). */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditIntegrityController {

  private final AuditIntegrityCheck check;

  public AuditIntegrityController(AuditIntegrityCheck check) {
    this.check = check;
  }

  /** The A4 response; holds blob paths and counts only, never record content. */
  public record IntegrityResponse(
      String status,
      Instant checkedAt,
      int chains,
      int batches,
      int pending,
      int breakCount,
      List<ChainVerifier.Break> breaks) {

    static IntegrityResponse of(IntegrityResult r) {
      return new IntegrityResponse(
          r.status(),
          r.checkedAt(),
          r.chains(),
          r.batches(),
          r.pending(),
          r.breakCount(),
          r.breaks());
    }
  }

  /** DPO and Admin only; 404 before the first completed check. */
  @GetMapping("/integrity")
  @RequireShpAuthz(resource = "Audit", action = "read")
  public IntegrityResponse integrity() {
    return check
        .latest()
        .map(IntegrityResponse::of)
        .orElseThrow(() -> new ShpException("not-found"));
  }
}
