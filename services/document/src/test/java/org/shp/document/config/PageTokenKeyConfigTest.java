package org.shp.document.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class PageTokenKeyConfigTest {
  @Test
  void theEnvironmentVariableReachesThePageTokenKeyProperty() throws IOException {
    var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("SHP_PAGE_TOKEN_KEY", "from-secret")));
    new YamlPropertySourceLoader()
        .load("application", new ClassPathResource("application.yml"))
        .forEach(environment.getPropertySources()::addLast);

    assertThat(environment.getProperty("shp.paging.token-key")).isEqualTo("from-secret");
  }
}
