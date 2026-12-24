package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class HttpPractitionerDirectoryClientTest {

  private final AtomicInteger calls = new AtomicInteger();
  private final CountDownLatch release = new CountDownLatch(1);
  private final MutableClock clock = new MutableClock();
  private volatile boolean hang;
  private HttpServer server;
  private HttpPractitionerDirectoryClient client;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        exchange -> {
          calls.incrementAndGet();
          if (hang) {
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          byte[] body =
              "{\"displayName\":\"BS. Test\",\"department\":\"Tim\"}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    client =
        new HttpPractitionerDirectoryClient(
            RestClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .requestFactory(HttpPractitionerDirectoryClient.requestFactory())
                .build(),
            clock);
  }

  @AfterEach
  void stop() {
    release.countDown();
    server.stop(0);
  }

  @Test
  void aHangingClinicalCostsOneTimeoutThenIsNotCalledDuringTheBackoff() {
    hang = true;
    long start = System.nanoTime();
    for (int i = 0; i < 50; i++) {
      assertThat(client.summary("p-" + i)).isEmpty();
    }
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
    assertThat(calls).hasValue(1);

    hang = false;
    clock.now = clock.now.plus(HttpPractitionerDirectoryClient.FAILURE_BACKOFF);
    assertThat(client.summary("p-0")).isPresent();
  }

  @Test
  void evictsOnlyTheLeastRecentlyUsedEntryWhenFull() {
    for (int i = 0; i < HttpPractitionerDirectoryClient.MAX_CACHE_ENTRIES; i++) {
      client.summary("p-" + i);
    }
    client.summary("p-0"); // used again: p-1 is now the oldest
    client.summary("extra");
    int before = calls.get();
    client.summary("p-0");
    client.summary("p-2");
    assertThat(calls).hasValue(before);
    client.summary("p-1");
    assertThat(calls).hasValue(before + 1);
  }

  private static final class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-12-22T09:00:00Z");

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
