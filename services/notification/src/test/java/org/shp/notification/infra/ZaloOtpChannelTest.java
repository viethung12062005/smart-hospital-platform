package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.OtpChannel.OtpDeliveryException;

class ZaloOtpChannelTest {

  private static final String PHONE = "+84900000001";
  private static final String CODE = "123456";

  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  @AfterEach
  void closeExecutor() {
    executor.shutdownNow();
  }

  @Test
  void handlesPhoneButNotEmail() {
    var channel =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> true, executor, Duration.ofSeconds(30));

    assertThat(channel.name()).isEqualTo("zalo");
    assertThat(channel.handles("phone")).isTrue();
    assertThat(channel.handles("email")).isFalse();
  }

  @Test
  void deliversTheOriginalCode() throws Exception {
    var calls = new AtomicInteger();

    var channel =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              assertThat(destination).isEqualTo(PHONE);
              assertThat(code).isEqualTo(CODE);
              assertThat(purpose).isEqualTo("register");
              assertThat(locale).isEqualTo("vi");
              calls.incrementAndGet();
              return true;
            },
            executor,
            Duration.ofSeconds(30));

    channel.send(PHONE, CODE, "register", "vi");

    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  void rejectedDeliveryRaisesAnOtpDeliveryException() {
    var channel =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> false, executor, Duration.ofSeconds(30));

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("zalo-delivery-failed");
  }

  @Test
  void providerExceptionDoesNotExposeSensitiveData() {
    var channel =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              throw new IllegalStateException(destination + ":" + code);
            },
            executor,
            Duration.ofSeconds(30));

    assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
        .isInstanceOf(OtpDeliveryException.class)
        .hasMessage("zalo-delivery-failed")
        .hasNoCause();
  }

  @Test
  void unavailableDeliveryTimesOut() {
    var blocked = new CountDownLatch(1);

    var channel =
        new ZaloOtpChannel(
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

    long start = System.nanoTime();

    try {
      assertThatThrownBy(() -> channel.send(PHONE, CODE, "register", "vi"))
          .isInstanceOf(OtpDeliveryException.class)
          .hasMessage("zalo-delivery-timeout");

      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    } finally {
      blocked.countDown();
    }
  }

  @Test
  void timeoutCannotExceedThirtySeconds() {
    assertThatThrownBy(() ->
            new ZaloOtpChannel(
                (destination, code, purpose, locale) -> true, executor, Duration.ofSeconds(31)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void zeroTimeoutIsRejected() {
    assertThatThrownBy(() ->
            new ZaloOtpChannel(
                (destination, code, purpose, locale) -> true, executor, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
