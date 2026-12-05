package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.OtpChannel.OtpDeliveryException;

class SmsOtpChannelTest {

  private static final String PHONE = "+84900000001";
  private static final String CODE = "123456";

  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  @AfterEach
  void closeExecutor() {
    executor.shutdownNow();
  }

  private SmsOtpChannel channel(SmsOtpChannel.Transport transport) {
    return new SmsOtpChannel(transport, executor, Duration.ofSeconds(8));
  }

  @Test
  void handlesPhoneButNotEmail() {
    var channel = channel((destination, code, purpose, locale) -> true);

    assertThat(channel.name()).isEqualTo("sms");
    assertThat(channel.handles("phone")).isTrue();
    assertThat(channel.handles("email")).isFalse();
  }

  @Test
  void deliversTheOriginalCode() throws Exception {
    var calls = new AtomicInteger();

    var channel =
        channel((destination, code, purpose, locale) -> {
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
    var channel = channel((destination, code, purpose, locale) -> false);

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("sms-delivery-failed");
  }

  @Test
  void runtimeExceptionDoesNotExposeSensitiveData() {
    var channel =
        channel((destination, code, purpose, locale) -> {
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
        channel((destination, code, purpose, locale) -> {
          throw new OtpDeliveryException(destination + ":" + code);
        });

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("sms-delivery-failed")
        .hasNoCause();
  }

  @Test
  void hungDeliveryTimesOut() {
    var blocked = new CountDownLatch(1);
    var channel =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              try {
                blocked.await();
                return true;
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
              }
            },
            executor,
            Duration.ofMillis(100));

    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () ->
              assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
                  .isInstanceOf(OtpDeliveryException.class)
                  .hasMessage("sms-delivery-timeout"));
    } finally {
      blocked.countDown();
    }
  }

  @Test
  void timeoutMustBePositiveAndWithinThirtySeconds() {
    for (var timeout : List.of(Duration.ZERO, Duration.ofSeconds(31))) {
      assertThatThrownBy(() ->
              new SmsOtpChannel((destination, code, purpose, locale) -> true, executor, timeout))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
