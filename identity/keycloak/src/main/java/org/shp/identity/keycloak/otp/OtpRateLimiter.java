package org.shp.identity.keycloak.otp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.BiPredicate;

/**
 * Sliding-window limit of code requests per destination and per client IP (IAM-09). Every accepted
 * request occupies one of {@code limit} slots that expires after the window; claiming a slot is an
 * atomic put-if-absent in Keycloak's single-use object store, so the limit holds across a cluster.
 * Keys hold hashes, never the number or address itself.
 */
public final class OtpRateLimiter {
  public record Limits(int perDestination, int perIp, long windowSeconds) {
    public static final Limits DEFAULT = new Limits(5, 20, 3600);
  }

  private final Limits limits;
  private final BiPredicate<String, Long> claim;

  /**
   * @param claim stores a key for a number of seconds; false when the key already exists
   */
  public OtpRateLimiter(Limits limits, BiPredicate<String, Long> claim) {
    this.limits = limits;
    this.claim = claim;
  }

  /** Counts one request, or throws {@link OtpRateLimitedException}. */
  public void acquire(String destination, String clientIp) {
    // IP first: a blocked client must not use up the allowance of somebody else's number.
    if (clientIp != null && !clientIp.isBlank() && !claimSlot("ip", clientIp, limits.perIp())) {
      throw new OtpRateLimitedException("too many code requests from this client");
    }
    if (!claimSlot("dest", destination, limits.perDestination())) {
      throw new OtpRateLimitedException("too many code requests for this destination");
    }
  }

  private boolean claimSlot(String kind, String value, int limit) {
    String prefix = "shp-otp:" + kind + ':' + hash(value) + ':';
    for (int slot = 0; slot < limit; slot++) {
      if (claim.test(prefix + slot, limits.windowSeconds())) {
        return true;
      }
    }
    return false;
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
