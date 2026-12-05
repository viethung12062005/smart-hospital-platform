package org.shp.audit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import java.io.PrintStream;
import java.time.Clock;
import java.util.Map;
import org.shp.audit.config.AuditBlobConfig;
import org.shp.audit.config.AuditBlobProperties;
import org.shp.audit.config.AuditIntegrityProperties;
import org.shp.audit.domain.ChainVerifier;
import org.shp.audit.infra.WormChainReader;
import org.slf4j.LoggerFactory;

/**
 * {@code audit-verify}: walks every hash chain of the audit container and prints each break with
 * its location (05-storage-audit-blob §1.2, "Integrity check"). Read-only; it needs neither MongoDB
 * nor the running service, so it has no anchors and cannot see that the newest batches were
 * removed.
 *
 * <p>Exit code: {@link #OK} intact, {@link #BROKEN} at least one break, {@link #FAILED} the check
 * could not run.
 */
public final class AuditVerifyTool {

  static final int OK = 0;
  static final int BROKEN = 1;
  static final int FAILED = 2;

  private AuditVerifyTool() {}

  public static void main(String[] args) {
    if (LoggerFactory.getILoggerFactory() instanceof LoggerContext logging) {
      logging.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).setLevel(Level.WARN);
    }
    System.exit(run(System.getenv(), System.out, Clock.systemUTC()));
  }

  /** Reads the same storage settings as the service from {@code env}. */
  static int run(Map<String, String> env, PrintStream out, Clock clock) {
    try {
      var blob =
          new AuditBlobProperties(
              env.get("AZURE_STORAGE_CONNECTION_STRING"),
              env.get("SHP_AUDIT_BLOB_ACCOUNT_URL"),
              env.get("SHP_AUDIT_BLOB_CONTAINER"),
              null,
              false);
      var reader = new WormChainReader(AuditBlobConfig.containerClient(blob));
      var report =
          ChainVerifier.verify(
              reader.list(),
              reader::read,
              Map.of(),
              clock.instant(),
              new AuditIntegrityProperties(null, null, null).writeGrace());
      for (ChainVerifier.Break b : report.breaks()) {
        out.println(
            "BREAK "
                + b.type()
                + " blob="
                + b.blob()
                + (b.relatedBlob() == null ? "" : " related=" + b.relatedBlob()));
      }
      out.println(
          "chains="
              + report.chains()
              + " batches="
              + report.batches()
              + " pending="
              + report.pending()
              + " breaks="
              + report.breaks().size());
      return report.breaks().isEmpty() ? OK : BROKEN;
    } catch (RuntimeException e) {
      // Only the exception type: a storage message can echo the account or the request.
      out.println("audit-verify could not run: " + e.getClass().getSimpleName());
      return FAILED;
    }
  }
}
