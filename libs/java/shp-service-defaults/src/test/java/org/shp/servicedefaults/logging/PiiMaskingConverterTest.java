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
    // The converter is called directly: a Mockito mock inside the timed block would count class
    // loading and make the check depend on machine load.
    // Growth, measured on the email pattern: with the lookbehind "a." takes about 120 ms at 60_000
    // repeats (linear, cold JVM). Without it, "a." (no "@") rescans the whole run from every start
    // position, about x4 per doubling (16.6 s at 30_000 repeats, 66 s at 60_000). So the 10 s limit
    // is about 80x above the linear time, enough room for a busy machine, and about 6x below the
    // quadratic one, so a missing lookbehind is still caught.
    List<String> inputs =
        List.of(
            "eyJ-".repeat(10_000),
            "a.".repeat(60_000),
            "Bearer" + " ".repeat(40_000) + "!",
            "Bearer a".repeat(10_000));
    // warm up on short prefixes: the first calls run interpreted and would otherwise eat the budget
    for (String input : inputs) {
      PiiMaskingConverter.mask(input.substring(0, 2_000));
    }
    assertTimeoutPreemptively(
        Duration.ofSeconds(10), () -> inputs.forEach(PiiMaskingConverter::mask));
  }

  @Test
  void masksNationalIdWrittenInGroups() {
    // CCCD (12 digits) as people write it: groups of 4-4-4 or 3-3-3-3, separated by a space, a dot
    // or a dash, with any first digit. Same rule as shp_platform.pii (see test_pii_synthetic.py).
    for (String id :
        List.of(
            "079 085 001 234",
            "0790.8500.1234",
            "0790-8500-1234",
            "079.085.001.234",
            "1234 5678 9012",
            "120 130 140 150",
            "2100 1500 1800")) {
      assertThat(mask("national id " + id + " end")).isEqualTo("national id [REDACTED] end");
    }
  }

  @Test
  void leavesNonIdentifierNumbersReadable() {
    // timestamps, durations, epoch values, trace and span ids, vitals, amounts and grouped numbers
    // that are not an ID. The 3-3-3 CMND form is not matched in either language, so clinical
    // readings and amounts such as "120 130 140" or "123.456.789 đ" stay readable.
    for (String text :
        List.of(
            "started at 10:30:15.123, took 1234 ms",
            "duration 123.456 ms, 12.5 s",
            "epoch 1763630415123 and 1763630415",
            "trace 4bf92f3577b34da6a3ce929d0e0e4736 span 00f067aa0ba902b7",
            "card 1234 5678 9012 3456 is not an ID",
            "huyết áp 120/80 mmHg, nhiệt độ 37.2 độ",
            "tổng 1.234.567 đ, mã 12 34 56",
            "tổng 100.000.000 VND, 100 000 000",
            "thanh toán 150.000.000 đ",
            "kết quả 120 130 140 ghi nhận",
            "số 123.456.789 đ và 012 345 678 không phải mã định danh")) {
      assertThat(mask(text)).isEqualTo(text);
    }
  }

  @Test
  void emailDomainEndsAtAWordCharacter() {
    // a dash or dot after the domain is punctuation, not part of the address
    assertThat(mask("mail x@y.com- now")).isEqualTo("mail [REDACTED]- now");
    assertThat(mask("mail a@b.cd- ok")).isEqualTo("mail [REDACTED]- ok");
    assertThat(mask("mail x@y.com. now")).isEqualTo("mail [REDACTED]. now");
    assertThat(mask("mail x@y.com, now")).isEqualTo("mail [REDACTED], now");
    assertThat(mask("mail x@my-host.com now")).isEqualTo("mail [REDACTED] now");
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
