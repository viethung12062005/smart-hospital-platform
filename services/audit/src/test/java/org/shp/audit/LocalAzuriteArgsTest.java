package org.shp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

/**
 * The kind dev cluster reaches Azurite by its service DNS name. A dotted host name must still be
 * read as a path-style URL (account in the path), or container requests fail with 400.
 */
class LocalAzuriteArgsTest {
  private static final Path CHART =
      Path.of("../../dev/chart/shp-local-deps/templates/azurite.yaml");

  @Test
  void devChartAzuriteAcceptsServiceDnsHostName() throws IOException {
    try (GenericContainer<?> azurite = AuditTestContainers.azurite()) {
      azurite.withCommand(chartArgs()).start();

      // A bad signature is rejected with 403 only once the account and container were understood.
      assertThat(statusLine(azurite, "azurite.shp-deps.svc.cluster.local:10000")).contains("403");
    }
  }

  private static String[] chartArgs() throws IOException {
    var args = Pattern.compile("args: \\[(.*)]").matcher(Files.readString(CHART));
    assertThat(args.find()).as("args of the azurite container in %s", CHART).isTrue();
    return Pattern.compile("\"([^\"]*)\"")
        .matcher(args.group(1))
        .results()
        .map(match -> match.group(1))
        .toArray(String[]::new);
  }

  /** Raw HTTP: the JDK HTTP clients do not let a caller set the Host header. */
  private static String statusLine(GenericContainer<?> azurite, String host) throws IOException {
    String request =
        "PUT /shp/audit?restype=container HTTP/1.1\r\nHost: "
            + host
            + "\r\nAuthorization: SharedKey shp:AAAA\r\nx-ms-version: 2025-05-05\r\n"
            + "Content-Length: 0\r\nConnection: close\r\n\r\n";
    try (Socket socket =
        new Socket(azurite.getHost(), azurite.getMappedPort(AuditTestContainers.BLOB_PORT))) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      return new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
          .readLine();
    }
  }
}
