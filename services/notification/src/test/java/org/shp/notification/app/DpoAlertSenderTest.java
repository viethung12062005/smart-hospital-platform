package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DpoAlertSenderTest {

  private NotificationChannel email;
  private NotificationChannel push;
  private NotificationChannel sms;

  private DpoAlertSender sender;

  @BeforeEach
  void setUp() {
    email = mock(NotificationChannel.class);
    push = mock(NotificationChannel.class);
    sms = mock(NotificationChannel.class);

    when(email.channelName()).thenReturn("email");
    when(push.channelName()).thenReturn("push");
    when(sms.channelName()).thenReturn("sms");

    sender = new DpoAlertSender(List.of(email, push, sms));
  }

  @Test
  void emailAndPushAreIndependent() {
    when(email.prepare(any()))
        .thenReturn(
            NotificationChannel.Preparation.ready(
                () -> email.send(new NotificationMessage("dpo@example.test", "Alert", "Review"))));

    when(push.prepare(any()))
        .thenReturn(
            NotificationChannel.Preparation.ready(
                () -> push.send(new NotificationMessage("fake-token", "Alert", "Review"))));

    when(email.send(any())).thenReturn(NotificationResult.success("email-1"));

    when(push.send(any())).thenReturn(NotificationResult.success("push-1"));

    assertThat(sender.transmit(sender.prepare("email", "dpo@example.test")).successful()).isTrue();

    verify(push, never()).send(any());

    assertThat(sender.transmit(sender.prepare("push", "fake-token")).successful()).isTrue();

    verify(email, times(1)).send(any());
    verify(push, times(1)).send(any());
    verify(sms, never()).send(any());
  }

  @Test
  void preparingDoesNotTransmit() {
    when(email.prepare(any()))
        .thenReturn(
            NotificationChannel.Preparation.ready(
                () -> email.send(new NotificationMessage("dpo@example.test", "Alert", "Review"))));

    var prepared = sender.prepare("email", "dpo@example.test");

    assertThat(prepared.failure()).isNull();
    verify(email, never()).send(any());
  }

  @Test
  void emailFailureDoesNotTriggerPushFallback() {
    when(email.prepare(any()))
        .thenReturn(
            NotificationChannel.Preparation.ready(
                () -> NotificationResult.definiteFailure("provider-error")));

    var result = sender.transmit(sender.prepare("email", "dpo@example.test"));

    assertThat(result.successful()).isFalse();
    assertThat(result.outcomeUnknown()).isFalse();

    verify(push, never()).prepare(any());
    verify(push, never()).send(any());
  }

  @Test
  void unknownOutcomeIsPreserved() {
    when(push.prepare(any()))
        .thenReturn(
            NotificationChannel.Preparation.ready(
                () -> NotificationResult.failure("provider-error")));

    var result = sender.transmit(sender.prepare("push", "fake-token"));

    assertThat(result.successful()).isFalse();
    assertThat(result.outcomeUnknown()).isTrue();
  }

  @Test
  void missingRecipientIsDefiniteFailure() {
    var prepared = sender.prepare("email", null);

    assertThat(prepared.failure().errorCode()).isEqualTo("recipient-unavailable");

    assertThat(prepared.failure().outcomeUnknown()).isFalse();

    verify(email, never()).prepare(any());
  }

  @Test
  void missingAdapterIsDefiniteFailure() {
    var empty = new DpoAlertSender(List.of());

    var prepared = empty.prepare("push", "fake-token");

    assertThat(prepared.failure().errorCode()).isEqualTo("channel-unavailable");
  }

  @Test
  void preparationExceptionIsDefiniteFailure() {
    when(email.prepare(any())).thenThrow(new IllegalStateException("private-data"));

    var prepared = sender.prepare("email", "dpo@example.test");

    assertThat(prepared.failure().errorCode()).isEqualTo("provider-error");

    assertThat(prepared.failure().outcomeUnknown()).isFalse();
  }

  @Test
  void transmissionExceptionIsUnknownOutcome() {
    var prepared =
        NotificationChannel.Preparation.ready(() -> {
          throw new IllegalStateException("private-data");
        });

    var result = sender.transmit(prepared);

    assertThat(result.errorCode()).isEqualTo("provider-error");

    assertThat(result.outcomeUnknown()).isTrue();
  }

  @Test
  void smsIsNotAnAllowedDpoAlertChannel() {
    assertThatThrownBy(() -> sender.prepare("sms", "fake-number"))
        .isInstanceOf(IllegalArgumentException.class);

    verify(sms, never()).prepare(any());
  }

  @Test
  void duplicateChannelRegistrationIsRejected() {
    assertThatThrownBy(() -> new DpoAlertSender(List.of(email, email)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void alertContentContainsNoClinicalDetails() {
    when(email.prepare(any()))
        .thenReturn(NotificationChannel.Preparation.ready(() -> NotificationResult.success(null)));

    sender.prepare("email", "dpo@example.test");

    var captor = org.mockito.ArgumentCaptor.forClass(NotificationMessage.class);

    verify(email).prepare(captor.capture());

    var message = captor.getValue();

    assertThat(message.content())
        .contains("Emergency access", "audit portal")
        .doesNotContain("Patient/", "Practitioner/", "patientId", "diagnosis", "reason");

    assertThat(message.toString()).doesNotContain("dpo@example.test");
  }
}
