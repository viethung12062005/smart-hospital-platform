package org.shp.document.app;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC-SHA256 signer for same-origin document download links ({@code GET
 * /api/v1/documents/{id}/content?exp=...&sig=...}). Binds the expiry timestamp to both the document
 * id and the authenticated caller subject so a link cannot be extended, replayed for another
 * document, or reused by another user.
 */
public final class ContentLinkSigner {
  public static final int MIN_KEY_BYTES = 32;
  private static final String ALGORITHM = "HmacSHA256";
  private static final String DOMAIN_PREFIX = "shp-doc-content-v1\n";

  private final byte[] key;

  public ContentLinkSigner(byte[] key) {
    Objects.requireNonNull(key, "key");
    if (key.length < MIN_KEY_BYTES) {
      throw new IllegalArgumentException(
          "Content link signing key must be at least " + MIN_KEY_BYTES + " bytes.");
    }
    this.key = key.clone();
  }

  public static ContentLinkSigner ephemeral() {
    byte[] random = new byte[MIN_KEY_BYTES];
    new SecureRandom().nextBytes(random);
    return new ContentLinkSigner(random);
  }

  /** Builds a signed same-origin content path valid strictly before {@code expiresAt}. */
  public String signPath(String documentId, String subject, Instant expiresAt) {
    Objects.requireNonNull(documentId, "documentId");
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(expiresAt, "expiresAt");
    if (hasLineBreak(documentId) || hasLineBreak(subject)) {
      throw new IllegalArgumentException("documentId and subject must not contain a line break.");
    }
    long expMillis = expiresAt.toEpochMilli();
    String sig = mac(documentId, subject, expMillis);
    return "/api/v1/documents/" + documentId + "/content?exp=" + expMillis + "&sig=" + sig;
  }

  /**
   * Returns {@code true} only when {@code expParam} and {@code sigParam} are well-formed, the HMAC
   * matches {@code (documentId, subject, exp)}, and {@code now} is strictly before the expiry.
   */
  public boolean verify(
      String documentId, String subject, String expParam, String sigParam, Instant now) {
    if (documentId == null
        || subject == null
        || expParam == null
        || sigParam == null
        || expParam.isBlank()
        || sigParam.isBlank()
        || now == null
        || hasLineBreak(documentId)
        || hasLineBreak(subject)) {
      return false;
    }
    long expMillis;
    try {
      expMillis = Long.parseLong(expParam);
    } catch (NumberFormatException e) {
      return false;
    }
    byte[] expected = macBytes(documentId, subject, expMillis);
    byte[] provided;
    try {
      provided = Base64.getUrlDecoder().decode(sigParam);
    } catch (IllegalArgumentException e) {
      return false;
    }
    if (!MessageDigest.isEqual(expected, provided)) {
      return false;
    }
    return now.isBefore(Instant.ofEpochMilli(expMillis));
  }

  /** A line break separates the signed fields, so a value containing one would be ambiguous. */
  private static boolean hasLineBreak(String value) {
    return value.indexOf('\n') >= 0;
  }

  private String mac(String documentId, String subject, long expMillis) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(macBytes(documentId, subject, expMillis));
  }

  private byte[] macBytes(String documentId, String subject, long expMillis) {
    try {
      Mac mac = Mac.getInstance(ALGORITHM);
      mac.init(new SecretKeySpec(key, ALGORITHM));
      String payload = DOMAIN_PREFIX + documentId + "\n" + subject + "\n" + expMillis;
      return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to compute content link HMAC", e);
    }
  }
}
