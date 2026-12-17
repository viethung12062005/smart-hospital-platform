package org.shp.document.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Background jobs of the document service; {@code shp.jobs.enabled=false} switches them off. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "shp.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class DocumentJobsConfig {}
