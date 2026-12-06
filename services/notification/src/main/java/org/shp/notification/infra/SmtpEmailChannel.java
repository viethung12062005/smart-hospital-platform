package org.shp.notification.infra;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.net.ConnectException;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

/** Email channel that sends through Spring Mail (Gmail SMTP in the real mode). */
public class SmtpEmailChannel implements NotificationChannel {

  private static final String DEFAULT_SUBJECT = "Smart Hospital notification";

  /** A complete, possibly multiline, SMTP reply with a 4xx or 5xx code. */
  private static final Pattern REJECTION_REPLY =
      Pattern.compile("([45]\\d\\d)(?:-[^\\n]*\\n\\1)*(?: [^\\n]*)?\\n?");

  private static final String NESTED_EXCEPTION = ";\n  nested exception is:";

  private final JavaMailSender mailSender;
  private final String from;

  /**
   * A {@link JavaMailSenderImpl} gets the transports of {@link SmtpReplyFraming}, so its mail
   * properties must be complete.
   */
  public SmtpEmailChannel(JavaMailSender mailSender, String from) {
    this.mailSender = Objects.requireNonNull(mailSender, "Mail sender is required");
    if (from == null || from.isBlank()) {
      throw new IllegalArgumentException("Email sender address is required");
    }
    this.from = from;
    if (mailSender instanceof JavaMailSenderImpl smtp) {
      SmtpReplyFraming.install(smtp.getSession());
    }
  }

  @Override
  public String channelName() {
    return "email";
  }

  @Override
  public NotificationResult send(NotificationMessage message) {
    return prepare(message).complete();
  }

  /** Builds the MIME message; the mail server is not contacted. */
  @Override
  public Preparation prepare(NotificationMessage message) {
    Objects.requireNonNull(message, "Notification message is required");
    try {
      MimeMessage mime = mailSender.createMimeMessage();
      MimeMessageHelper helper = new MimeMessageHelper(mime, "UTF-8");
      helper.setFrom(from);
      helper.setTo(message.recipient());
      helper.setSubject(
          message.subject() == null || message.subject().isBlank()
              ? DEFAULT_SUBJECT
              : message.subject());
      helper.setText(message.content(), false);
      return Preparation.ready(() -> transmit(mime));
    } catch (MailParseException | MessagingException e) {
      return Preparation.failed("invalid-recipient");
    } catch (MailException | IllegalArgumentException e) {
      return Preparation.failed("provider-error");
    }
  }

  private NotificationResult transmit(MimeMessage mime) {
    try {
      mailSender.send(mime);
      return NotificationResult.success(null);
    } catch (MailParseException e) {
      return NotificationResult.definiteFailure("invalid-recipient");
    } catch (MailAuthenticationException e) {
      // Refused while connecting, before the message was transmitted.
      return NotificationResult.definiteFailure("provider-error");
    } catch (MailException | IllegalArgumentException e) {
      return failedToConnect(e) || rejectedByServer(e)
          ? NotificationResult.definiteFailure("provider-error")
          : NotificationResult.failure("provider-error");
    }
  }

  /**
   * Spring Mail reports a failed connection (refused, bad greeting, rejected EHLO or STARTTLS) with
   * the connection error as both the cause and the failure of every message. No message was
   * transmitted.
   */
  private static boolean failedToConnect(Throwable failure) {
    if (failure instanceof MailSendException send
        && send.getCause() != null
        && send.getMessageExceptions().length > 0
        && Arrays.stream(send.getMessageExceptions()).allMatch(e -> e == send.getCause())) {
      return true;
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConnectException) {
        return true;
      }
    }
    return false;
  }

  /**
   * True when the server answered a command or the message data with a well-formed 4xx or 5xx
   * reply. A missing or unreadable reply is no rejection, so its outcome stays unknown.
   */
  private static boolean rejectedByServer(Throwable failure) {
    if (failure == null) {
      return false;
    }
    if (failure instanceof SMTPSendFailedException e && isRejection(e.getReturnCode(), e)
        || failure instanceof SMTPSenderFailedException s && isRejection(s.getReturnCode(), s)
        || failure instanceof SMTPAddressFailedException a && isRejection(a.getReturnCode(), a)) {
      return true;
    }
    if (failure instanceof MailSendException send
        && Arrays.stream(send.getMessageExceptions())
            .anyMatch(SmtpEmailChannel::rejectedByServer)) {
      return true;
    }
    // For a MessagingException the cause is the next exception of its chain.
    return rejectedByServer(failure.getCause());
  }

  /**
   * Angus Mail takes the first three characters of any reply as its code, so the reply text is
   * checked too: every line starts with that code, followed by a hyphen on all lines but the last,
   * and by a space or nothing on the last.
   */
  private static boolean isRejection(int replyCode, MessagingException failure) {
    String reply = failure.getMessage();
    if (reply == null) {
      return false;
    }
    // MessagingException appends its chain to the reply text.
    int chain = reply.indexOf(NESTED_EXCEPTION);
    Matcher matcher = REJECTION_REPLY.matcher(chain < 0 ? reply : reply.substring(0, chain));
    return matcher.matches() && Integer.parseInt(matcher.group(1)) == replyCode;
  }
}
