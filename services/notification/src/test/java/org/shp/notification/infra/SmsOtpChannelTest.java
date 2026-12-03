package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.OtpChannel.OtpDeliveryException;

class SmsOtpChannelTest {

  private static final String PHONE = "+84900000001";
  private static final String CODE = "123456";

  @Test
  void handlesPhoneButNotEmail() {
    var channel = new SmsOtpChannel((destination, code, purpose, locale) -> true);

    assertThat(channel.name()).isEqualTo("sms");
    assertThat(channel.handles("phone")).isTrue();
    assertThat(channel.handles("email")).isFalse();
  }

  @Test
  void deliversTheOriginalCode() throws Exception {
    var calls = new AtomicInteger();

    var channel =
        new SmsOtpChannel((destination, code, purpose, locale) -> {
          assertThat(destination).isEqualTo(PHONE);
          assertThat(code).isEqualTo(CODE);
          assertThat(purpose).isEqualTo("register");
          assertThat(locale).isEqualTo("vi");
          calls.incrementAndGet();
          return true;
        });

    channel.send(PHONE, CODE, "register", "vi");

    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  void rejectedDeliveryRaisesAnOtpDeliveryException() {
    var channel = new SmsOtpChannel((destination, code, purpose, locale) -> false);

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("sms-delivery-failed");
  }

  @Test
  void runtimeExceptionDoesNotExposeSensitiveData() {
    var channel =
        new SmsOtpChannel((destination, code, purpose, locale) -> {
          throw new IllegalStateException(destination + ":" + code);
        });

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("sms-delivery-failed")
        .hasNoCause();
  }

  @Test
  void providerDeliveryExceptionIsSanitized() {
    var channel =
        new SmsOtpChannel((destination, code, purpose, locale) -> {
          throw new OtpDeliveryException(destination + ":" + code);
        });

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("sms-delivery-failed")
        .hasNoCause();
  }
}
