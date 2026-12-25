package org.shp.scheduling.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers overload refusal for Spring MVC handlers and exposes the shared {@link
 * OverloadResponder} for pre-MVC servlet filters, plus visibility (metric + error log) when an
 * {@link AuditSink} write fails.
 *
 * <p>The {@link HandlerExceptionResolver} is placed ahead of the {@code @ExceptionHandler} ones,
 * because the shared advice already has the highest order and catches every {@code Exception}.
 */
@Configuration(proxyBeanMethods = false)
public class OverloadConfig implements WebMvcConfigurer {
  private static final Logger LOG = LoggerFactory.getLogger(OverloadConfig.class);

  private final OverloadResponder responder;

  @Autowired
  public OverloadConfig(MeterRegistry meters, ObjectProvider<Clock> clock) {
    this(meters, clock.getIfAvailable(Clock::systemUTC), OverloadResponder.DEFAULT_WARN_INTERVAL);
  }

  public OverloadConfig(MeterRegistry meters, Clock clock, Duration warnInterval) {
    this.responder = new OverloadResponder(meters, clock, warnInterval);
  }

  @Bean
  public OverloadResponder overloadResponder() {
    return responder;
  }

  @Override
  public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
    resolvers.add(
        0,
        (req, res, handler, ex) -> responder.tryRefuse(req, res, ex) ? new ModelAndView() : null);
  }

  /**
   * Wraps the {@link AuditSink} bean so failed audit writes (for example in {@code
   * AuthzInterceptor.afterCompletion} while the pool remains exhausted) are counted and logged
   * without changing the sink's exception behavior or moving audit off PostgreSQL.
   */
  @Bean
  static BeanPostProcessor auditFailureObservingPostProcessor(
      ObjectProvider<MeterRegistry> meters) {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof AuditSink sink && !(bean instanceof ObservingAuditSink)) {
          MeterRegistry registry = meters.getIfAvailable();
          if (registry != null) {
            return new ObservingAuditSink(sink, registry);
          }
        }
        return bean;
      }
    };
  }

  private static final class ObservingAuditSink implements AuditSink {
    private final AuditSink delegate;
    private final Counter failures;

    ObservingAuditSink(AuditSink delegate, MeterRegistry meters) {
      this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
      this.failures =
          Counter.builder("shp_audit_write_failures_total")
              .description("Audit sink emit attempts that failed")
              .register(meters);
    }

    @Override
    public void emit(AuditRecord record) {
      try {
        delegate.emit(record);
      } catch (RuntimeException ex) {
        failures.increment();
        LOG.error(
            "Audit write failed for action={} resource={} outcome={} ({})",
            record.action(),
            record.resource(),
            record.outcome(),
            ex.getClass().getSimpleName());
        throw ex;
      }
    }
  }
}
