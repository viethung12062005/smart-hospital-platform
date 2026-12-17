package org.shp.identity.keycloak.otp.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.shp.identity.keycloak.otp.Channel;
import org.shp.identity.keycloak.otp.OtpPurpose;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpVerification;

class FakeOtpProviderTest {
  @Test
  void codesAreSingleUseAndLockAfterFiveMistakes(@TempDir Path dir) throws Exception {
    var provider = new FakeOtpProvider(dir.toString(), Clock.systemUTC());
    var request = new OtpRequest(OtpPurpose.CHANGE_PHONE, Channel.PHONE, "+84901234567", "en");
    var first = provider.send(request);
    String[] parts = Files.readString(dir.resolve("%2B84901234567")).split(" ");
    assertThat(provider.verify(first.challengeId(), parts[3])).isEqualTo(OtpVerification.VALID);
    assertThat(provider.verify(first.challengeId(), parts[3])).isEqualTo(OtpVerification.INVALID);

    var second = provider.send(request);
    for (int i = 0; i < 4; i++) {
      assertThat(provider.verify(second.challengeId(), "x")).isEqualTo(OtpVerification.INVALID);
    }
    assertThat(provider.verify(second.challengeId(), "x")).isEqualTo(OtpVerification.LOCKED);
  }
}
