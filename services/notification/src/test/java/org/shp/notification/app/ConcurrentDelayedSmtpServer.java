package org.shp.notification.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Multi-threaded local fake SMTP server for real-socket integration and NFR-P8 throughput tests.
 * Supports configurable per-message delay and an optional hook called while a message is in flight.
 */
final class ConcurrentDelayedSmtpServer implements AutoCloseable {

  record ReceivedEmail(String rcptTo, String rawData) {}

  private final ServerSocket server;
  private final ExecutorService connections;
  private final AtomicLong delayMs = new AtomicLong(0);
  private final AtomicInteger receivedCount = new AtomicInteger(0);
  private final List<ReceivedEmail> received = new CopyOnWriteArrayList<>();
  private final AtomicReference<CountDownLatch> expectedLatch = new AtomicReference<>();
  private final AtomicReference<Runnable> onDataHook = new AtomicReference<>();
  private final AtomicReference<String> endReply = new AtomicReference<>("250 accepted");

  ConcurrentDelayedSmtpServer() {
    try {
      this.server = new ServerSocket(0, 256, InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    this.connections = Executors.newCachedThreadPool();
    Thread acceptor = new Thread(this::acceptLoop, "delayed-smtp-acceptor");
    acceptor.setDaemon(true);
    acceptor.start();
  }

  void setDelayMs(long ms) {
    delayMs.set(ms);
  }

  void setOnDataHook(Runnable hook) {
    onDataHook.set(hook);
  }

  void setEndReply(String reply) {
    endReply.set(reply);
  }

  CountDownLatch expectMessages(int count) {
    CountDownLatch latch = new CountDownLatch(count);
    expectedLatch.set(latch);
    return latch;
  }

  void reset() {
    delayMs.set(0);
    receivedCount.set(0);
    received.clear();
    expectedLatch.set(null);
    onDataHook.set(null);
    endReply.set("250 accepted");
  }

  int count() {
    return receivedCount.get();
  }

  List<ReceivedEmail> messages() {
    return List.copyOf(received);
  }

  int port() {
    return server.getLocalPort();
  }

  JavaMailSenderImpl mailSender() {
    JavaMailSenderImpl sender = new JavaMailSenderImpl();
    sender.setHost(InetAddress.getLoopbackAddress().getHostAddress());
    sender.setPort(server.getLocalPort());
    sender.setProtocol("smtp");
    sender.getJavaMailProperties().put("mail.smtp.connectiontimeout", "5000");
    sender.getJavaMailProperties().put("mail.smtp.timeout", "15000");
    sender.getJavaMailProperties().put("mail.smtp.writetimeout", "15000");
    return sender;
  }

  private void acceptLoop() {
    while (!server.isClosed()) {
      try {
        Socket socket = server.accept();
        connections.submit(() -> handle(socket));
      } catch (IOException e) {
        // Server closed.
      }
    }
  }

  private void handle(Socket socket) {
    try (socket) {
      BufferedReader in =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
      write(socket, "220 synthetic-smtp");
      String rcptTo = "";
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        String upper = line.length() < 4 ? line.toUpperCase() : line.substring(0, 4).toUpperCase();
        switch (upper) {
          case "EHLO", "HELO" -> write(socket, "250 synthetic-smtp");
          case "MAIL" -> write(socket, "250 OK");
          case "RCPT" -> {
            rcptTo = line;
            write(socket, "250 OK");
          }
          case "DATA" -> {
            write(socket, "354 go ahead");
            StringBuilder data = new StringBuilder();
            for (String dataLine = in.readLine();
                dataLine != null && !".".equals(dataLine);
                dataLine = in.readLine()) {
              data.append(dataLine).append('\n');
            }
            Runnable hook = onDataHook.get();
            if (hook != null) {
              hook.run();
            }
            long delay = delayMs.get();
            if (delay > 0) {
              Thread.sleep(delay);
            }
            String reply = endReply.get();
            if ("drop".equals(reply)) {
              return;
            }
            if (reply.startsWith("250")) {
              received.add(new ReceivedEmail(rcptTo, data.toString()));
              receivedCount.incrementAndGet();
              CountDownLatch latch = expectedLatch.get();
              if (latch != null) {
                latch.countDown();
              }
            }
            write(socket, reply);
          }
          case "QUIT" -> {
            write(socket, "221 bye");
            return;
          }
          default -> write(socket, "250 OK");
        }
      }
    } catch (Exception ignored) {
      // Connection closed or interrupted.
    }
  }

  private static void write(Socket socket, String reply) throws IOException {
    socket.getOutputStream().write((reply + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
    socket.getOutputStream().flush();
  }

  @Override
  public void close() {
    try {
      server.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      connections.shutdownNow();
    }
  }
}
