package org.shp.audit.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The Loki audit sink settings bind with an empty (disabled) default and enable when {@code
 * loki-url} is set.
 */
class AuditSinkPropertiesTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(AuditSinkConfig.class);

  @Test
  void defaultsToDisabledWhenNothingIsSet() {
    runner.run(ctx -> {
      var props = ctx.getBean(AuditSinkProperties.class);
      assertThat(props.lokiUrl()).isEmpty();
      assertThat(props.lokiConfigured()).isFalse();
      assertThat(props.enabled()).isFalse();
    });
  }

  @Test
  void lokiUrlOverrideEnablesSink() {
    runner
        .withPropertyValues("shp.audit-sink.loki-url=http://loki:3100")
        .run(ctx -> {
          var props = ctx.getBean(AuditSinkProperties.class);
          assertThat(props.lokiUrl()).isEqualTo("http://loki:3100");
          assertThat(props.lokiConfigured()).isTrue();
          assertThat(props.enabled()).isTrue();
        });
  }

  @Test
  void nullOrBlankLokiUrlStaysDisabled() {
    assertThat(new AuditSinkProperties(null).lokiUrl()).isEmpty();
    assertThat(new AuditSinkProperties(null).lokiConfigured()).isFalse();
    assertThat(new AuditSinkProperties("   ").lokiConfigured()).isFalse();
    assertThat(new AuditSinkProperties("   ").enabled()).isFalse();
    assertThat(new AuditSinkProperties("http://loki:3100").lokiConfigured()).isTrue();
    assertThat(new AuditSinkProperties("http://loki:3100").enabled()).isTrue();
  }
}
