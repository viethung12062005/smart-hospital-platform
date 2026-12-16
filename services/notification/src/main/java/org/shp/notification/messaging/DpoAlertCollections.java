package org.shp.notification.messaging;

import org.shp.notification.infra.MongoDpoAlertQueue;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class DpoAlertCollections {

  @Bean
  ApplicationRunner initializeDpoAlertCollections(MongoDpoAlertQueue queue) {

    return args -> queue.ensureCollections();
  }
}
