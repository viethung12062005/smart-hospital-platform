package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.OtpChannel.OtpDeliveryException;
import org.shp.notification.infra.FakeOtpChannel;
import org.shp.notification.infra.MongoOtpStore;
import org.shp.notification.infra.SmsOtpChannel;
import org.shp.notification.infra.ZaloOtpChannel;
import org.shp.web.errors.ShpException;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** NTF-18: OTP delivery and verification must never expose codes in application logs. */
@Testcontainers
class OtpSecurityLoggingIntegrationTest {

  private static final String PHONE = "+84900000001";
  private static final String IP = "203.0.113.7";
  private static final String LOG_PROBE = "otp-security-log-capture-probe";

  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static MongoClient client;
  private static MongoTemplate mongo;

  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final OtpDeliveryMetrics metrics = new OtpDeliveryMetrics(registry, 0, 0);

  private Logger notificationLogger;
  private Level previousLevel;
  private ListAppender<ILoggingEvent> logs;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
    mongo = new MongoTemplate(client, "otp-security-logging-test");
  }

  @AfterAll
  static void closeClient() {
    client.close();
  }

  @BeforeEach
  void reset() {
    mongo.dropCollection(MongoOtpStore.CHALLENGES);
    mongo.dropCollection(MongoOtpStore.SEND_LOG);

    notificationLogger = (Logger) LoggerFactory.getLogger("org.shp.notification");

    previousLevel = notificationLogger.getLevel();
    notificationLogger.setLevel(Level.TRACE);

    logs = new ListAppender<>();
    logs.start();
    notificationLogger.addAppender(logs);

    // Positive control: prove that the appender actually captures log events.
    LoggerFactory.getLogger(OtpService.class).trace(LOG_PROBE);

    assertThat(logs.list).anyMatch(event -> LOG_PROBE.equals(event.getFormattedMessage()));

    logs.list.clear();
  }

  @AfterEach
  void closeResources() throws InterruptedException {
    try {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      notificationLogger.detachAppender(logs);
      notificationLogger.setLevel(previousLevel);
      logs.stop();
      registry.close();
    }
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
    return otp.send("register", "phone", PHONE, "vi", IP);
  }

  private static String wrongCode(String code) {
    return "000000".equals(code) ? "000001" : "000000";
  }

  private void assertNoSensitiveLogs(String... codes) {
    for (String code : codes) {
      assertThat(code).matches("\\d{6}");
    }

    for (ILoggingEvent event : logs.list) {
      StringBuilder content = new StringBuilder(event.getFormattedMessage());

      if (event.getThrowableProxy() != null) {
        content.append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
      }

      if (event.getArgumentArray() != null) {
        for (Object argument : event.getArgumentArray()) {
          content.append(String.valueOf(argument));
        }
      }

      event.getMDCPropertyMap().forEach((key, value) -> content.append(key).append(value));

      String captured = content.toString();

      assertThat(captured.contains(PHONE))
          .as("Application logs must not expose the destination")
          .isFalse();

      assertThat(captured.contains(IP))
          .as("Application logs must not expose the client IP")
          .isFalse();

      for (String code : codes) {
        assertThat(captured.contains(code))
            .as("Application logs must not expose an OTP code")
            .isFalse();
      }
    }
  }

  @Test
  void successfulOtpDeliveryDoesNotLogTheCode() {
    var channel = new FakeOtpChannel("zalo", Set.of("phone"));
    var otp = service(channel);

    var sent = send(otp);

    String code = channel.lastCode(PHONE);

    assertThat(sent.channel()).isEqualTo("zalo");
    assertThat(code).matches("\\d{6}");

    assertNoSensitiveLogs(code);
  }

  @Test
  void otpVerificationDoesNotLogTheCode() {
    var channel = new FakeOtpChannel("zalo", Set.of("phone"));
    var otp = service(channel);

    var sent = send(otp);
    String code = channel.lastCode(PHONE);

    assertThat(otp.verify(sent.challengeId(), code)).isTrue();

    assertThatThrownBy(() -> otp.verify(sent.challengeId(), code))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("otp-invalid"));

    assertNoSensitiveLogs(code);
  }

  @Test
  void incorrectOtpVerificationDoesNotLogTheCode() {
    var channel = new FakeOtpChannel("zalo", Set.of("phone"));
    var otp = service(channel);

    var sent = send(otp);
    String code = channel.lastCode(PHONE);
    String wrong = wrongCode(code);

    for (int i = 0; i < OtpService.MAX_ATTEMPTS - 1; i++) {
      assertThatThrownBy(() -> otp.verify(sent.challengeId(), wrong))
          .isInstanceOfSatisfying(
              ShpException.class, e -> assertThat(e.info().code()).isEqualTo("otp-invalid"));
    }

    assertThatThrownBy(() -> otp.verify(sent.challengeId(), wrong))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("otp-locked"));

    assertThatThrownBy(() -> otp.verify(sent.challengeId(), code))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("otp-locked"));

    assertNoSensitiveLogs(code, wrong);
  }

  @Test
  void smsFallbackDoesNotLogTheCode() {
    var zaloCode = new AtomicReference<String>();
    var smsCode = new AtomicReference<String>();

    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              zaloCode.set(code);
              return false;
            },
            executor,
            Duration.ofSeconds(5));

    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              smsCode.set(code);
              return true;
            },
            executor,
            Duration.ofSeconds(5));

    var otp = service(zalo, sms);
    var sent = send(otp);

    assertThat(sent.channel()).isEqualTo("sms");
    assertThat(zaloCode.get()).matches("\\d{6}");
    assertThat(smsCode.get()).isEqualTo(zaloCode.get());
    assertThat(otp.verify(sent.challengeId(), smsCode.get())).isTrue();

    assertNoSensitiveLogs(zaloCode.get(), smsCode.get());
  }

  @Test
  void providerExceptionDoesNotLeakOtpIntoLogs() {
    var zaloCode = new AtomicReference<String>();
    var smsCode = new AtomicReference<String>();

    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              zaloCode.set(code);

              throw new IllegalStateException(
                  "Synthetic provider failure: " + destination + ":" + code);
            },
            executor,
            Duration.ofSeconds(5));

    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              smsCode.set(code);
              return true;
            },
            executor,
            Duration.ofSeconds(5));

    var otp = service(zalo, sms);
    var sent = send(otp);

    assertThat(sent.channel()).isEqualTo("sms");
    assertThat(zaloCode.get()).matches("\\d{6}");
    assertThat(smsCode.get()).isEqualTo(zaloCode.get());
    assertThat(otp.verify(sent.challengeId(), smsCode.get())).isTrue();

    assertNoSensitiveLogs(zaloCode.get(), smsCode.get());
  }

  @Test
  void failedOtpDeliveryDoesNotLogTheCode() {
    var zaloCode = new AtomicReference<String>();
    var smsCode = new AtomicReference<String>();

    var zalo =
        new ZaloOtpChannel(
            (destination, code, purpose, locale) -> {
              zaloCode.set(code);

              throw new OtpDeliveryException("Synthetic Zalo failure: " + destination + ":" + code);
            },
            executor,
            Duration.ofSeconds(5));

    var sms =
        new SmsOtpChannel(
            (destination, code, purpose, locale) -> {
              smsCode.set(code);

              throw new OtpDeliveryException("Synthetic SMS failure: " + destination + ":" + code);
            },
            executor,
            Duration.ofSeconds(5));

    var otp = service(zalo, sms);

    assertThatThrownBy(() -> send(otp))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));

    assertThat(zaloCode.get()).matches("\\d{6}");
    assertThat(smsCode.get()).isEqualTo(zaloCode.get());

    assertThat(mongo.getCollection(MongoOtpStore.CHALLENGES).countDocuments()).isZero();

    assertNoSensitiveLogs(zaloCode.get(), smsCode.get());
  }
}
