package org.shp.servicedefaults.logging;

import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.opentelemetry.api.trace.Span;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLogFormatter;
import org.springframework.core.env.Environment;

/** One JSON record per log event with the same PII filtering for messages and exceptions. */
public final class JsonLogFormatter implements StructuredLogFormatter<ILoggingEvent> {
  private final String service;
  private final ThrowableProxyConverter exceptions;
  private final JsonWriter<Map<String, Object>> writer =
      JsonWriter.<Map<String, Object>>standard().withNewLineAtEnd();

  public JsonLogFormatter(Environment environment, ThrowableProxyConverter exceptions) {
    this.service = environment.getProperty("spring.application.name", "unknown");
    this.exceptions = exceptions;
  }

  @Override
  public String format(ILoggingEvent event) {
    var context = Span.current().getSpanContext();
    var mdc = event.getMDCPropertyMap();
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("timestamp", event.getInstant().toString());
    fields.put("level", event.getLevel().toString());
    fields.put("service", service);
    fields.put("logger", event.getLoggerName());
    fields.put("message", PiiMaskingConverter.mask(event.getFormattedMessage()));
    fields.put(
        "traceId", context.isValid() ? context.getTraceId() : mdc.getOrDefault("traceId", ""));
    // Grafana Loki derivedFields currently extracts the snake_case spelling.
    fields.put("trace_id", fields.get("traceId"));
    fields.put("spanId", context.isValid() ? context.getSpanId() : mdc.getOrDefault("spanId", ""));
    if (event.getThrowableProxy() != null) {
      fields.put("stackTrace", PiiMaskingConverter.mask(exceptions.convert(event)));
    }
    return writer.writeToString(fields);
  }
}
