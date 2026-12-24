package org.shp.notification.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.OtpChannel;
import org.shp.notification.infra.FakeNotificationChannel;
import org.shp.notification.infra.FakeOtpChannel;
import org.shp.notification.infra.SmtpEmailChannel;
import org.shp.notification.infra.SmtpEmailOtpChannel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

class EmailOnlyProductionPolicyTest {

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties({
    NotificationChannelSettings.class,
    ReminderDispatchProperties.class
  })
  static class BaseConfig {
    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class MailSenderConfig {
    @Bean
    JavaMailSender javaMailSender() {
      return new JavaMailSenderImpl();
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(
              BaseConfig.class,
              NotificationChannelConfig.class,
              OtpChannelConfig.class,
              NotificationProductionGuardConfig.class);

  @Test
  void productionProfileRefusesFakeEmailChannel() {
    runner
        .withPropertyValues(
            "spring.profiles.active=prod",
            "shp.notification.enabled-channels=email",
            "shp.notification.channel.email.mode=fake",
            "shp.otp.email.mode=fake",
            "shp.notification.reminders.manage-base-url=https://app.shp.example.org/appointments")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context)
              .getFailure()
              .rootCause()
              .hasMessageContaining("email")
              .hasMessageContaining("real");
        });
  }

  @Test
  void productionProfileRefusesFakeOtpEmailChannelEvenWhenReminderEmailIsReal() {
    runner
        .withUserConfiguration(MailSenderConfig.class)
        .withPropertyValues(
            "spring.profiles.active=prod",
            "shp.notification.enabled-channels=email",
            "shp.notification.channel.email.mode=real",
            "shp.notification.channel.email.from=noreply@shp.example.org",
            "shp.otp.email.mode=fake",
            "shp.notification.reminders.manage-base-url=https://app.shp.example.org/appointments")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context)
              .getFailure()
              .rootCause()
              .hasMessageContaining("OTP")
              .hasMessageContaining("email");
        });
  }

  @Test
  void productionProfileRefusesLocalPlaceholderManageUrlWhenDispatchEnabled() {
    runner
        .withUserConfiguration(MailSenderConfig.class)
        .withPropertyValues(
            "spring.profiles.active=prod",
            "shp.notification.enabled-channels=email",
            "shp.notification.channel.email.mode=real",
            "shp.notification.channel.email.from=noreply@shp.example.org",
            "shp.otp.email.mode=real",
            "shp.notification.reminders.dispatch.enabled=true",
            "shp.notification.reminders.manage-base-url=https://shp.local/appointments")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context).getFailure().rootCause().hasMessageContaining("manage-base-url");
        });
  }

  @Test
  void productionProfileStartsWithRealEmailOnlyAndNoFakeAdapters() {
    runner
        .withUserConfiguration(MailSenderConfig.class)
        .withPropertyValues(
            "spring.profiles.active=prod",
            "shp.notification.enabled-channels=email",
            "shp.notification.channel.email.mode=real",
            "shp.notification.channel.email.from=noreply@shp.example.org",
            "shp.otp.email.mode=real",
            "shp.notification.reminders.dispatch.enabled=true",
            "shp.notification.reminders.manage-base-url=https://app.shp.example.org/appointments")
        .run(context -> {
          assertThat(context).hasNotFailed();
          List<NotificationChannel> notifChannels =
              List.copyOf(context.getBeansOfType(NotificationChannel.class).values());
          assertThat(notifChannels)
              .hasSize(1)
              .allMatch(SmtpEmailChannel.class::isInstance)
              .noneMatch(FakeNotificationChannel.class::isInstance);
          List<OtpChannel> otpChannels =
              List.copyOf(context.getBeansOfType(OtpChannel.class).values());
          assertThat(otpChannels)
              .hasSize(1)
              .allMatch(SmtpEmailOtpChannel.class::isInstance)
              .noneMatch(FakeOtpChannel.class::isInstance);
        });
  }

  @Test
  void testProfileAllowsFakeAdaptersAndDefaultsEnabledChannelsToEmailOnly() {
    runner
        .withPropertyValues("spring.profiles.active=test")
        .run(context -> {
          assertThat(context).hasNotFailed();
          NotificationChannelSettings settings = context.getBean(NotificationChannelSettings.class);
          assertThat(settings.getEnabledChannels()).containsExactly("email");
          assertThat(settings.enabledReminderChannels()).containsExactly("email");
          assertThat(settings.enabledDpoChannels()).containsExactly("email");
          assertThat(settings.enabledOtpChannels()).containsExactly("email");
        });
  }
}
