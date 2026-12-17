package org.shp.identity.keycloak.otp.fake;

import java.time.Clock;
import org.keycloak.Config;
import org.shp.identity.keycloak.otp.AbstractOtpProviderFactory;
import org.shp.identity.keycloak.otp.OtpProvider;

/** Selected only explicitly ({@code KC_SPI_SHP_OTP_PROVIDER=fake}); option {@code code-dir}. */
public class FakeOtpProviderFactory extends AbstractOtpProviderFactory {
  public static final String ID = "fake";

  private FakeOtpProvider provider;

  @Override
  public void init(Config.Scope config) {
    super.init(config);
    provider = new FakeOtpProvider(config.get("codeDir"), Clock.systemUTC());
  }

  @Override
  protected OtpProvider delegate(String clientIp) {
    return provider;
  }

  @Override
  public String getId() {
    return ID;
  }
}
