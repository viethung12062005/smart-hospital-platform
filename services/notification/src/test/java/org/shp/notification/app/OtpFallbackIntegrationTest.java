package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.infra.FakeOtpChannel;
import org.shp.notification.infra.MongoOtpStore;
import org.shp.notification.infra.SmsOtpChannel;
import org.shp.notification.infra.ZaloOtpChannel;
import org.shp.web.errors.ShpException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** AC-RG.3: Zalo-first OTP delivery and automatic SMS fallback. */
@Testcontainers
class OtpFallbackIntegrationTest {

  private static final String PHONE = "+84900000001";
  private static final String EMAIL = "patient@example.test";
  private static final String PREFIX = "shp.notification.otp.";

  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static MongoClient client;
  private static MongoTemplate mongo;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private final OtpDeliveryMetrics metrics = new OtpDeliveryMetrics(registry, 500, 100000);

  private final ExecutorService executor = Executors.newCachedThreadPool();

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
    mongo = new MongoTemplate(client, "otp-fallback-test");
  }

  @AfterAll
  static void closeClient() {
    client.close();
  }

  @BeforeEach
  void reset() {
    mongo.dropCollection(MongoOtpStore.CHALLENGES);
    mongo.dropCollection(MongoOtpStore.SEND_LOG);
  }

  @AfterEach
  void closeResources() {
    executor.shutdownNow();
    registry.close();
  }

  private OtpService service(OtpChannel... channels) {
    return new OtpService(
        new MongoOtpStore(mongo),
        List.of(channels),
        Clock.systemUTC(),
        "synthetic-test-only-hmac-key".getBytes(StandardCharsets.UTF_8),
        metrics);
  }

  private OtpService.Sent send(OtpService otp) {
    return otp.send("register", "phone", PHONE, "vi", null);
  }

  private double counter(String suffix, String... tags) {
    var counter = registry.find(PREFIX + suffix).tags(tags).counter();

    return counter == null ? 0 : counter.count();
  }

  @Test
  void zaloIsPreferredEvenWhenSmsIsRegisteredFirst() {
    var zalo = new FakeOtpChannel("zalo", Set.of("phone"));
    var sms = new FakeOtpChannel("sms", Set.of("phone"));

    var otp = service(sms, zalo);
    var sent = send(otp);

    assertThat(sent.channel()).isEqualTo("zalo");
    assertThat(zalo.lastCode(PHONE)).matches("\\d{6}");
    assertThat(sms.lastCode(PHONE)).isNull();

    assertThat(otp.verify(sent.challengeId(), zalo.lastCode(PHONE))).isTrue();

    assertThat(counter("sms.fallback")).isZero();
    assertThat(counter("requests", "kind", "phone")).isEqualTo(1);
  }

  @Test
  void rejectedZaloDeliveryFallsBackWithExactlyTheSameCode() {
    var zaloCode = new AtomicReference<String>();
    var smsCode = new AtomicReference<String>();

    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              zaloCode.set(code);
              return false;
            },
            executor,
            Duration.ofSeconds(30));

    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              smsCode.set(code);
              return true;
            },
            executor,
            Duration.ofSeconds(8));

    var otp = service(zalo, sms);
    var sent = send(otp);

    assertThat(sent.channel()).isEqualTo("sms");
    assertThat(zaloCode.get()).matches("\\d{6}");
    assertThat(smsCode.get()).isEqualTo(zaloCode.get());

    assertThat(otp.verify(sent.challengeId(), smsCode.get())).isTrue();

    assertThat(mongo.getCollection(MongoOtpStore.CHALLENGES).countDocuments()).isEqualTo(1);

    assertThat(mongo.getCollection(MongoOtpStore.SEND_LOG).countDocuments()).isEqualTo(1);

    assertThat(counter("sms.fallback")).isEqualTo(1);
    assertThat(counter("sms.messages")).isEqualTo(1);
    assertThat(counter("sms.estimated.cost")).isEqualTo(500);
  }

  @Test
  void zaloTimeoutTriggersSmsFallbackWithTheSameCode() {
    var zaloCode = new AtomicReference<String>();
    var smsCode = new AtomicReference<String>();
    var blocked = new CountDownLatch(1);

    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              zaloCode.set(code);

              try {
                blocked.await();
                return true;
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
              }
            },
            executor,
            Duration.ofSeconds(1));

    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              smsCode.set(code);
              return true;
            },
            executor,
            Duration.ofSeconds(8));

    var otp = service(zalo, sms);

    try {
      long start = System.nanoTime();
      var sent = send(otp);
      var elapsed = Duration.ofNanos(System.nanoTime() - start);

      assertThat(sent.channel()).isEqualTo("sms");
      assertThat(zaloCode.get()).matches("\\d{6}");
      assertThat(smsCode.get()).isEqualTo(zaloCode.get());
      assertThat(elapsed).isLessThan(Duration.ofSeconds(30));

      assertThat(otp.verify(sent.challengeId(), smsCode.get())).isTrue();

      assertThat(counter("sms.fallback")).isEqualTo(1);

      assertThat(counter("delivery.attempts", "channel", "zalo", "outcome", "failed")).isEqualTo(1);
    } finally {
      blocked.countDown();
    }
  }

  @Test
  void bothProvidersFailWithoutLeavingAUsableChallenge() {
    var zalo = new FakeOtpChannel("zalo", Set.of("phone"));
    var sms = new FakeOtpChannel("sms", Set.of("phone"));

    zalo.setFailing(true);
    sms.setFailing(true);

    var otp = service(zalo, sms);

    assertThatThrownBy(() -> send(otp))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));

    assertThat(mongo.getCollection(MongoOtpStore.CHALLENGES).countDocuments()).isZero();

    assertThat(counter("sms.fallback")).isEqualTo(1);
    assertThat(counter("sms.messages")).isZero();

    assertThat(counter("delivery.attempts", "channel", "sms", "outcome", "failed")).isEqualTo(1);
  }

  @Test
  void hungZaloAndHungSmsFailWithinTheSharedBudget() {
    var blocked = new CountDownLatch(1);
    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> awaitRelease(blocked),
            executor,
            Duration.ofMillis(200));
    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> awaitRelease(blocked),
            executor,
            Duration.ofMillis(200));
    var otp = service(zalo, sms);

    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () ->
              assertThatThrownBy(() -> send(otp))
                  .isInstanceOfSatisfying(
                      ShpException.class,
                      e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable")));

      assertThat(mongo.getCollection(MongoOtpStore.CHALLENGES).countDocuments()).isZero();
      assertThat(counter("delivery.attempts", "channel", "sms", "outcome", "failed")).isEqualTo(1);
    } finally {
      blocked.countDown();
    }
  }

  private static boolean awaitRelease(CountDownLatch latch) {
    try {
      latch.await();
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Test
  void emailOtpDoesNotUsePhoneChannels() {
    var zalo = new FakeOtpChannel("zalo", Set.of("phone"));
    var sms = new FakeOtpChannel("sms", Set.of("phone"));
    var email = new FakeOtpChannel("email", Set.of("email"));

    var otp = service(zalo, sms, email);

    var sent = otp.send("register", "email", EMAIL, "vi", null);

    assertThat(sent.channel()).isEqualTo("email");
    assertThat(email.lastCode(EMAIL)).matches("\\d{6}");
    assertThat(zalo.lastCode(EMAIL)).isNull();
    assertThat(sms.lastCode(EMAIL)).isNull();

    assertThat(otp.verify(sent.challengeId(), email.lastCode(EMAIL))).isTrue();

    assertThat(counter("sms.fallback")).isZero();
    assertThat(counter("requests", "kind", "email")).isEqualTo(1);
  }
}
