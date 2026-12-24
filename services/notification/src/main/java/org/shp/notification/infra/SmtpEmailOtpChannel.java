package org.shp.notification.infra;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.util.Objects;
import org.shp.notification.app.OtpChannel;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * Real email OTP delivery adapter backed by Spring Mail / SMTP relay. Never logs the recipient
 * address or the one-time code.
 */
public final class SmtpEmailOtpChannel implements OtpChannel {

  private final JavaMailSender mailSender;
  private final String from;

  public SmtpEmailOtpChannel(JavaMailSender mailSender, String from) {
    this.mailSender = Objects.requireNonNull(mailSender, "Mail sender is required");
    if (from == null || from.isBlank()) {
      throw new IllegalArgumentException("OTP email sender address is required");
    }
    this.from = from.strip();
    if (mailSender instanceof JavaMailSenderImpl smtp) {
      SmtpReplyFraming.install(smtp.getSession());
    }
  }

  @Override
  public String name() {
    return "email";
  }

  @Override
  public boolean handles(String destinationKind) {
    return "email".equals(destinationKind);
  }

  @Override
  public void send(String destination, String code, String purpose, String locale)
      throws OtpDeliveryException {
    boolean en = "en".equalsIgnoreCase(locale);
    String subject =
        en
            ? "[Smart Hospital] Your one-time verification code"
            : "[Smart Hospital] Mã xác thực một lần (OTP)";
    String purposeText = purposeLabel(purpose, en);
    String body =
        en
            ? "Your Smart Hospital verification code for "
                + purposeText
                + " is:\n\n    "
                + code
                + "\n\nThis code expires in 5 minutes. Do not share this code with anyone."
            : "Mã xác thực một lần (OTP) của bạn cho yêu cầu "
                + purposeText
                + " tại Smart Hospital là:\n\n    "
                + code
                + "\n\nMã có hiệu lực trong 5 phút. Tuyệt đối không chia sẻ mã này cho người khác nếu bạn không thực hiện hoặc không ủy quyền thao tác này.";
    try {
      MimeMessage mime = mailSender.createMimeMessage();
      MimeMessageHelper helper = new MimeMessageHelper(mime, "UTF-8");
      helper.setFrom(from);
      helper.setTo(destination);
      helper.setSubject(subject);
      helper.setText(body, false);
      mailSender.send(mime);
    } catch (MessagingException | MailException | IllegalArgumentException e) {
      throw new OtpDeliveryException("SMTP OTP delivery failed");
    }
  }

  private static String purposeLabel(String purpose, boolean en) {
    if (en) {
      return switch (purpose == null ? "" : purpose) {
        case "register" -> "account registration";
        case "claim-record" -> "linking your hospital record";
        case "link-relative" -> "authorizing a relative profile link";
        case "change-phone" -> "updating contact information";
        default -> "verification";
      };
    }
    return switch (purpose == null ? "" : purpose) {
      case "register" -> "đăng ký tài khoản bệnh nhân";
      case "claim-record" -> "liên kết hồ sơ bệnh án tại viện";
      case "link-relative" -> "ủy quyền liên kết hồ sơ người thân";
      case "change-phone" -> "cập nhật thông tin liên hệ";
      default -> "xác thực bảo mật";
    };
  }
}
