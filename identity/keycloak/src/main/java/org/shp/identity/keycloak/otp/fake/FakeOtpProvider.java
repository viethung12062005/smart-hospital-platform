package org.shp.identity.keycloak.otp.fake;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.shp.identity.keycloak.otp.OtpChallenge;
import org.shp.identity.keycloak.otp.OtpProvider;
import org.shp.identity.keycloak.otp.OtpRateLimitedException;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpVerification;

/**
 * For development and tests: sends nothing. When a directory is configured, the code of each
 * destination is written there so that a test can read it. A destination that starts with {@code
 * rate-limited} is always over the limit.
 */
final class FakeOtpProvider implements OtpProvider {
  private static final Duration TTL = Duration.ofMinutes(5);
  private static final int MAX_FAILURES = 5;

  private record Pending(String code, Instant expiresAt, int failures) {}

  private final SecureRandom random = new SecureRandom();
  private final Map<String, Pending> pending = new ConcurrentHashMap<>();
  private final String codeDir;
  private final Clock clock;

  FakeOtpProvider(String codeDir, Clock clock) {
    this.codeDir = codeDir;
    this.clock = clock;
  }

  @Override
  public OtpChallenge send(OtpRequest request) {
    if (request.destination().startsWith("rate-limited")) {
      throw new OtpRateLimitedException("fake: over the limit");
    }
    String id = UUID.randomUUID().toString();
    String code = String.format("%06d", random.nextInt(1_000_000));
    Instant expiresAt = clock.instant().plus(TTL);
    pending.put(id, new Pending(code, expiresAt, 0));
    if (codeDir != null) {
      write(request, code);
    }
    return new OtpChallenge(id, expiresAt);
  }

  private void write(OtpRequest request, String code) {
    try {
      Files.createDirectories(Path.of(codeDir));
      Files.writeString(
          Path.of(codeDir, URLEncoder.encode(request.destination(), StandardCharsets.UTF_8)),
          String.join(
              " ", request.purpose().wire(), request.channel().wire(), request.locale(), code));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public OtpVerification verify(String challengeId, String code) {
    Pending p = pending.get(challengeId);
    if (p == null || !clock.instant().isBefore(p.expiresAt())) {
      return OtpVerification.INVALID;
    }
    if (p.failures() >= MAX_FAILURES) {
      return OtpVerification.LOCKED;
    }
    if (p.code().equals(code)) {
      return pending.remove(challengeId, p) ? OtpVerification.VALID : OtpVerification.INVALID;
    }
    int failures = p.failures() + 1;
    pending.put(challengeId, new Pending(p.code(), p.expiresAt(), failures));
    return failures >= MAX_FAILURES ? OtpVerification.LOCKED : OtpVerification.INVALID;
  }
}
