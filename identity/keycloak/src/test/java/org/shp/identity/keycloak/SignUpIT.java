package org.shp.identity.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The sign-up flow on a real Keycloak 26.8.3 with the local realm (IAM-08, ADR-0017): phone number
 * or email, terms of use, an ownership code, then the account. Codes come from the test-only
 * provider in {@code shp-keycloak-test-otp.jar}, which plays notification N8/N9 (IAM-04).
 */
@Testcontainers(disabledWithoutDocker = true)
class SignUpIT {
  private static final String PASSPHRASE = "synthetic test phrase 0002";
  private static KeycloakEnvironment env;

  @BeforeAll
  static void start() throws Exception {
    env = new KeycloakEnvironment().start();
    env.allowRegistration();
  }

  @AfterAll
  static void stop() {
    if (env != null) {
      env.close();
    }
  }

  /** Opens the sign-up page from the login page, as a person does. */
  private static Browser signUpPage(String acceptLanguage) throws Exception {
    return new Browser(acceptLanguage).openLogin(env.issuer()).follow("login-actions/registration");
  }

  private static Browser submitIdentifier(String identifier) throws Exception {
    return signUpPage(null)
        .submit(
            "shp-register-identifier-form",
            Map.of("identifier", identifier, "termsAccepted", "on"));
  }

  private static String code(String destination) {
    String[] parts = env.lastCode(destination).split(" ");
    return parts[parts.length - 1];
  }

  @Test
  void signUpIsVietnameseByDefaultAndEnglishOnRequest() throws Exception {
    var vi = signUpPage(null);
    assertThat(vi.status()).isEqualTo(200);
    assertThat(vi.page())
        .contains("lang=\"vi\"")
        .contains("Đăng ký tài khoản")
        .contains("Địa chỉ email")
        .contains("Điều khoản sử dụng")
        .contains("Tôi đã đọc và đồng ý với Điều khoản sử dụng");
    var en = signUpPage("en");
    assertThat(en.page())
        .contains("lang=\"en\"")
        .contains("Create an account")
        .contains("Email address")
        .contains("I have read and accept the Terms of use");
  }

  @Test
  void termsAndAValidIdentifierAreRequiredAndNothingIsSentWithoutThem() throws Exception {
    var noTerms =
        signUpPage(null)
            .submit("shp-register-identifier-form", Map.of("identifier", "no-terms@example.test"));
    assertThat(noTerms.page())
        .contains("Bạn cần đồng ý với Điều khoản sử dụng để tiếp tục.")
        .contains("shp-register-identifier-form");
    var badNumber =
        signUpPage(null)
            .submit(
                "shp-register-identifier-form",
                Map.of("identifier", "0123", "termsAccepted", "on"));
    assertThat(badNumber.page())
        .contains("Nhập địa chỉ email hợp lệ.")
        .doesNotContain("shp-register-code-form");
  }

  @Test
  void phoneOnlySignUpIsRefusedAndNeverShowsCodeSent() throws Exception {
    var vi =
        signUpPage(null)
            .submit(
                "shp-register-identifier-form",
                Map.of("identifier", "0901 234 501", "termsAccepted", "on"));
    assertThat(vi.page())
        .contains("Hiện hệ thống chỉ gửi mã xác minh qua email. Vui lòng nhập địa chỉ email.")
        .contains("shp-register-identifier-form")
        .doesNotContain("shp-register-code-form")
        .doesNotContain("shp-code-sent");

    var en =
        signUpPage("en")
            .submit(
                "shp-register-identifier-form",
                Map.of("identifier", "0901 234 501", "termsAccepted", "on"));
    assertThat(en.page())
        .contains(
            "Verification codes are currently sent by email only. Please enter an email address.")
        .contains("shp-register-identifier-form")
        .doesNotContain("shp-register-code-form")
        .doesNotContain("shp-code-sent");
  }

  @Test
  void aNewEmailIsStoredOnlyAfterItsCodeAndPhoneChangeIsRefused() throws Exception {
    var b = submitIdentifier("contact-old@example.test");
    b.submit("shp-register-code-form", Map.of("code", code("contact-old@example.test")));
    b.submit(
        "shp-register-password-form",
        Map.of("password", PASSPHRASE, "password-confirm", PASSPHRASE));

    b.open(
        env.issuer()
            + "/protocol/openid-connect/auth?client_id=shp-web&response_type=code&scope=openid"
            + "&redirect_uri="
            + KeycloakEnvironment.enc(Browser.REDIRECT)
            + "&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGjSstw-cM"
            + "&code_challenge_method=S256&kc_action=shp-change-contact");
    // Phone-only contact change is refused and never shows code sent.
    b.submit("shp-change-contact-form", Map.of("identifier", "0901 234 591"));
    assertThat(b.page())
        .contains("Hiện hệ thống chỉ gửi mã xác minh qua email")
        .doesNotContain("shp-code-sent");

    // Email contact change works after verification and is audited.
    b.submit("shp-change-contact-form", Map.of("identifier", "contact-new@example.test"));
    assertThat(env.lastCode("contact-new@example.test")).startsWith("change-phone email ");
    String users =
        env.admin("GET", "/users?username=contact-old%40example.test&exact=true", null).body();
    assertThat(JsonPath.<List<String>>read(users, "$[*].username"))
        .containsExactly("contact-old@example.test");

    b.submit("shp-change-contact-form", Map.of("code", code("contact-new@example.test")));
    assertThat(b.location()).startsWith(Browser.REDIRECT);
    users = env.admin("GET", "/users?username=contact-new%40example.test&exact=true", null).body();
    assertThat(JsonPath.<List<String>>read(users, "$[*].email"))
        .containsExactly("contact-new@example.test");

    String id = JsonPath.read(users, "$[0].id");
    for (int i = 0; i < 100 && !String.join("", env.auditEvents()).contains("email-changed"); i++) {
      Thread.sleep(100);
    }
    var events = env.auditEvents().stream().filter(e -> e.contains("User/" + id)).toList();
    assertThat(events)
        .anyMatch(e -> e.contains("\"reason\":\"sign-up\""))
        .anyMatch(e -> e.contains("\"action\":\"login\""))
        .noneMatch(e -> e.contains(PASSPHRASE));
  }

  @Test
  void emailSignUpCreatesAPatientWithAVerifiedEmail() throws Exception {
    var b = submitIdentifier("New.Patient@Example.test");
    assertThat(env.lastCode("new.patient@example.test")).startsWith("register email vi ");
    b.submit("shp-register-code-form", Map.of("code", code("new.patient@example.test")));
    b.submit(
        "shp-register-password-form",
        Map.of("password", PASSPHRASE, "password-confirm", PASSPHRASE));
    assertThat(b.location()).startsWith(Browser.REDIRECT);
    String users =
        env.admin("GET", "/users?email=new.patient%40example.test&exact=true", null).body();
    assertThat(JsonPath.<List<Boolean>>read(users, "$[*].emailVerified")).containsExactly(true);
  }

  @Test
  void anExistingAccountIsNotRevealedBeforeTheCodeIsVerified() throws Exception {
    env.createUser("taken@example.test", "taken@example.test", PASSPHRASE);

    var taken = submitIdentifier("taken@example.test");
    var fresh = submitIdentifier("fresh@example.test");
    assertThat(taken.status()).isEqualTo(fresh.status()).isEqualTo(200);
    assertThat(visible(taken.page(), "taken@example.test"))
        .isEqualTo(visible(fresh.page(), "fresh@example.test"));

    taken.submit("shp-register-code-form", Map.of("code", "000000"));
    fresh.submit("shp-register-code-form", Map.of("code", "000000"));
    assertThat(taken.alert())
        .isEqualTo(fresh.alert())
        .isEqualTo("Mã xác minh không đúng hoặc đã hết hạn.");
    assertThat(visible(taken.page(), "taken@example.test"))
        .isEqualTo(visible(fresh.page(), "fresh@example.test"));

    // Only the owner, after proving ownership, learns that the account exists.
    taken.submit("shp-register-code-form", Map.of("code", code("taken@example.test")));
    assertThat(taken.page())
        .contains("Bạn đã có tài khoản")
        .contains("reset-credentials")
        .doesNotContain("shp-register-password-form");
    fresh.submit("shp-register-code-form", Map.of("code", code("fresh@example.test")));
    assertThat(fresh.page()).contains("shp-register-password-form");
  }

  @Test
  void wrongCodesLockAndALimitIsShown() throws Exception {
    var b = submitIdentifier("lock-test@example.test");
    for (int i = 0; i < 4; i++) {
      b.submit("shp-register-code-form", Map.of("code", "00000" + i));
      assertThat(b.alert()).isEqualTo("Mã xác minh không đúng hoặc đã hết hạn.");
    }
    b.submit("shp-register-code-form", Map.of("code", "000009"));
    assertThat(b.alert())
        .isEqualTo("Bạn đã nhập sai mã quá nhiều lần. Vui lòng thử lại sau 15 phút.");

    var limited = submitIdentifier("rate-limited@example.test");
    assertThat(limited.alert()).isEqualTo("Bạn đã yêu cầu mã quá nhiều lần. Vui lòng thử lại sau.");
  }

  @Test
  void anotherIdentifierStartsOverAndAWeakPasswordIsRefused() throws Exception {
    var b = submitIdentifier("first@example.test");
    b.submit("shp-register-code-other", Map.of("change", ""));
    assertThat(b.page())
        .contains("shp-register-identifier-form")
        .doesNotContain("shp-register-code-form");

    b.submit(
        "shp-register-identifier-form",
        Map.of("identifier", "second@example.test", "termsAccepted", "on"));
    b.submit("shp-register-code-form", Map.of("code", code("second@example.test")));
    b.submit(
        "shp-register-password-form",
        Map.of("password", "short-pass", "password-confirm", "short-pass"));
    assertThat(b.page()).contains("shp-register-password-form").contains("12");
    assertThat(b.location()).isNull();
  }

  /** The text a person sees on a page, with the identifier they typed taken out. */
  private static String visible(String page, String identifier) {
    String body = page.replaceAll("(?s).*<body", "<body");
    String text =
        Pattern.compile("(?s)<script.*?</script>|<[^>]+>")
            .matcher(body)
            .replaceAll(" ")
            .replace(identifier, "IDENTIFIER");
    return text.replaceAll("\\s+", " ").strip();
  }
}
