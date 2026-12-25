package org.shp.scheduling.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.StoredEvent;
import org.shp.scheduling.domain.AgeBandClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Adds {@code ageBand} to {@code appointment-booked} at publish time (13 §3, E1), so booking never
 * waits for clinical. Looks the band up in clinical and keeps it for 24 hours; when clinical fails,
 * times out or does not know the patient, the event carries {@code unknown} and is still published
 * (nothing is cached for such a failure, so the next event tries again).
 */
public final class AgeBandEnrichingPublisher implements EventPublisher {
  static final String BOOKED = "shp.scheduling.appointment-booked.v1";
  static final String UNKNOWN = "unknown";
  static final Duration TTL = Duration.ofHours(24);
  static final Duration LOOKUP_BUDGET = Duration.ofSeconds(10);
  private static final int MAX_ENTRIES = 10_000;
  private static final Logger log = LoggerFactory.getLogger(AgeBandEnrichingPublisher.class);

  private record Cached(String band, Instant expiresAt) {}

  private final EventPublisher delegate;
  private final AgeBandClient client;
  private final Clock clock;
  private final Map<UUID, Cached> cache =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Cached> eldest) {
          return size() > MAX_ENTRIES;
        }
      };

  public AgeBandEnrichingPublisher(EventPublisher delegate, AgeBandClient client, Clock clock) {
    this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
    this.client = Objects.requireNonNull(client, "client must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
  }

  @Override
  public void publish(CloudEvent event) {
    delegate.publish(needsBand(event) ? enrich(event) : event);
  }

  /**
   * Only a booked event is parsed and written again; every other one keeps its stored JSON. All
   * look-ups of one batch share {@link #LOOKUP_BUDGET}, because the relay holds its row locks while
   * they run. Rows not reached in time are left out and stay for the next round.
   */
  @Override
  public List<@Nullable RuntimeException> publishBatch(List<StoredEvent> events) {
    Instant deadline = clock.instant().plus(LOOKUP_BUDGET);
    var ready = new ArrayList<StoredEvent>(events.size());
    var failures = new ArrayList<@Nullable RuntimeException>(events.size());
    for (StoredEvent stored : events) {
      if (clock.instant().isAfter(deadline)) {
        break;
      }
      try {
        ready.add(BOOKED.equals(stored.type()) ? enrich(stored) : stored);
        failures.add(null);
      } catch (RuntimeException e) {
        failures.add(e);
      }
    }
    var sent = delegate.publishBatch(ready).iterator();
    var results = new ArrayList<@Nullable RuntimeException>(failures.size());
    for (RuntimeException failure : failures) {
      if (failure != null) {
        results.add(failure);
      } else if (sent.hasNext()) {
        results.add(sent.next());
      } else {
        break;
      }
    }
    return results;
  }

  private StoredEvent enrich(StoredEvent stored) {
    CloudEvent event = stored.toCloudEvent();
    if (!needsBand(event)) {
      return stored;
    }
    return new StoredEvent(
        stored.id(), stored.type(), stored.subject(), CloudEvents.toJson(enrich(event)));
  }

  private static boolean needsBand(CloudEvent event) {
    return BOOKED.equals(event.type()) && event.data() instanceof ObjectNode;
  }

  private CloudEvent enrich(CloudEvent event) {
    ObjectNode data = ((ObjectNode) event.data()).deepCopy();
    if (!data.hasNonNull("ageBand")) {
      data.put("ageBand", band(data.path("patientId")));
    }
    return new CloudEvent(
        event.specVersion(),
        event.id(),
        event.source(),
        event.type(),
        event.subject(),
        event.time(),
        event.dataContentType(),
        event.dataSchema(),
        event.traceParent(),
        (JsonNode) data);
  }

  private String band(JsonNode patientId) {
    UUID id;
    try {
      id = UUID.fromString(patientId.asString(""));
    } catch (IllegalArgumentException e) {
      return UNKNOWN;
    }
    Instant now = clock.instant();
    synchronized (cache) {
      Cached hit = cache.get(id);
      if (hit != null && hit.expiresAt().isAfter(now)) {
        return hit.band();
      }
    }
    try {
      var found = client.ageBand(id);
      if (found.isEmpty()) {
        return UNKNOWN;
      }
      synchronized (cache) {
        cache.put(id, new Cached(found.get(), now.plus(TTL)));
      }
      return found.get();
    } catch (RuntimeException e) {
      log.warn(
          "Age band lookup failed, publishing with ageBand=unknown: {}",
          e.getClass().getSimpleName());
      return UNKNOWN;
    }
  }
}
