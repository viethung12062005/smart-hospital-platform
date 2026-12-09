package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.infra.SmtpStub.Security;
import org.shp.notification.infra.SmtpStub.Stage;

/** Reply framing on the decrypted stream, over SMTPS and after STARTTLS. */
class SmtpEmailChannelTlsTest {

  private static SSLContext tls;

  /** Creates a throw-away key and certificate for the loopback address with the JDK's keytool. */
  @BeforeAll
  static void createCertificate(@TempDir Path directory)
      throws IOException, InterruptedException, GeneralSecurityException {
    Path store = directory.resolve("smtp-stub.p12");
    String password = UUID.randomUUID().toString();
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-keyalg",
                "EC",
                "-alias",
                "smtp-stub",
                "-dname",
                "CN=smtp-stub.test",
                "-ext",
                "san=ip:127.0.0.1,ip:::1",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                password)
            .redirectErrorStream(true)
            .redirectOutput(directory.resolve("keytool.log").toFile())
            .start();
    assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(keytool.exitValue()).isZero();

    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(store)) {
      keys.load(in, password.toCharArray());
    }
    KeyManagerFactory keyManagers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(keys, password.toCharArray());
    TrustManagerFactory trustManagers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(keys);
    tls = SSLContext.getInstance("TLS");
    tls.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
  }

  @ParameterizedTest
  @EnumSource(names = {"STARTTLS", "SMTPS"})
  void anAcceptedMessageIsSuccess(Security security) {
    try (SmtpStub smtp = new SmtpStub(security, tls)) {
      assertThat(send(smtp).successful()).isTrue();
      assertThat(smtp.receivedMessages()).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @EnumSource(names = {"STARTTLS", "SMTPS"})
  void aCompleteRejectionFollowedByACloseIsDefinite(Security security) {
    try (SmtpStub smtp = new SmtpStub(security, tls)) {
      smtp.reply(Stage.END, SmtpStub.CLOSE_AFTER + "451 rejected\r\n");

      assertThat(send(smtp).outcomeUnknown()).isFalse();
      assertThat(smtp.receivedMessages()).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @EnumSource(names = {"STARTTLS", "SMTPS"})
  void aCutOffOrMalformedRejectionIsUnknown(Security security) {
    for (String bytes : new String[] {"451 rejected", "451 rejected\n", "451 rejected\r\r\n"}) {
      try (SmtpStub smtp = new SmtpStub(security, tls)) {
        smtp.reply(Stage.END, SmtpStub.CLOSE_AFTER + bytes);

        NotificationResult result = send(smtp);

        assertThat(result.outcomeUnknown())
            .as(bytes.replace("\r", "CR").replace("\n", "LF"))
            .isTrue();
        assertThat(smtp.receivedMessages()).isEqualTo(1);
      }
    }
  }

  private static NotificationResult send(SmtpStub smtp) {
    return new SmtpEmailChannel(smtp.sender(), "noreply@example.test")
        .send(new NotificationMessage("patient@example.test", "Reminder", "Visit tomorrow"));
  }
}
