package org.shp.messaging;

import org.shp.events.EventPublisher;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.cloud.stream.config.BindingServiceConfiguration;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** Real {@link EventPublisher} for the service outbox relay: Spring Cloud Stream. */
@AutoConfiguration(after = BindingServiceConfiguration.class)
public class ShpMessagingAutoConfiguration {
  @Bean
  @ConditionalOnBean(StreamBridge.class)
  @ConditionalOnMissingBean(EventPublisher.class)
  StreamEventPublisher shpEventPublisher(
      StreamBridge bridge,
      ObjectProvider<ConnectionFactory> connectionFactoryProvider,
      Environment env) {
    String bindingBinder =
        env.getProperty("spring.cloud.stream.bindings." + StreamEventPublisher.BINDING + ".binder");
    String binder =
        (bindingBinder != null && !bindingBinder.isBlank())
            ? bindingBinder
            : env.getProperty("spring.cloud.stream.default-binder", "rabbit");
    ConnectionFactory rabbitConnectionFactory =
        "rabbit".equalsIgnoreCase(binder.trim())
            ? connectionFactoryProvider.getIfAvailable()
            : null;
    return new StreamEventPublisher(bridge, rabbitConnectionFactory);
  }
}
