package org.shp.events;

/**
 * An event as the outbox holds it: the routing fields plus the CloudEvent JSON, so that a publisher
 * which changes nothing can send it without parsing it.
 */
public record StoredEvent(String id, String type, String subject, String json) {
  public CloudEvent toCloudEvent() {
    return CloudEvents.parse(json);
  }
}
