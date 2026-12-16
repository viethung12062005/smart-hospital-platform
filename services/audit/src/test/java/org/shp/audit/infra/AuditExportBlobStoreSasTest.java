package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.UserDelegationKey;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AuditExportBlobStoreSasTest {

  private static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");

  @Test
  void cloudUsesUserDelegationInsteadOfAccountKey() {

    var service = mock(BlobServiceClient.class);
    var container = mock(BlobContainerClient.class);
    var blob = mock(BlobClient.class);
    var key = new UserDelegationKey();

    String name = UUID.randomUUID() + ".csv";

    when(service.getBlobContainerClient("audit-exports")).thenReturn(container);

    when(container.getBlobClient(name)).thenReturn(blob);

    when(blob.exists()).thenReturn(true);

    when(blob.getBlobUrl())
        .thenReturn("https://synthetic.blob.core.windows.net/audit-exports/" + name);

    when(service.getUserDelegationKey(any(), any())).thenReturn(key);

    when(blob.generateUserDelegationSas(any(), any())).thenReturn("sp=r&sr=b&sig=synthetic");

    var store = new AuditExportBlobStore(service, true, false, Clock.fixed(NOW, ZoneOffset.UTC));

    var link = store.downloadUrl(name, NOW.plusSeconds(3600));

    assertThat(link.expiresAt()).isEqualTo(NOW.plusSeconds(300));

    assertThat(link.url()).contains("sp=r&sr=b");

    verify(service).getUserDelegationKey(any(), any());

    var values = ArgumentCaptor.forClass(BlobServiceSasSignatureValues.class);

    verify(blob).generateUserDelegationSas(values.capture(), org.mockito.ArgumentMatchers.eq(key));

    assertThat(values.getValue().getExpiryTime().toInstant()).isEqualTo(NOW.plusSeconds(300));

    assertThat(values.getValue().getPermissions()).isEqualTo("r");
  }
}
