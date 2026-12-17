package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.shp.notification.domain.ReminderKind;

/**
 * CLN-32 (US-075; AC-ID.4, NFR-SEC10): no CCCD in the messages notification sends. A message is
 * rendered from a versioned template that takes only named placeholders (doctor, time, place,
 * specialty, link), so any other field an event or a caller may carry, a patient comment or a
 * national ID included, never reaches the text. Every template is rendered, in both locales, with
 * such extra fields set to a fake CCCD (province 000), written plainly, with spaces and with dots.
 * The OTP messages carry only the code and the purpose (OtpSecurityLoggingIntegrationTest).
 */
class NationalIdLeakTest {
  static final String NUMBER = "000085067890";
  static final String[] FORMS = {NUMBER, "0000 8506 7890", "0000.8506.7890"};
  static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9]*)}");

  private final NotificationTemplateRenderer renderer = new NotificationTemplateRenderer();

  /** Benign values for the template's own placeholders, plus fields that hold the number. */
  Map<String, String> variables(String template) {
    Map<String, String> v = new HashMap<>();
    Matcher m = PLACEHOLDER.matcher(template);
    while (m.find()) {
      v.put(m.group(1), "value-of-" + m.group(1));
    }
    v.put("nationalId", NUMBER);
    v.put("cccd", FORMS[1]);
    v.put("comment", "Số CCCD của tôi là " + FORMS[2]);
    v.put("identifier", "urn:shp:cccd|" + NUMBER);
    return v;
  }

  static String digits(String text) {
    return text.replaceAll("\\D", "");
  }

  void assertClean(String what, String text) {
    for (String form : FORMS) {
      assertThat(text).as(what).doesNotContain(form);
    }
    assertThat(digits(text)).as(what + " (digits only)").doesNotContain(NUMBER);
  }

  @Test
  void noTemplateCarriesTheNumberWhateverTheEventHolds() {
    int rendered = 0;
    for (ReminderKind kind : ReminderKind.values()) {
      for (String locale : new String[] {"vi", "en"}) {
        String template =
            renderer.loadTemplatePath("templates/" + kind.value() + "." + locale + ".txt");
        String text = renderer.render(kind, locale, variables(template));
        if (PLACEHOLDER.matcher(template).find()) {
          assertThat(text).as(kind + " " + locale).contains("value-of-"); // the template did render
        }
        assertClean(kind + " " + locale, text);
        rendered++;
      }
    }
    assertThat(rendered).isEqualTo(ReminderKind.values().length * 2);
  }

  @Test
  void theRescheduleNoticeDoesNotCarryItEither() {
    for (String locale : new String[] {"vi", "en"}) {
      String template =
          renderer.loadTemplatePath("templates/reschedule-confirmation." + locale + ".txt");
      String text = renderer.renderReschedule(locale, variables(template));
      assertClean("reschedule " + locale, text);
    }
  }
}
