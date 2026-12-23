package org.shp.scheduling.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * SCH-20 (US-021): in every scheduling test context the {@code @Scheduled} jobs register no cron
 * trigger, so the clock cannot change seeded appointments between two steps of a test. The jobs
 * stay covered by calling them directly (see {@link NoShowMarkingJobTest}). Production keeps its
 * cron values.
 */
@SpringBootTest(
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Testcontainers
class ScheduledJobsOffInTestsTest {
  @Container @ServiceConnection
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  @Container @ServiceConnection
  static final RabbitMQContainer BUS =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  @Autowired ScheduledTaskHolder scheduledTasks;
  @Autowired Environment env;
  // Autowired so that the test fails if a job bean disappears instead of passing vacuously.
  @Autowired NoShowMarkingJob noShowMarkingJob;
  @Autowired DailyCleanupJob dailyCleanupJob;
  @Autowired DailySlotGenerationJob dailySlotGenerationJob;

  @Test
  void noCronTriggerIsRegisteredForAnyScheduledJob() {
    List<String> registered =
        scheduledTasks.getScheduledTasks().stream()
            .map(ScheduledTask::getTask)
            .map(task -> task.getRunnable())
            .filter(ScheduledMethodRunnable.class::isInstance)
            .map(ScheduledMethodRunnable.class::cast)
            .map(runnable ->
                runnable.getMethod().getDeclaringClass().getSimpleName()
                    + "."
                    + runnable.getMethod().getName())
            .toList();

    assertThat(registered).isEmpty();
  }

  @Test
  void cronPropertiesOfEveryJobAreSwitchedOff() {
    assertThat(env.getProperty("shp.scheduling.no-show.cron")).isEqualTo("-");
    assertThat(env.getProperty("shp.scheduling.cleanup.cron")).isEqualTo("-");
    assertThat(env.getProperty("shp.scheduling.slot-generation.cron")).isEqualTo("-");
  }
}
