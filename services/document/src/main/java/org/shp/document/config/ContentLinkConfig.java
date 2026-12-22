package org.shp.document.config;

import java.nio.charset.StandardCharsets;
import org.shp.document.app.ContentLinkSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Signing key for same-origin document download links ({@code GET /api/v1/documents/{id}/content}).
 * Falls back to {@code shp.paging.token-key} when no dedicated key is configured, and to a random
 * per-process key in dev/test when neither is set.
 */
@Configuration
class ContentLinkConfig {
  private static final Logger LOG = LoggerFactory.getLogger(ContentLinkConfig.class);

  @Bean
  ContentLinkSigner contentLinkSigner(
      @Value("${shp.blob.content-link-key:${shp.paging.token-key:}}") String configuredKey) {
    if (configuredKey == null || configuredKey.isBlank()) {
      LOG.warn(
          "shp.blob.content-link-key / SHP_PAGE_TOKEN_KEY is not set: using a random per-process"
              + " content-link key; set it for multi-replica deployments");
      return ContentLinkSigner.ephemeral();
    }
    return new ContentLinkSigner(configuredKey.getBytes(StandardCharsets.UTF_8));
  }
}
