package org.shp.document.domain;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Validates the actual contents of an uploaded clinical document (D2). Client-declared content
 * type, size and SHA-256 are not trusted.
 */
public final class DocumentFileValidator {

  private static final byte[] PDF = {0x25, 0x50, 0x44, 0x46, 0x2D};

  private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

  private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

  public static final long MAX_SIZE = 20_971_520L;

  private DocumentFileValidator() {}

  public static boolean matches(
      byte[] content, long expectedSize, String expectedSha256, String expectedContentType) {

    if (content == null
        || expectedSize <= 0
        || expectedSize > MAX_SIZE
        || content.length != expectedSize
        || expectedSha256 == null
        || expectedContentType == null) {
      return false;
    }

    return expectedContentType.equals(detectContentType(content))
        && expectedSha256.equalsIgnoreCase(sha256(content));
  }

  public static String detectContentType(byte[] content) {
    if (content == null) {
      return null;
    }

    if (startsWith(content, PDF)) {
      return "application/pdf";
    }

    if (startsWith(content, JPEG)) {
      return "image/jpeg";
    }

    if (startsWith(content, PNG)) {
      return "image/png";
    }

    return null;
  }

  public static String sha256(byte[] content) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static boolean startsWith(byte[] content, byte[] signature) {

    if (content.length < signature.length) {
      return false;
    }

    for (int i = 0; i < signature.length; i++) {
      if (content[i] != signature[i]) {
        return false;
      }
    }

    return true;
  }
}
