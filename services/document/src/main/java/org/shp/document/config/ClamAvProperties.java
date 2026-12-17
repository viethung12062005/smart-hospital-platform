package org.shp.document.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** clamd connection ({@code shp.document.clamav.*}, ADR-0023). */
@ConfigurationProperties("shp.document.clamav")
public record ClamAvProperties(
    @DefaultValue("false") boolean enabled,
    @DefaultValue("localhost") String host,
    @DefaultValue("3310") int port,
    @DefaultValue("PT5S") Duration connectTimeout,
    @DefaultValue("PT30S") Duration readTimeout,
    @DefaultValue("8192") int chunkSize) {}
