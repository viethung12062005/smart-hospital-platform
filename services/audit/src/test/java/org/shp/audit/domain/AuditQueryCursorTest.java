package org.shp.audit.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AuditQueryCursorTest {

  private static final Instant TIMESTAMP = Instant.parse("2026-11-15T12:00:00Z");

  private static final UUID EVENT_ID = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01");

  private Map<String, String[]> parameters() {
    Map<String, String[]> values = new HashMap<>();

    values.put("from", new String[] {"2026-11-01T00:00:00Z"});
    values.put("to", new String[] {"2026-11-30T00:00:00Z"});

    return values;
  }

  private AuditQuery withCursor(Map<String, String[]> values, String cursor) {
    values.put("cursor", new String[] {cursor});
    return AuditQuery.fromParameters(values);
  }

  @Test
  void noCursorMeansTheFirstPage() {
    var query = AuditQuery.fromParameters(parameters());

    assertThat(AuditQueryCursor.decode(query)).isNull();
  }

  @Test
  void cursorRoundTripPreservesTheKeysetPosition() {
    var query = AuditQuery.fromParameters(parameters());

    String encoded = AuditQueryCursor.encode(query, TIMESTAMP, EVENT_ID);

    var decoded = AuditQueryCursor.decode(withCursor(parameters(), encoded));

    assertThat(decoded.occurredAt()).isEqualTo(TIMESTAMP);
    assertThat(decoded.eventId()).isEqualTo(EVENT_ID);
  }

  @Test
  void malformedCursorsAreRejected() {
    for (String value : new String[] {"%%%", "YWJj", "invalid"}) {
      assertThatThrownBy(() -> AuditQueryCursor.decode(withCursor(parameters(), value)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Invalid audit cursor");
    }
  }

  @Test
  void aCursorCannotBeReusedWithDifferentFilters() {
    var query = AuditQuery.fromParameters(parameters());

    String encoded = AuditQueryCursor.encode(query, TIMESTAMP, EVENT_ID);

    var changed = parameters();
    changed.put("action", new String[] {"read"});

    assertThatThrownBy(() -> AuditQueryCursor.decode(withCursor(changed, encoded)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aCursorCannotBeReusedWithAnotherTimeRange() {
    var query = AuditQuery.fromParameters(parameters());

    String encoded = AuditQueryCursor.encode(query, TIMESTAMP, EVENT_ID);

    var changed = parameters();
    changed.put("from", new String[] {"2026-11-02T00:00:00Z"});

    assertThatThrownBy(() -> AuditQueryCursor.decode(withCursor(changed, encoded)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aPositionOutsideTheTimeRangeIsRejected() {
    var query = AuditQuery.fromParameters(parameters());

    String encoded =
        AuditQueryCursor.encode(query, Instant.parse("2026-12-01T00:00:00Z"), EVENT_ID);

    assertThatThrownBy(() -> AuditQueryCursor.decode(withCursor(parameters(), encoded)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void reorderingEnumFiltersDoesNotInvalidateTheCursor() {
    var original = parameters();
    original.put("action", new String[] {"read,search"});

    String encoded =
        AuditQueryCursor.encode(AuditQuery.fromParameters(original), TIMESTAMP, EVENT_ID);

    var reordered = parameters();
    reordered.put("action", new String[] {"search,read"});

    assertThat(AuditQueryCursor.decode(withCursor(reordered, encoded)))
        .isEqualTo(new AuditQueryCursor.Position(TIMESTAMP, EVENT_ID));
  }

  @Test
  void changingThePageSizeDoesNotInvalidateTheCursor() {
    var query = AuditQuery.fromParameters(parameters());

    String encoded = AuditQueryCursor.encode(query, TIMESTAMP, EVENT_ID);

    var changed = parameters();
    changed.put("limit", new String[] {"100"});

    assertThat(AuditQueryCursor.decode(withCursor(changed, encoded)))
        .isEqualTo(new AuditQueryCursor.Position(TIMESTAMP, EVENT_ID));
  }
}
