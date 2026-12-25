package org.shp.scheduling.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

class SlotSearchCacheEpochTest {

  @Test
  @SuppressWarnings("unchecked")
  void invalidateBumpsEveryAffectedEpochAndSetsItsExpiry() {
    try (var redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
      redis.start();
      var factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
      factory.afterPropertiesSet();
      factory.start();
      var template = new StringRedisTemplate(factory);
      ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
      when(provider.getIfAvailable()).thenReturn(template);
      var cache =
          new SlotSearchCache(
              mock(SlotSearchRepository.class),
              provider,
              new SimpleMeterRegistry(),
              true,
              Duration.ofSeconds(5));
      UUID practitioner = UUID.randomUUID();
      LocalDate day = LocalDate.of(2026, 12, 26);

      cache.invalidate(practitioner, "cardiology", null, Set.of(day));
      cache.invalidate(practitioner, "cardiology", null, Set.of(day));

      for (String key :
          List.of(
              "shp:slot:ep:p:" + practitioner,
              "shp:slot:ep:p:" + practitioner + ":" + day,
              "shp:slot:ep:sp:cardiology",
              "shp:slot:ep:sp:cardiology:" + day,
              "shp:slot:ep:sc-any")) {
        assertThat(template.opsForValue().get(key)).as(key).isEqualTo("2");
        assertThat(template.getExpire(key)).as(key).isPositive();
      }
      assertThat(template.hasKey("shp:slot:ep:all")).isFalse();
      factory.destroy();
    }
  }
}
