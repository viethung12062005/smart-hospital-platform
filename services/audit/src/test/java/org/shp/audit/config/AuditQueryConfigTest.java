package org.shp.audit.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.infra.AuditQueryBackend;
import org.shp.audit.infra.LogAnalyticsAuditQueryBackend;
import org.shp.audit.infra.LokiAuditQueryBackend;
import org.shp.web.errors.ShpException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AuditQueryConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(AuditSinkConfig.class, AuditQueryConfig.class);

  private static AuditQuery query() {
    return AuditQuery.fromParameters(
        Map.of(
            "from", new String[] {"2026-11-01T00:00:00Z"},
            "to", new String[] {"2026-11-30T00:00:00Z"}));
  }

  @Test
  void missingConfigurationDoesNotPreventStartup() {
    runner.run(ctx -> {
      assertThat(ctx).hasNotFailed();
      assertThat(ctx).hasSingleBean(AuditQueryBackend.class);

      var backend = ctx.getBean(AuditQueryBackend.class);

      assertThatThrownBy(() -> backend.search(query(), null))
          .isInstanceOfSatisfying(
              ShpException.class,
              e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));
    });
  }

  @Test
  void localLokiConfigurationSelectsLokiBackend() {
    runner
        .withPropertyValues("shp.audit-sink.loki-url=http://127.0.0.1:3100")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();

          assertThat(ctx.getBean(AuditQueryBackend.class))
              .isInstanceOf(LokiAuditQueryBackend.class);
        });
  }

  @Test
  void cloudConfigurationSelectsLogAnalyticsBackend() {
    runner
        .withPropertyValues(
            "shp.audit-sink.workspace-id=00000000-0000-0000-0000-000000000123",
            "shp.audit-sink.endpoint=https://logs.example",
            "shp.audit-sink.dcr-id=dcr-1")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();

          assertThat(ctx.getBean(AuditQueryBackend.class))
              .isInstanceOf(LogAnalyticsAuditQueryBackend.class);
        });
  }

  @Test
  void cloudConfigurationTakesPriorityOverLocalLoki() {
    runner
        .withPropertyValues(
            "shp.audit-sink.workspace-id=00000000-0000-0000-0000-000000000123",
            "shp.audit-sink.endpoint=https://logs.example",
            "shp.audit-sink.dcr-id=dcr-1",
            "shp.audit-sink.loki-url=http://127.0.0.1:3100")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();

          assertThat(ctx.getBean(AuditQueryBackend.class))
              .isInstanceOf(LogAnalyticsAuditQueryBackend.class);
        });
  }

  @Test
  void partialCloudConfigurationFallsBackToLocalLoki() {
    runner
        .withPropertyValues(
            "shp.audit-sink.workspace-id=00000000-0000-0000-0000-000000000123",
            "shp.audit-sink.loki-url=http://127.0.0.1:3100")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();

          assertThat(ctx.getBean(AuditQueryBackend.class))
              .isInstanceOf(LokiAuditQueryBackend.class);
        });
  }
}
