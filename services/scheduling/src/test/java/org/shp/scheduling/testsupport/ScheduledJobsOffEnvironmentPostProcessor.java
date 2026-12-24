package org.shp.scheduling.testsupport;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * SCH-20 (US-021): switches the cron trigger of every {@code @Scheduled} job of the scheduling
 * service off in the test contexts. Spring treats the cron value {@code -} as "no trigger", so no
 * job runs on a timer and seeded appointments keep their state between two steps of a test.
 *
 * <p>Registered only on the test classpath (in {@code
 * src/test/resources/META-INF/spring.factories}), so production keeps the cron values of {@code
 * application.yml} and the {@code @Scheduled} defaults. Tests call the jobs directly instead.
 */
public class ScheduledJobsOffEnvironmentPostProcessor implements EnvironmentPostProcessor {

  static final String SOURCE_NAME = "scheduling-test-scheduled-jobs-off";

  static final Map<String, Object> CRON_TRIGGERS_OFF =
      Map.of(
          "shp.scheduling.no-show.cron", "-",
          "shp.scheduling.cleanup.cron", "-",
          "shp.scheduling.slot-generation.cron", "-");

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication app) {
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource(SOURCE_NAME, CRON_TRIGGERS_OFF));
  }
}
