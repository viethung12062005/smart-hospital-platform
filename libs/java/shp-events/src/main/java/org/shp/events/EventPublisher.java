package org.shp.events;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Put a CloudEvent on the bus. Real implementation: Spring Cloud Stream (RabbitMQ locally, Azure
 * Service Bus in the cloud); tests use a fake. Throws if the bus rejects it — the outbox relay
 * records it and retries.
 */
@FunctionalInterface
public interface EventPublisher {
  void publish(CloudEvent event);

  /**
   * Publish stored events in list order. The caller passes at most one event per subject, so an
   * implementation may send all of them before it waits for the bus. A wrapper around another
   * publisher should override this too, or it loses that.
   *
   * @return one entry per attempted event, in order: {@code null} when the bus confirmed it,
   *     otherwise why it did not. Events beyond the end of the list were not attempted. A failed
   *     event does not stop an implementation from trying the others.
   */
  default List<@Nullable RuntimeException> publishBatch(List<StoredEvent> events) {
    var results = new ArrayList<@Nullable RuntimeException>(events.size());
    for (StoredEvent event : events) {
      try {
        publish(event.toCloudEvent());
        results.add(null);
      } catch (RuntimeException e) {
        results.add(e);
        break;
      }
    }
    return results;
  }
}
