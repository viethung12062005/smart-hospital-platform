package org.shp.notification.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.OtpChannel;
import org.shp.notification.app.OtpDeliveryMetrics;
import org.shp.notification.infra.FakeOtpChannel;
import org.shp.notification.infra.SmsOtpChannel;
import org.shp.notification.infra.SmtpEmailOtpChannel;
import org.shp.notification.infra.ZaloOtpChannel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

class OtpChannelConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(OtpChannelConfig.class)
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

  private ApplicationContextRunner realModes() {
    return runner.withPropertyValues("shp.otp.zalo.mode=real", "shp.otp.sms.mode=real");
  }

  private ApplicationContextRunner realTransports() {
    return realModes()
        .withBean(
            ZaloOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true)
        .withBean(
            SmsOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true);
  }

  @Test
  void defaultsToFakeZaloSmsAndEmailAdapters() {
    runner
        .withPropertyValues("spring.profiles.active=test")
        .run(context -> {
          assertThat(context).hasNotFailed();

          var channels = context.getBeansOfType(OtpChannel.class).values();

          assertThat(channels)
              .extracting(OtpChannel::name)
              .containsExactlyInAnyOrder("zalo", "sms", "email");

          assertThat(channels)
              .allMatch(FakeOtpChannel.class::isInstance)
              .allMatch(OtpChannel::simulated);
        });
  }

  @Test
  void omitsFakeOtpAdaptersOutsideLocalAndTestProfiles() {
    runner
        .withPropertyValues("spring.profiles.active=prod")
        .run(context -> assertThat(context.getBeansOfType(OtpChannel.class)).isEmpty());
  }

  @Test
  void realZaloModeRequiresAProviderTransport() {
    realModes()
        .withBean(SmsOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true)
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasStackTraceContaining(
                    "shp.otp.zalo.mode=real needs a ZaloOtpChannel.Transport bean"));
  }

  @Test
  void realSmsModeRequiresAProviderTransport() {
    realModes()
        .withBean(
            ZaloOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true)
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasStackTraceContaining(
                    "shp.otp.sms.mode=real needs a SmsOtpChannel.Transport bean"));
  }

  @Test
  void realPhoneAdaptersAreCreatedWithProvidedTransports() {
    realTransports()
        .run(context -> {
          assertThat(context).hasNotFailed();

          var channels = context.getBeansOfType(OtpChannel.class).values();

          assertThat(channels)
              .anyMatch(ZaloOtpChannel.class::isInstance)
              .anyMatch(SmsOtpChannel.class::isInstance);

          assertThat(channels)
              .filteredOn(channel -> channel.handles("phone"))
              .noneMatch(OtpChannel::simulated);
        });
  }

  @Test
  void realZaloCannotUseFakeSmsFallback() {
    runner
        .withPropertyValues("shp.otp.zalo.mode=real")
        .withBean(
            ZaloOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true)
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void fakeZaloCannotBeMixedWithRealSms() {
    runner
        .withPropertyValues("shp.otp.sms.mode=real")
        .withBean(SmsOtpChannel.Transport.class, () -> (destination, code, purpose, locale) -> true)
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void invalidProviderModeFailsStartup() {
    runner
        .withPropertyValues("shp.otp.zalo.mode=invalid")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void unsupportedRealEmailModeFailsStartup() {
    runner
        .withPropertyValues("shp.otp.email.mode=real")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void realEmailModeCreatesSmtpEmailOtpChannelWhenMailSenderAndFromAreConfigured() {
    runner
        .withPropertyValues(
            "shp.otp.email.mode=real", "shp.otp.email.from=no-reply@shp.example.org")
        .withBean(JavaMailSender.class, JavaMailSenderImpl::new)
        .run(context -> {
          assertThat(context).hasNotFailed();
          var channels = context.getBeansOfType(OtpChannel.class).values();
          assertThat(channels)
              .filteredOn(c -> c.handles("email"))
              .singleElement()
              .isInstanceOf(SmtpEmailOtpChannel.class)
              .matches(c -> !c.simulated());
        });
  }

  @Test
  void invalidZaloTimeoutFailsStartup() {
    realTransports()
        .withPropertyValues("shp.otp.zalo.timeout-ms=31000")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void zaloAndSmsTimeoutsShareThirtySeconds() {
    realTransports()
        .withPropertyValues("shp.otp.zalo.timeout-ms=22000", "shp.otp.sms.timeout-ms=8000")
        .run(context -> assertThat(context).hasNotFailed());

    realTransports()
        .withPropertyValues("shp.otp.zalo.timeout-ms=22001", "shp.otp.sms.timeout-ms=8000")
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasStackTraceContaining("must not exceed 30000 ms together"));
  }

  @Test
  void zaloCannotConsumeTheWholeBudget() {
    realTransports()
        .withPropertyValues("shp.otp.zalo.timeout-ms=30000")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void loadsConfiguredSmsCostAndBudget() {
    runner
        .withPropertyValues("shp.otp.sms.unit-cost=500", "shp.otp.sms.monthly-budget=100000")
        .run(context -> {
          assertThat(context).hasNotFailed();

          var metrics = context.getBean(OtpDeliveryMetrics.class);

          assertThat(metrics.smsUnitCost()).isEqualTo(500);
          assertThat(metrics.monthlySmsBudget()).isEqualTo(100000);
        });
  }
}
