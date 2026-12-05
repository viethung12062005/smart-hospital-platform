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

  /** Reply that never arrives. */
  static final String STALL = "stall";

  private final ServerSocket server;
  private final Map<Stage, String> replies = new ConcurrentHashMap<>();
  private final AtomicInteger messages = new AtomicInteger();

  SmtpStub() {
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
    sender.getJavaMailProperties().put("mail.smtp.connectiontimeout", "2000");
    sender.getJavaMailProperties().put("mail.smtp.timeout", "500");
    return sender;
  }

  private void accept() {
    while (!server.isClosed()) {
      try (Socket connection = server.accept()) {
        converse(connection);
      } catch (IOException e) {
        // The client or the test closed the connection.
      }
    }
  }

  private void converse(Socket connection) throws IOException {
    BufferedReader in =
        new BufferedReader(
            new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1));
    if (!answer(connection, in, Stage.GREETING, "220 synthetic")) {
      return;
    }
    for (String line = in.readLine(); line != null; line = in.readLine()) {
      String command = line.length() < 4 ? line : line.substring(0, 4).toUpperCase();
      boolean open =
          switch (command) {
            case "EHLO" -> answer(connection, in, Stage.EHLO, "250 synthetic");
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
      if (!open) {
        return;
      }
    }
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
    write(connection, reply);
    return true;
  }

  private static void write(Socket connection, String reply) throws IOException {
    connection.getOutputStream().write((reply + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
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
