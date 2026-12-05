package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.infra.SmtpStub.Stage;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

class SmtpEmailChannelTest {

  private final JavaMailSender sender = mock(JavaMailSender.class);

  private SmtpEmailChannel channel() {
    when(sender.createMimeMessage())
        .thenReturn(new MimeMessage(Session.getInstance(new Properties())));
    return new SmtpEmailChannel(sender, "noreply@example.test");
  }

  @Test
  void sendsMailAndReportsSuccess() {
    SmtpEmailChannel channel = channel();

    NotificationResult result =
        channel.send(new NotificationMessage("patient@example.test", "Reminder", "Visit tomorrow"));

    assertThat(channel.channelName()).isEqualTo("email");
    assertThat(result.successful()).isTrue();
    verify(sender).send(any(MimeMessage.class));
  }

  @Test
  void mapsSmtpFailureToProviderError() {
    SmtpEmailChannel channel = channel();
    doThrow(new MailSendException("down")).when(sender).send(any(MimeMessage.class));

    NotificationResult result = channel.send(new NotificationMessage("a@example.test", null, "c"));

    assertThat(result.successful()).isFalse();
    assertThat(result.errorCode()).isEqualTo("provider-error");
    assertThat(result.outcomeUnknown()).isTrue();
  }

  @Test
  void authenticationFailureIsDefinitelyNotAccepted() {
    SmtpEmailChannel channel = channel();
    doThrow(new org.springframework.mail.MailAuthenticationException("rejected"))
        .when(sender)
        .send(any(MimeMessage.class));
    NotificationResult result = channel.send(new NotificationMessage("a@example.test", null, "c"));
    assertThat(result.outcomeUnknown()).isFalse();
    assertThat(result.errorCode()).isEqualTo("provider-error");
  }

  @Test
  void connectFailureIsDefinitelyNotAccepted() {
    SmtpEmailChannel channel = channel();
    doThrow(new MailSendException("connect failed", new java.net.ConnectException("refused")))
        .when(sender)
        .send(any(MimeMessage.class));
    NotificationResult result = channel.send(new NotificationMessage("a@example.test", null, "c"));
    assertThat(result.outcomeUnknown()).isFalse();
    assertThat(result.successful()).isFalse();
  }

  @Test
  void anAcceptedMessageOverSmtpIsSuccess() {
    try (SmtpStub smtp = new SmtpStub()) {
      assertThat(sendOver(smtp).successful()).isTrue();
      assertThat(smtp.receivedMessages()).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "GREETING, 421 synthetic busy, 0",
    "GREETING, 554 synthetic refused, 0",
    "MAIL, 451 synthetic local error, 0",
    "MAIL, 550 synthetic refused, 0",
    "RCPT, 450 synthetic mailbox busy, 0",
    "RCPT, 550 synthetic no such user, 0",
    "DATA, 451 synthetic local error, 0",
    "DATA, 554 synthetic refused, 0",
    "END, 421 synthetic closing, 1",
    "END, 451 synthetic local error, 1",
    "END, 452 synthetic out of storage, 1",
    "END, 550 synthetic refused, 1",
    "END, 554 synthetic refused, 1"
  })
  void anExplicitSmtpRejectionIsDefiniteAndRetryable(Stage stage, String reply, int received) {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(stage, reply);

      NotificationResult result = sendOver(smtp);

      assertThat(result.successful()).isFalse();
      assertThat(result.outcomeUnknown()).isFalse();
      assertThat(result.errorCode()).isEqualTo("provider-error");
      assertThat(smtp.receivedMessages()).isEqualTo(received);
    }
  }

  @Test
  void aRejectedGreetingCommandIsDefinite() {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(Stage.EHLO, "554 synthetic refused");
      smtp.reply(Stage.HELO, "554 synthetic refused");

      assertThat(sendOver(smtp).outcomeUnknown()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {SmtpStub.DROP, SmtpStub.STALL, "synthetic garbage", "354 unexpected"})
  void messageDataWithoutAReadableReplyIsUnknown(String reply) {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(Stage.END, reply);

      NotificationResult result = sendOver(smtp);

      assertThat(result.successful()).isFalse();
      assertThat(result.outcomeUnknown()).isTrue();
      assertThat(smtp.receivedMessages()).isEqualTo(1);
    }
  }

  /** The mail library reads a code from the first three characters of any reply. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "451garbage",
        "550garbage",
        "4510 synthetic",
        "451-synthetic\r\n451garbage",
        "451-synthetic\r\n250 accepted",
        "451-synthetic truncated"
      })
  void aMalformedReplyToTheMessageDataIsUnknown(String reply) {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(Stage.END, reply);

      NotificationResult result = sendOver(smtp);

      assertThat(result.successful()).isFalse();
      assertThat(result.outcomeUnknown()).isTrue();
      assertThat(smtp.receivedMessages()).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @CsvSource({"MAIL, 550garbage", "RCPT, 451garbage", "RCPT, 550garbage", "DATA, 451garbage"})
  void aMalformedReplyToACommandIsNotARejection(Stage stage, String reply) {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(stage, reply);

      assertThat(sendOver(smtp).outcomeUnknown()).isTrue();
      assertThat(smtp.receivedMessages()).isZero();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"451", "451-synthetic\r\n451 local error", "554-synthetic\r\n554"})
  void aWellFormedBareOrMultilineRejectionIsDefinite(String reply) {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(Stage.END, reply);

      assertThat(sendOver(smtp).outcomeUnknown()).isFalse();
    }
  }

  @Test
  void preparationDoesNotContactTheMailServer() {
    SmtpEmailChannel channel = channel();

    NotificationChannel.Preparation preparation =
        channel.prepare(new NotificationMessage("a@example.test", null, "c"));

    assertThat(preparation.failure()).isNull();
    verify(sender, never()).send(any(MimeMessage.class));
  }

  private static NotificationResult sendOver(SmtpStub smtp) {
    return new SmtpEmailChannel(smtp.sender(), "noreply@example.test")
        .send(new NotificationMessage("patient@example.test", "Reminder", "Visit tomorrow"));
  }

  @Test
  void rejectsMissingSenderAddress() {
    assertThatThrownBy(() -> new SmtpEmailChannel(sender, " "))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
