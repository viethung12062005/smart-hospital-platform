package org.shp.events;

/**
 * The broker is reachable and explicitly refused a single event (for example, returned an
 * unroutable message or sent a negative publisher confirm). The outbox relay backs off only that
 * event's subject and continues immediately with other subjects.
 */
public final class EventRejectedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public EventRejectedException(String message) {
    super(message);
  }
}
