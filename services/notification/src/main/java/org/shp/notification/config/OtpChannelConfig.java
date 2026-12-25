package org.shp.notification.config;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.shp.notification.app.OtpChannel;
import org.shp.notification.app.OtpDeliveryMetrics;
import org.shp.notification.infra.FakeOtpChannel;
import org.shp.notification.infra.SmsOtpChannel;
import org.shp.notification.infra.SmtpEmailOtpChannel;
import org.shp.notification.infra.ZaloOtpChannel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.mail.javamail.JavaMailSender;

@Configuration(proxyBeanMethods = false)
public class OtpChannelConfig {

  /** AC-RG.3: a code that Zalo does not deliver reaches SMS within this time. */
  private static final Duration PHONE_DELIVERY_BUDGET = Duration.ofSeconds(30);

  @Bean(destroyMethod = "shutdownNow")
  ExecutorService zaloOtpExecutor() {
    return deliveryExecutor();
  }

  /** Separate from Zalo's pool, so hung Zalo calls cannot starve the fallback. */
  @Bean(destroyMethod = "shutdownNow")
  ExecutorService smsOtpExecutor() {
    return deliveryExecutor();
  }

  private static ExecutorService deliveryExecutor() {
    return new ThreadPoolExecutor(
        4,
        8,
        60,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32),
        new ThreadPoolExecutor.AbortPolicy());
  }

  @Bean
  @Profile({"local", "test"})
  @ConditionalOnProperty(name = "shp.otp.zalo.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeZaloOtpChannel() {
    return new FakeOtpChannel("zalo", Set.of("phone"));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.zalo.mode", havingValue = "real")
  OtpChannel zaloOtpChannel(
      ObjectProvider<ZaloOtpChannel.Transport> transport,
      @Qualifier("zaloOtpExecutor") ExecutorService executor,
      @Value("${shp.otp.zalo.timeout-ms:20000}") long timeoutMs) {

    return new ZaloOtpChannel(
        required(transport, "zalo", "ZaloOtpChannel"), executor, Duration.ofMillis(timeoutMs));
  }

  @Bean
  @Profile({"local", "test"})
  @ConditionalOnProperty(name = "shp.otp.sms.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeSmsOtpChannel() {
    return new FakeOtpChannel("sms", Set.of("phone"));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.sms.mode", havingValue = "real")
  OtpChannel smsOtpChannel(
      ObjectProvider<SmsOtpChannel.Transport> transport,
      @Qualifier("smsOtpExecutor") ExecutorService executor,
      @Value("${shp.otp.zalo.timeout-ms:20000}") long zaloTimeoutMs,
      @Value("${shp.otp.sms.timeout-ms:8000}") long timeoutMs) {

    if (Math.addExact(zaloTimeoutMs, timeoutMs) > PHONE_DELIVERY_BUDGET.toMillis()) {
      throw new IllegalStateException(
          "shp.otp.zalo.timeout-ms and shp.otp.sms.timeout-ms must not exceed "
              + PHONE_DELIVERY_BUDGET.toMillis()
              + " ms together");
    }

    return new SmsOtpChannel(
        required(transport, "sms", "SmsOtpChannel"), executor, Duration.ofMillis(timeoutMs));
  }

  /** No provider is selected yet (ADR-0018), so real mode needs a transport from the deployment. */
  private static <T> T required(ObjectProvider<T> transport, String channel, String adapter) {
    T bean = transport.getIfAvailable();

    if (bean == null) {
      throw new IllegalStateException(
          "shp.otp." + channel + ".mode=real needs a " + adapter + ".Transport bean");
    }

    return bean;
  }

  @Bean
  @Profile({"local", "test"})
  @ConditionalOnProperty(name = "shp.otp.email.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeEmailOtpChannel() {
    return new FakeOtpChannel("email", Set.of("email"));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.email.mode", havingValue = "real")
  OtpChannel smtpEmailOtpChannel(
      ObjectProvider<JavaMailSender> mailSender,
      @Value("${shp.otp.email.from:${shp.notification.channel.email.from:}}") String from) {
    JavaMailSender sender = mailSender.getIfAvailable();
    if (sender == null) {
      throw new IllegalStateException("shp.otp.email.mode=real needs a JavaMailSender bean");
    }
    if (from == null || from.isBlank()) {
      throw new IllegalStateException("shp.otp.email.from is required in real email OTP mode");
    }
    return new SmtpEmailOtpChannel(sender, from);
  }

  @Bean
  OtpDeliveryMetrics otpDeliveryMetrics(
      MeterRegistry registry,
      @Value("${shp.otp.zalo.mode:fake}") String zaloMode,
      @Value("${shp.otp.sms.mode:fake}") String smsMode,
      @Value("${shp.otp.email.mode:fake}") String emailMode,
      @Value("${shp.otp.sms.unit-cost:0}") double unitCost,
      @Value("${shp.otp.sms.monthly-budget:0}") double monthlyBudget) {

    if (!Set.of("fake", "real").contains(zaloMode)
        || !Set.of("fake", "real").contains(smsMode)
        || !Set.of("fake", "real").contains(emailMode)) {
      throw new IllegalStateException("Invalid OTP provider mode");
    }

    if (!zaloMode.equals(smsMode)) {
      throw new IllegalStateException("Zalo and SMS OTP modes must match");
    }

    return new OtpDeliveryMetrics(registry, unitCost, monthlyBudget);
  }
}
