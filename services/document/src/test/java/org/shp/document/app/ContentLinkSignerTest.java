package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ContentLinkSignerTest {
  private static final Instant EXPIRES_AT = Instant.parse("2026-01-01T00:05:00Z");
  private static final Instant BEFORE = EXPIRES_AT.minusMillis(1);
  private static final String EXP = Long.toString(EXPIRES_AT.toEpochMilli());

  private final ContentLinkSigner signer = ContentLinkSigner.ephemeral();

  private String sig(String documentId, String subject) {
    String path = signer.signPath(documentId, subject, EXPIRES_AT);
    return path.substring(path.indexOf("&sig=") + "&sig=".length());
  }

  @Test
  void aLinkIsValidUntilJustBeforeItsExpiry() {
    String sig = sig("doc-1", "user-1");
    assertThat(signer.verify("doc-1", "user-1", EXP, sig, BEFORE)).isTrue();
    assertThat(signer.verify("doc-1", "user-1", EXP, sig, EXPIRES_AT)).isFalse();
  }

  @Test
  void aLinkIsBoundToItsDocumentAndUser() {
    String sig = sig("doc-1", "user-1");
    assertThat(signer.verify("doc-2", "user-1", EXP, sig, BEFORE)).isFalse();
    assertThat(signer.verify("doc-1", "user-2", EXP, sig, BEFORE)).isFalse();
  }

  @Test
  void aLineBreakCannotShiftTheSignedFields() {
    assertThatThrownBy(() -> signer.signPath("doc-1\nx", "user-1", EXPIRES_AT))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> signer.signPath("doc-1", "x\nuser-1", EXPIRES_AT))
        .isInstanceOf(IllegalArgumentException.class);
    String sig = sig("doc-1", "user-1");
    assertThat(signer.verify("doc-1\nuser-1", "", EXP, sig, BEFORE)).isFalse();
    assertThat(signer.verify("doc-1", "user-1\n", EXP, sig, BEFORE)).isFalse();
  }
}
