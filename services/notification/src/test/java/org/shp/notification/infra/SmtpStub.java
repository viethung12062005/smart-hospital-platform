package org.shp.notification.infra;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/** Local SMTP stub, so that tests run the real mail sender over a socket. */
final class SmtpStub implements AutoCloseable {

  /** The points at which the stub answers; {@code END} is the reply to the message data. */
  enum Stage {
    GREETING,
    EHLO,
    HELO,
    MAIL,
    RCPT,
    DATA,
    END
  }

  /** Reply that closes the connection without answering. */
  static final String DROP = "drop";

  /** How the connection is protected. */
  enum Security {
    PLAIN,
    STARTTLS,
    SMTPS
  }

  /** Prefix of a reply whose bytes are written exactly as given, after which the stub closes. */
  static final String CLOSE_AFTER = "close-after:";

  /** Reply that never arrives. */
  static final String STALL = "stall";

  private final ServerSocket server;
  private final Map<Stage, String> replies = new ConcurrentHashMap<>();
  private final AtomicInteger messages = new AtomicInteger();

  private final Security security;
  private final SSLContext tls;

  SmtpStub() {
    this(Security.PLAIN, null);
  }

  /** A TLS stub; {@code tls} holds the server key and is also trusted by {@link #sender()}. */
  SmtpStub(Security security, SSLContext tls) {
    this.security = security;
    this.tls = tls;
    try {
      server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Thread acceptor = new Thread(this::accept, "smtp-stub");
    acceptor.setDaemon(true);
    acceptor.start();
  }

  void reply(Stage stage, String reply) {
    replies.put(stage, reply);
  }

  void acceptEverything() {
    replies.clear();
  }

  /** Messages whose data was received completely, whatever the reply was. */
  int receivedMessages() {
    return messages.get();
  }

  JavaMailSenderImpl sender() {
    JavaMailSenderImpl sender = new JavaMailSenderImpl();
    sender.setHost(InetAddress.getLoopbackAddress().getHostAddress());
    sender.setPort(server.getLocalPort());
    String protocol = security == Security.SMTPS ? "smtps" : "smtp";
    sender.setProtocol(protocol);
    String prefix = "mail." + protocol + ".";
    sender.getJavaMailProperties().put(prefix + "connectiontimeout", "2000");
    // A TLS handshake on a loaded build machine needs more than a stalled plain reply does.
    sender.getJavaMailProperties().put(prefix + "timeout", tls == null ? "500" : "10000");
    if (tls != null) {
      sender.getJavaMailProperties().put(prefix + "ssl.socketFactory", tls.getSocketFactory());
    }
    if (security == Security.STARTTLS) {
      sender.getJavaMailProperties().put(prefix + "starttls.required", "true");
      sender.getJavaMailProperties().put(prefix + "starttls.enable", "true");
    }
    return sender;
  }

  private void accept() {
    while (!server.isClosed()) {
      try (Socket connection = server.accept()) {
        if (security == Security.SMTPS) {
          try (Socket secured = secure(connection)) {
            converse(secured);
          }
        } else {
          converse(connection);
        }
      } catch (IOException e) {
        // The client or the test closed the connection.
      }
    }
  }

  private void converse(Socket connection) throws IOException {
    BufferedReader in = reader(connection);
    if (!answer(connection, in, Stage.GREETING, "220 synthetic")) {
      return;
    }
    for (String line = in.readLine(); line != null; line = in.readLine()) {
      if (security == Security.STARTTLS && "STARTTLS".equalsIgnoreCase(line)) {
        write(connection, "220 go ahead");
        try (Socket secured = secure(connection)) {
          commands(secured, reader(secured));
        }
        return;
      }
      if (!command(connection, in, line)) {
        return;
      }
    }
  }

  private void commands(Socket connection, BufferedReader in) throws IOException {
    for (String line = in.readLine(); line != null; line = in.readLine()) {
      if (!command(connection, in, line)) {
        return;
      }
    }
  }

  private static BufferedReader reader(Socket connection) throws IOException {
    return new BufferedReader(
        new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1));
  }

  private Socket secure(Socket connection) throws IOException {
    SSLSocket secured = (SSLSocket) tls.getSocketFactory().createSocket(connection, null, true);
    secured.setUseClientMode(false);
    return secured;
  }

  /** Answers one command; false once the connection is to be closed. */
  private boolean command(Socket connection, BufferedReader in, String line) throws IOException {
    String command = line.length() < 4 ? line : line.substring(0, 4).toUpperCase();
    return switch (command) {
      case "EHLO" ->
          answer(
              connection,
              in,
              Stage.EHLO,
              security == Security.STARTTLS && !(connection instanceof SSLSocket)
                  ? "250-synthetic\r\n250 STARTTLS"
                  : "250 synthetic");
      case "HELO" -> answer(connection, in, Stage.HELO, "250 synthetic");
      case "MAIL" -> answer(connection, in, Stage.MAIL, "250 OK");
      case "RCPT" -> answer(connection, in, Stage.RCPT, "250 OK");
      case "DATA" -> data(connection, in);
      case "QUIT" -> {
        write(connection, "221 bye");
        yield false;
      }
      default -> {
        write(connection, "250 OK");
        yield true;
      }
    };
  }

  private boolean data(Socket connection, BufferedReader in) throws IOException {
    String reply = replies.getOrDefault(Stage.DATA, "354 go ahead");
    if (!answer(connection, in, Stage.DATA, "354 go ahead")) {
      return false;
    }
    if (!reply.startsWith("354")) {
      return true;
    }
    for (String line = in.readLine(); !".".equals(line); line = in.readLine()) {
      if (line == null) {
        return false;
      }
    }
    messages.incrementAndGet();
    return answer(connection, in, Stage.END, "250 accepted");
  }

  private boolean answer(Socket connection, BufferedReader in, Stage stage, String otherwise)
      throws IOException {
    String reply = replies.getOrDefault(stage, otherwise);
    if (DROP.equals(reply)) {
      return false;
    }
    if (STALL.equals(reply)) {
      // Returns when the client gives up and closes the connection.
      while (in.read() >= 0) {
        // Ignores anything the client still writes.
      }
      return false;
    }
    if (reply.startsWith(CLOSE_AFTER)) {
      send(connection, reply.substring(CLOSE_AFTER.length()));
      return false;
    }
    write(connection, reply);
    return true;
  }

  private static void write(Socket connection, String reply) throws IOException {
    send(connection, reply + "\r\n");
  }

  private static void send(Socket connection, String bytes) throws IOException {
    connection.getOutputStream().write(bytes.getBytes(StandardCharsets.ISO_8859_1));
    connection.getOutputStream().flush();
  }

  @Override
  public void close() {
    try {
      server.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
