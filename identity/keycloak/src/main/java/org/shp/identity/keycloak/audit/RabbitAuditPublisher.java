package org.shp.identity.keycloak.audit;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jboss.logging.Logger;
import org.keycloak.util.JsonSerialization;

/**
 * Publishes to the {@code shp-events} topic exchange with the type as routing key, like the
 * services (13-events section 1.1), on one background thread so that a slow broker never delays a
 * login. Keycloak has no outbox: an event is lost if the broker stays away through all attempts or
 * Keycloak stops while it is queued. Each loss is logged as an error with its event id.
 */
final class RabbitAuditPublisher implements AutoCloseable {
  private static final Logger LOG = Logger.getLogger(RabbitAuditPublisher.class);
  private static final String EXCHANGE = "shp-events";
  private static final int ATTEMPTS = 3;
  private static final int QUEUE = 1_000;
  private static final int TIMEOUT_MS = 5_000;

  private final ConnectionFactory factory = new ConnectionFactory();
  private final ThreadPoolExecutor worker =
      new ThreadPoolExecutor(
          1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE), RabbitAuditPublisher::thread);
  private Connection connection;
  private Channel channel;

  RabbitAuditPublisher(String uri) {
    try {
      factory.setUri(uri);
    } catch (Exception e) {
      // The cause would quote the URI, which holds the password.
      throw new IllegalArgumentException("invalid RabbitMQ URI for shp-audit");
    }
    factory.setConnectionTimeout(TIMEOUT_MS);
    factory.setHandshakeTimeout(TIMEOUT_MS);
  }

  private static Thread thread(Runnable task) {
    Thread t = new Thread(task, "shp-audit-publisher");
    t.setDaemon(true);
    return t;
  }

  void publish(Map<String, Object> event) {
    try {
      worker.execute(() -> deliver(event));
    } catch (RejectedExecutionException e) {
      LOG.errorf("audit event %s lost: publish queue is full", event.get("id"));
    }
  }

  private void deliver(Map<String, Object> event) {
    for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
      try {
        send(event);
        return;
      } catch (IOException | TimeoutException | RuntimeException e) {
        reset();
        LOG.warnf("audit publish attempt %d failed: %s", attempt, e.getClass().getSimpleName());
        if (!pause(attempt)) {
          break;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    LOG.errorf("audit event %s lost: broker unavailable", event.get("id"));
  }

  private void send(Map<String, Object> event)
      throws IOException, TimeoutException, InterruptedException {
    if (channel == null || !channel.isOpen()) {
      reset();
      connection = factory.newConnection("shp-keycloak-audit");
      channel = connection.createChannel();
      channel.exchangeDeclare(EXCHANGE, "topic", true);
      channel.confirmSelect();
    }
    String type = String.valueOf(event.get("type"));
    AMQP.BasicProperties properties =
        new AMQP.BasicProperties.Builder()
            .contentType("application/json")
            .deliveryMode(2)
            .messageId(String.valueOf(event.get("id")))
            .headers(Map.of("type", type))
            .build();
    channel.basicPublish(EXCHANGE, type, properties, JsonSerialization.writeValueAsBytes(event));
    channel.waitForConfirmsOrDie(TIMEOUT_MS);
  }

  private static boolean pause(int attempt) {
    try {
      Thread.sleep(500L * attempt);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private void reset() {
    if (connection != null) {
      connection.abort();
    }
    connection = null;
    channel = null;
  }

  @Override
  public void close() {
    worker.shutdown();
    try {
      if (!worker.awaitTermination(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        worker.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    reset();
  }
}
