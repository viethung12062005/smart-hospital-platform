package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.DocumentFileValidator;

class DocumentFileValidatorTest {

  private static final byte[] PDF =
      "%PDF-1.7\nSynthetic document\n%%EOF".getBytes(StandardCharsets.US_ASCII);

  private static final byte[] JPEG = {
    (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10
  };

  private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

  @Test
  void acceptsMatchingPdfSignature() {
    assertThat(matches(PDF, "application/pdf")).isTrue();
  }

  @Test
  void acceptsMatchingJpegSignature() {
    assertThat(matches(JPEG, "image/jpeg")).isTrue();
  }

  @Test
  void acceptsMatchingPngSignature() {
    assertThat(matches(PNG, "image/png")).isTrue();
  }

  @Test
  void rejectsSizeMismatch() {
    assertThat(
            DocumentFileValidator.matches(
                PDF, PDF.length + 1L, DocumentFileValidator.sha256(PDF), "application/pdf"))
        .isFalse();
  }

  @Test
  void rejectsHashMismatch() {
    assertThat(DocumentFileValidator.matches(PDF, PDF.length, "0".repeat(64), "application/pdf"))
        .isFalse();
  }

  @Test
  void rejectsExecutableRenamedToPdf() {
    byte[] executable = {0x4D, 0x5A, 0x00, 0x00};

    assertThat(matches(executable, "application/pdf")).isFalse();
  }

  @Test
  void rejectsPdfDeclaredAsPng() {
    assertThat(matches(PDF, "image/png")).isFalse();
  }

  @Test
  void rejectsTruncatedMagicBytes() {
    byte[] truncated = {(byte) 0x89, 0x50, 0x4E, 0x47};

    assertThat(matches(truncated, "image/png")).isFalse();
  }

  @Test
  void rejectsEmptyContent() {
    assertThat(matches(new byte[0], "application/pdf")).isFalse();
  }

  @Test
  void rejectsNullContent() {
    assertThat(DocumentFileValidator.matches(null, 1L, "0".repeat(64), "application/pdf"))
        .isFalse();
  }

  @Test
  void rejectsOversizedContent() {
    byte[] oversized = new byte[(int) DocumentFileValidator.MAX_SIZE + 1];

    assertThat(
            DocumentFileValidator.matches(
                oversized, oversized.length, "0".repeat(64), "application/pdf"))
        .isFalse();
  }

  @Test
  void calculatesKnownSha256() {
    assertThat(DocumentFileValidator.sha256("test".getBytes(StandardCharsets.UTF_8)))
        .isEqualTo("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08");
  }

  private static boolean matches(byte[] data, String contentType) {
    return DocumentFileValidator.matches(
        data, data.length, DocumentFileValidator.sha256(data), contentType);
  }
}
