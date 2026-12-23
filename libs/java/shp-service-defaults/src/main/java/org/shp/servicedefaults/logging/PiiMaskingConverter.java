package org.shp.servicedefaults.logging;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Masks PII/PHI in a log message before it is written (NFR-O4, NFR-SEC13).
 *
 * <p>This is a SECOND line of defense: the primary defense is not logging PII in the first place.
 * Names and addresses cannot be caught by patterns, so those values must be removed where the log
 * record is produced.
 *
 * <p>Patterns mirror {@code shp_platform.pii} (Python), longest/specific first.
 */
public final class PiiMaskingConverter extends MessageConverter {

  /** Common replacement token — does not reveal which kind of value was masked. */
  public static final String REDACTED = "[REDACTED]";

  private static final List<Pattern> PATTERNS =
      List.of(
          // credentials first, so that a token is replaced whole before any other pattern sees it:
          // "Bearer <token>" in any case, and a bare JWT (its header always starts with "eyJ").
          // Possessive quantifiers and the lookbehind keep the match linear on long input.
          Pattern.compile("(?i)\\bBearer[ \\t]++[A-Za-z0-9._~+/-]+=*"),
          Pattern.compile(
              "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]*+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*+"),
          // email: the whole local part ("o'brien", "user%tag", "nguyễn") is masked. A domain label
          // ends in a word character, so a dash or dot after the address is left out of the match.
          // UNICODE_CHARACTER_CLASS makes \w and \b match Python's Unicode behaviour.
          // Possessive quantifiers keep the domain from recursing deeply (StackOverflowError
          // on "x@a.b.a.b...") and from backtracking; the lookbehind starts a match only at the
          // beginning of a run (\b goes quadratic on "a.b.c...").
          Pattern.compile(
              "(?<![\\w.+'%-])[\\w.+'%-]+@\\w++(?:-++\\w++)*+(?:\\.\\w++(?:-++\\w++)*+)++\\b",
              Pattern.UNICODE_CHARACTER_CLASS),
          // national id: CCCD 12 digits, CMND 9 digits, also written in groups
          // (4-4-4 or 3-3-3-3 for CCCD) with one kind of separator (space, dot or dash), not part
          // of a longer run of numbers (CLN-32 found "0000 8506 7890" passing). A 12-digit CCCD
          // starts with 0, so a grouped form must start with 0: "120 130 140" or "123.456.789 đ"
          // are readings and amounts, not IDs. Same rule as shp_platform.pii (NATIONAL_ID); the
          // 3-3-3 form of a 9-digit CMND is not matched in either language.
          Pattern.compile(
              "(?<!\\d)(?:\\d{12}|\\d{9})(?!\\d)"
                  + "|(?<!\\d)(?<!\\d[ .-])(?:0\\d{3}([ .-])\\d{4}\\1\\d{4}"
                  + "|0\\d{2}([ .-])\\d{3}\\2\\d{3}\\2\\d{3})(?!\\d)(?![ .-]\\d)"),
          // UUID (record id)
          Pattern.compile(
              "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b"),
          // insurance card number (BHYT): 2 letters + 13 digits
          Pattern.compile("\\b[A-Z]{2}\\d{13}\\b"),
          // Vietnamese phone number
          Pattern.compile("(?<![\\w+])(?:\\+?84|0)(?:[\\s.-]?\\d){9}(?!\\d)"),
          // date
          Pattern.compile("\\b(?:\\d{1,2}[/-]\\d{1,2}[/-]\\d{4}|\\d{4}-\\d{2}-\\d{2})\\b"));

  @Override
  public String convert(ILoggingEvent event) {
    return mask(event.getFormattedMessage());
  }

  public static String mask(String message) {
    if (message == null) {
      return null;
    }
    for (Pattern pattern : PATTERNS) {
      message = pattern.matcher(message).replaceAll(REDACTED);
    }
    return message;
  }
}
