package org.shp.notification.infra;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import org.eclipse.angus.mail.smtp.SMTPSSLTransport;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.eclipse.angus.mail.util.LineInputStream;

/**
 * SMTP transports that report no reply code unless every reply line ends with exactly CRLF. Angus
 * Mail also ends a line at a bare LF, a bare CR or the end of the stream, so a partial or malformed
 * {@code 451} reply reads like a complete rejection. The framing is only visible below its line
 * reader, which it rebuilds after STARTTLS and offers no hook for; the reader is therefore replaced
 * reflectively, on the decrypted stream.
 *
 * <p>This depends on the private {@code SMTPTransport} fields {@code serverInput} and {@code
 * lineInputStream} of Angus Mail 2.0.5. If an upgrade removes one, initialization of this class,
 * and with it the construction of the email channel, fails.
 */
final class SmtpReplyFraming {

  private static final Field SERVER_INPUT = field("serverInput");
  private static final Field LINE_READER = field("lineInputStream");

  private SmtpReplyFraming() {}

  /** Makes the {@code smtp} and {@code smtps} transports of the session keep the reply framing. */
  static void install(Session session) {
    try {
      session.setProvider(provider("smtp", Plain.class));
      session.setProvider(provider("smtps", Tls.class));
    } catch (jakarta.mail.NoSuchProviderException e) {
      throw new IllegalStateException("SMTP transport cannot be installed", e);
    }
  }

  private static Provider provider(String protocol, Class<?> transport) {
    return new Provider(
        Provider.Type.TRANSPORT, protocol, transport.getName(), "Smart Hospital", null);
  }

  /** {@code smtp}, with or without STARTTLS. */
  public static final class Plain extends SMTPTransport {

    private final Reader reader = new Reader();

    public Plain(Session session, URLName url) {
      super(session, url);
    }

    @Override
    protected int readServerResponse() throws MessagingException {
      reader.attach(this);
      int code = super.readServerResponse();
      return reader.misframed() ? -1 : code;
    }
  }

  /** {@code smtps}. */
  public static final class Tls extends SMTPSSLTransport {

    private final Reader reader = new Reader();

    public Tls(Session session, URLName url) {
      super(session, url);
    }

    @Override
    protected int readServerResponse() throws MessagingException {
      reader.attach(this);
      int code = super.readServerResponse();
      return reader.misframed() ? -1 : code;
    }
  }

  /** The line reader of one transport, rebuilt over a stream that watches where it ends. */
  private static final class Reader {

    private FramedInput input;
    private LineInputStream lines;

    void attach(SMTPTransport transport) throws MessagingException {
      try {
        Object current = LINE_READER.get(transport);
        if (current != null && current != lines) {
          // A new connection or the start of TLS.
          input = new FramedInput((InputStream) SERVER_INPUT.get(transport));
          lines = new LineInputStream(input);
          LINE_READER.set(transport, lines);
        }
      } catch (IllegalAccessException e) {
        throw new MessagingException("SMTP reply framing is unavailable", e);
      }
    }

    boolean misframed() {
      return input != null && input.misframed;
    }
  }

  /**
   * Notes a CR or LF outside a CRLF pair, and a stream that ends inside a line. Once misframed, a
   * connection stays so.
   */
  private static final class FramedInput extends FilterInputStream {

    private int previous = '\n';
    private boolean misframed;

    FramedInput(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int value = super.read();
      if (value < 0) {
        misframed |= previous != '\n';
      } else {
        track(value);
      }
      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      int count = super.read(buffer, offset, length);
      if (count < 0) {
        misframed |= previous != '\n';
      }
      for (int i = 0; i < count; i++) {
        track(buffer[offset + i]);
      }
      return count;
    }

    /** The line reader would otherwise rewind after a stray CR and pass bytes through twice. */
    @Override
    public boolean markSupported() {
      return false;
    }

    private void track(int value) {
      misframed |= (previous == '\r') != (value == '\n');
      previous = value;
    }
  }

  private static Field field(String name) {
    try {
      Field field = SMTPTransport.class.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (NoSuchFieldException e) {
      throw new IllegalStateException("Unsupported Angus Mail version: no field " + name, e);
    }
  }
}
