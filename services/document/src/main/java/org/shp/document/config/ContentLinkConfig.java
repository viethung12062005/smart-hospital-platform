package org.shp.document.config;

import java.nio.charset.StandardCharsets;
import org.shp.document.app.ContentLinkSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Signing key for same-origin document download links ({@code GET /api/v1/documents/{id}/content}):
 * {@code SHP_BLOB_CONTENT_LINK_KEY}, else {@code SHP_PAGE_TOKEN_KEY}; a blank value counts as not
 * set. Without either the service does not start, because a random per-process key breaks links
 * across replicas and restarts. A random key is used only in the dev and test profiles, or when
 * {@code SHP_BLOB_CONTENT_LINK_EPHEMERAL=true} accepts it for a single replica.
 */
@Configuration
class ContentLinkConfig {
  private static final Logger LOG = LoggerFactory.getLogger(ContentLinkConfig.class);

  @Bean
  ContentLinkSigner contentLinkSigner(
      @Value("${shp.blob.content-link-key:}") String contentLinkKey,
      @Value("${shp.paging.token-key:}") String pageTokenKey,
      @Value("${shp.blob.content-link-ephemeral:false}") boolean ephemeral,
      Environment env) {
    String key = contentLinkKey.isBlank() ? pageTokenKey : contentLinkKey;
    if (!key.isBlank()) {
      return new ContentLinkSigner(key.getBytes(StandardCharsets.UTF_8));
    }
    if (!ephemeral && !env.acceptsProfiles(Profiles.of("dev", "test"))) {
      throw new IllegalStateException(
          "No content link key: set SHP_BLOB_CONTENT_LINK_KEY or SHP_PAGE_TOKEN_KEY (at least "
              + ContentLinkSigner.MIN_KEY_BYTES
              + " bytes). It is required outside the dev and test profiles, unless"
              + " SHP_BLOB_CONTENT_LINK_EPHEMERAL=true is set for a single replica");
    }
    LOG.warn(
        "SHP_BLOB_CONTENT_LINK_KEY and SHP_PAGE_TOKEN_KEY are not set: using a random per-process"
            + " content link key; run a single replica only, and links stop working on a restart");
    return ContentLinkSigner.ephemeral();
  }
}
