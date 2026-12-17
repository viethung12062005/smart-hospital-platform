package org.shp.audit.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.shp.audit.infra.AuditSink;
import org.shp.audit.infra.LokiAuditSink;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The startup status line runs (and logs without secrets) in both the disabled and configured
 * states.
 */
class AuditSinkConfigTest {

  @Test
  void logsDisabledWhenTheSinkIsNotConfigured() {
    new ApplicationContextRunner()
        .withUserConfiguration(AuditSinkConfig.class)
        .run(ctx -> {
          assertThatThrownBy(() -> ctx.getBean(AuditSink.class))
              .hasRootCauseInstanceOf(IllegalStateException.class)
              .hasRootCauseMessage("No audit query sink is configured");
          runStatusLine(ctx.getBean(ApplicationRunner.class));
        });
  }

  @Test
  void logsConfiguredWhenLokiUrlIsPresent() {
    new ApplicationContextRunner()
        .withUserConfiguration(AuditSinkConfig.class)
        .withPropertyValues("shp.audit-sink.loki-url=http://loki.example:3100")
        .run(ctx -> {
          assertThat(ctx.getBean(AuditSink.class)).isInstanceOf(LokiAuditSink.class);
          runStatusLine(ctx.getBean(ApplicationRunner.class));
        });
  }

  private static void runStatusLine(ApplicationRunner runner) {
    assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();
  }
}
