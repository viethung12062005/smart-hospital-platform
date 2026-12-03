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
import org.shp.notification.infra.ZaloOtpChannel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OtpChannelConfig {

  @Bean(destroyMethod = "shutdownNow")
  ExecutorService zaloOtpExecutor() {
    return new ThreadPoolExecutor(
        4,
        8,
        60,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32),
        new ThreadPoolExecutor.AbortPolicy());
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.zalo.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeZaloOtpChannel() {
    return new FakeOtpChannel("zalo", Set.of("phone"));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.zalo.mode", havingValue = "real")
  OtpChannel zaloOtpChannel(
      ZaloOtpChannel.Transport transport,
      @Qualifier("zaloOtpExecutor") ExecutorService executor,
      @Value("${shp.otp.zalo.timeout-ms:30000}") long timeoutMs) {

    return new ZaloOtpChannel(transport, executor, Duration.ofMillis(timeoutMs));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.sms.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeSmsOtpChannel() {
    return new FakeOtpChannel("sms", Set.of("phone"));
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.sms.mode", havingValue = "real")
  OtpChannel smsOtpChannel(SmsOtpChannel.Transport transport) {
    return new SmsOtpChannel(transport);
  }

  @Bean
  @ConditionalOnProperty(name = "shp.otp.email.mode", havingValue = "fake", matchIfMissing = true)
  OtpChannel fakeEmailOtpChannel() {
    return new FakeOtpChannel("email", Set.of("email"));
  }

  @Bean
  OtpDeliveryMetrics otpDeliveryMetrics(
      MeterRegistry registry,
      @Value("${shp.otp.zalo.mode:fake}") String zaloMode,
      @Value("${shp.otp.sms.mode:fake}") String smsMode,
      @Value("${shp.otp.email.mode:fake}") String emailMode,
      @Value("${shp.otp.sms.unit-cost:0}") double unitCost,
      @Value("${shp.otp.sms.monthly-budget:0}") double monthlyBudget) {

    if (!Set.of("fake", "real").contains(zaloMode) || !Set.of("fake", "real").contains(smsMode)) {
      throw new IllegalStateException("Invalid OTP provider mode");
    }

    if (!zaloMode.equals(smsMode)) {
      throw new IllegalStateException("Zalo and SMS OTP modes must match");
    }

    if (!"fake".equals(emailMode)) {
      throw new IllegalStateException("Only fake email OTP mode is currently supported");
    }

    return new OtpDeliveryMetrics(registry, unitCost, monthlyBudget);
  }
}
