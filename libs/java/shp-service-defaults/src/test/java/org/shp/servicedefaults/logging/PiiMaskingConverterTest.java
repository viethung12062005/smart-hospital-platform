package org.shp.servicedefaults.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TC-SEC-11 / NFR-O4: a log message must not contain PII/PHI. Verifies that PiiMaskingConverter
 * masks email, phone, CCCD/CMND, BHYT, date and UUID in the message before it is written.
 */
class PiiMaskingConverterTest {

  private final PiiMaskingConverter converter = new PiiMaskingConverter();

  private String mask(String message) {
    ILoggingEvent event = mock(ILoggingEvent.class);
    when(event.getFormattedMessage()).thenReturn(message);
    return converter.convert(event);
  }

  @Test
  void masksAllPiiCategoriesInOneMessage() {
    String message =
        "Patient born 12/03/1980, phone 0912 345 678, "
            + "email an.nguyen@example.com, national id 001080012345, "
            + "insurance card DN4790123456789, record id 550e8400-e29b-41d4-a716-446655440000";

    String masked = mask(message);

    assertThat(masked)
        .doesNotContain("an.nguyen@example.com")
        .doesNotContain("0912 345 678")
        .doesNotContain("001080012345")
        .doesNotContain("DN4790123456789")
        .doesNotContain("12/03/1980")
        .doesNotContain("550e8400-e29b-41d4-a716-446655440000")
        .contains("[REDACTED]");
  }

  @Test
  void leavesOrdinaryTextIntact() {
    String message = "Appointment booked successfully, no sensitive data here.";

    assertThat(mask(message)).isEqualTo(message);
  }

  @Test
  void masksPhoneWithVietnamCountryCode() {
    assertThat(mask("Contact +84912345678 for support"))
        .doesNotContain("+84912345678")
        .contains("[REDACTED]");
  }

  @Test
  void masksNineDigitCmnd() {
    assertThat(mask("Legacy CMND 012345678")).doesNotContain("012345678").contains("[REDACTED]");
  }

  @Test
  void masksBearerTokenInAnyCase() {
    String masked = mask("Calling API with Authorization: Bearer abc.DEF-ghi_jkl+mno/pqr==");
    assertThat(masked)
        .doesNotContain("abc.DEF-ghi_jkl+mno/pqr")
        .startsWith("Calling API with Authorization: [REDACTED]");
    assertThat(mask("retry with bearer tok123")).isEqualTo("retry with [REDACTED]");
  }

  @Test
  void masksBareJwtWithoutBearerPrefix() {
    // synthetic token: header {"alg":"HS256"}, payload {"sub":"test"}, arbitrary signature
    String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c3ludGhldGljLXNpZw";
    assertThat(mask("token=" + jwt + " rejected")).isEqualTo("token=[REDACTED] rejected");
  }

  @Test
  void credentialPatternsStayLinearOnLongInput() {
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () -> {
          mask("eyJ-".repeat(50_000));
          mask("a.".repeat(50_000));
          mask("Bearer" + " ".repeat(100_000) + "!");
          mask("Bearer a".repeat(50_000));
        });
  }

  @Test
  void masksNationalIdWrittenInGroups() {
    // CCCD (12 digits) and CMND (9 digits) as people write them: groups separated by a space, a dot
    // or a dash
    // (same cases as shp_platform.pii, test_pii_synthetic.py)
    for (String id :
        List.of(
            "079 085 001 234",
            "0790.8500.1234",
            "0790-8500-1234",
            "079 085 001 234".replace(' ', '.'),
            "012 345 678",
            "012.345.678",
            "012-345-678")) {
      assertThat(mask("national id " + id + " end")).isEqualTo("national id [REDACTED] end");
    }
  }

  @Test
  void leavesNonIdentifierNumbersReadable() {
    // timestamps, durations, epoch values, trace and span ids, vitals and grouped numbers that are
    // not an ID
    for (String text :
        List.of(
            "started at 10:30:15.123, took 1234 ms",
            "duration 123.456 ms, 12.5 s",
            "epoch 1763630415123 and 1763630415",
            "trace 4bf92f3577b34da6a3ce929d0e0e4736 span 00f067aa0ba902b7",
            "card 1234 5678 9012 3456 is not an ID",
            "huyết áp 120/80 mmHg, nhiệt độ 37.2 độ",
            "tổng 1.234.567 đ, mã 12 34 56")) {
      assertThat(mask(text)).isEqualTo(text);
    }
  }

  @Test
  void masksEmailWithApostropheOrPercentInLocalPart() {
    assertThat(mask("mail o'brien@example.org now")).isEqualTo("mail [REDACTED] now");
    assertThat(mask("mail user%tag@example.org now")).isEqualTo("mail [REDACTED] now");
  }

  @Test
  void masksEmailWithNonAsciiLetters() {
    assertThat(mask("mail nguyễn@example.vn now")).isEqualTo("mail [REDACTED] now");
    assertThat(mask("mail nguyễn.văn@ví-dụ.vn now")).isEqualTo("mail [REDACTED] now");
  }

  @Test
  void emailPatternDoesNotRecurseDeeplyOnLongDomain() {
    String text = "x@" + "a.b.".repeat(100_000);
    // the converter is called directly: a Mockito mock inside the timed block would count class
    // loading
    String masked =
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> PiiMaskingConverter.mask(text));
    assertThat(masked).startsWith("[REDACTED]").doesNotContain("a.b");
  }

  @Test
  void returnsNullForNullMessage() {
    assertThat(converter.convert(mock(ILoggingEvent.class))).isNull();
  }
}
