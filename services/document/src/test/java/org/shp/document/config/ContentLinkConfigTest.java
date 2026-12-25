package org.shp.document.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.shp.document.app.ContentLinkSigner;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;

/** Which key signs the download links, read through the real application.yml. */
@ExtendWith(OutputCaptureExtension.class)
class ContentLinkConfigTest {
  private static final String LINK_KEY = "SHP_BLOB_CONTENT_LINK_KEY";
  private static final String PAGE_KEY = "SHP_PAGE_TOKEN_KEY";
  private static final String EPHEMERAL = "SHP_BLOB_CONTENT_LINK_EPHEMERAL";
  private static final String KEY_A = "a".repeat(ContentLinkSigner.MIN_KEY_BYTES);
  private static final String KEY_B = "b".repeat(ContentLinkSigner.MIN_KEY_BYTES);
  private static final String WARNING = "random per-process content link key";
  private static final Instant EXPIRES_AT = Instant.parse("2026-01-01T00:05:00Z");

  /** Starts only this configuration; blank defaults hide variables of the host. */
  private static ContentLinkSigner start(Map<String, Object> variables, String... profiles)
      throws IOException {
    Map<String, Object> all = new HashMap<>(Map.of(LINK_KEY, "", PAGE_KEY, "", EPHEMERAL, "false"));
    all.putAll(variables);
    try (var context = new AnnotationConfigApplicationContext()) {
      var environment = context.getEnvironment();
      environment.setActiveProfiles(profiles);
      environment.getPropertySources().addFirst(new MapPropertySource("variables", all));
      new YamlPropertySourceLoader()
          .load("application", new ClassPathResource("application.yml"))
          .forEach(environment.getPropertySources()::addLast);
      context.register(ContentLinkConfig.class);
      context.refresh();
      return context.getBean(ContentLinkSigner.class);
    }
  }

  private static String link(ContentLinkSigner signer) {
    return signer.signPath("doc-1", "user-1", EXPIRES_AT);
  }

  private static String linkSignedWith(String key) {
    return link(new ContentLinkSigner(key.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void theDedicatedKeyWins(CapturedOutput output) throws IOException {
    var signer = start(Map.of(LINK_KEY, KEY_A, PAGE_KEY, KEY_B), "prod");
    assertThat(link(signer)).isEqualTo(linkSignedWith(KEY_A));
    assertThat(output).doesNotContain(WARNING);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void aBlankDedicatedKeyFallsBackToThePageTokenKey(String blank) throws IOException {
    var signer = start(Map.of(LINK_KEY, blank, PAGE_KEY, KEY_B), "prod");
    assertThat(link(signer)).isEqualTo(linkSignedWith(KEY_B));
  }

  @Test
  void theEphemeralSettingDoesNotReplaceAConfiguredKey() throws IOException {
    var signer = start(Map.of(PAGE_KEY, KEY_B, EPHEMERAL, "true"), "prod");
    assertThat(link(signer)).isEqualTo(linkSignedWith(KEY_B));
  }

  @Test
  void withoutAKeyTheServiceDoesNotStart() {
    assertThatThrownBy(() -> start(Map.of(), "prod"))
        .rootCause()
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(LINK_KEY)
        .hasMessageContaining(PAGE_KEY)
        .hasMessageContaining(EPHEMERAL);
    // No active profile is not dev or test either.
    assertThatThrownBy(() -> start(Map.of())).rootCause().isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aShortKeyIsRefused() {
    assertThatThrownBy(() -> start(Map.of(LINK_KEY, "short", PAGE_KEY, KEY_B), "prod"))
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theExplicitEphemeralSettingStartsWithAWarning(CapturedOutput output) throws IOException {
    var first = start(Map.of(EPHEMERAL, "true"), "prod");
    var second = start(Map.of(EPHEMERAL, "true"), "prod");
    assertThat(link(first)).isNotEqualTo(link(second));
    assertThat(output).contains("WARN").contains(WARNING).contains("single replica only");
  }

  @ParameterizedTest
  @ValueSource(strings = {"dev", "test"})
  void devAndTestStartWithARandomKey(String profile, CapturedOutput output) throws IOException {
    assertThat(start(Map.of(), profile)).isNotNull();
    assertThat(output).contains(WARNING);
  }
}
