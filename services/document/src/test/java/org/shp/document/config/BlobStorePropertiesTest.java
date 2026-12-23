package org.shp.document.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The blob configuration binds with the design's defaults and honors environment overrides. */
class BlobStorePropertiesTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(S3BlobStorageConfig.class);

  @Test
  void bindsTheDesignedContainerDefaults() {
    runner.run(ctx -> {
      var props = ctx.getBean(BlobStoreProperties.class);
      assertThat(props.documentsContainer()).isEqualTo("documents");
      assertThat(props.quarantineContainer()).isEqualTo("quarantine");
      assertThat(props.kbContainer()).isEqualTo("kb");
      assertThat(props.sameOriginProxy()).isFalse();
    });
  }

  @Test
  void environmentOverridesContainerNames() {
    runner
        .withPropertyValues(
            "shp.blob.documents-container=docs",
            "shp.blob.quarantine-container=quar",
            "shp.blob.kb-container=knowledge",
            "shp.blob.same-origin-proxy=true")
        .run(ctx -> {
          var props = ctx.getBean(BlobStoreProperties.class);
          assertThat(props.documentsContainer()).isEqualTo("docs");
          assertThat(props.quarantineContainer()).isEqualTo("quar");
          assertThat(props.kbContainer()).isEqualTo("knowledge");
          assertThat(props.sameOriginProxy()).isTrue();
        });
  }
}
