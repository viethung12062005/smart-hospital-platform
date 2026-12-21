package org.shp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.HttpIdentityLinkClient;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorInfo;
import org.shp.web.errors.ShpException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class UnitTest {
  static final class MutableClock extends Clock {
    Instant now = Instant.parse("2026-11-20T08:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void linkIsCachedForSixtySecondsThenRefreshed() {
    var links = new TestApp.FakeLinks();
    links.links.put("s", new IdentityLink("Patient", "p1", false));
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    resolver.resolve("s");
    clock.now = clock.now.plusSeconds(59);
    resolver.resolve("s");
    assertThat(links.calls).isEqualTo(1);
    links.links.put("s", new IdentityLink("Patient", "p1", true)); // admin locks the account
    clock.now = clock.now.plusSeconds(2);
    assertThat(resolver.resolve("s")).hasValueSatisfying(l -> assertThat(l.disabled()).isTrue());
    assertThat(links.calls).isEqualTo(2);
  }

  @Test
  void missingLinkIsCachedOnlyBriefly() {
    var links = new TestApp.FakeLinks();
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    assertThat(resolver.resolve("s")).isEmpty();
    links.links.put("s", new IdentityLink("Patient", "p1", false)); // just registered
    clock.now = clock.now.plusSeconds(6);
    assertThat(resolver.resolve("s")).isPresent();
  }

  @Test
  void requireLinkedAndRefreshBypassStaleMissOrLinkedProfilesImmediately() {
    var links = new TestApp.FakeLinks();
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    assertThat(resolver.resolve("s", true)).isEmpty();
    links.links.put("s", new IdentityLink("Patient", "p1", false)); // registered < 1s later
    assertThat(resolver.resolve("s", true)).hasValue(new IdentityLink("Patient", "p1", false));

    var child = profile("c-new", "booking", null);
    links.links.put("s", new IdentityLink("Patient", "p1", false, List.of(child)));
    assertThat(resolver.resolve("s").orElseThrow().linkedProfiles()).isEmpty(); // still cached
    assertThat(resolver.refresh("s").orElseThrow().linkedProfiles()).containsExactly(child);
  }

  /**
   * Identity service that answers from a map, or fails like a clinical outage when {@code down}.
   */
  static final class FlakyLinks implements org.shp.web.auth.IdentityLinkClient {
    final Map<String, IdentityLink> links = new java.util.HashMap<>();
    int calls;
    boolean down;

    @Override
    public java.util.Optional<IdentityLink> find(String subject) {
      calls++;
      if (down) {
        throw new IllegalStateException("identity service returned 503");
      }
      return java.util.Optional.ofNullable(links.get(subject));
    }
  }

  @Test
  void clinicalOutageServesTheCachedLinkUntilStaleMax() {
    var links = new FlakyLinks();
    links.links.put("s", new IdentityLink("Patient", "p1", false));
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    resolver.resolve("s");
    links.down = true;
    clock.now = clock.now.plusSeconds(61); // entry expired, clinical down
    assertThat(resolver.resolve("s")).hasValue(new IdentityLink("Patient", "p1", false));
    assertThat(links.calls).isEqualTo(2); // it did try clinical first
    clock.now = clock.now.plus(IdentityResolver.STALE_MAX); // too old to trust any more
    assertThatThrownBy(() -> resolver.resolve("s"))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> {
              assertThat(e.info().code()).isEqualTo("dependency-unavailable");
              assertThat(e.info().status()).isEqualTo(503);
            });
  }

  @Test
  void clinicalOutageWithoutCachedLinkIs503NotInternalError() {
    var links = new FlakyLinks();
    links.down = true;
    var resolver = new IdentityResolver(links, new MutableClock());
    assertThatThrownBy(() -> resolver.resolve("never-seen"))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().status()).isEqualTo(503));
  }

  @Test
  void cachedNotLinkedIsNeverServedDuringAnOutage() {
    var links = new FlakyLinks();
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    assertThat(resolver.resolve("s")).isEmpty(); // "not linked" cached for 5 seconds
    links.down = true;
    clock.now = clock.now.plusSeconds(6);
    assertThatThrownBy(() -> resolver.resolve("s")).isInstanceOf(ShpException.class);
  }

  @Test
  void recoveredClinicalRefreshesTheLinkAgain() {
    var links = new FlakyLinks();
    links.links.put("s", new IdentityLink("Patient", "p1", false));
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    resolver.resolve("s");
    links.down = true;
    clock.now = clock.now.plusSeconds(61);
    resolver.resolve("s"); // stale answer during the outage
    links.down = false;
    links.links.put("s", new IdentityLink("Patient", "p1", true)); // locked meanwhile
    assertThat(resolver.resolve("s")).hasValueSatisfying(l -> assertThat(l.disabled()).isTrue());
  }

  /**
   * One fake server per scenario (MockRestServiceServer does not allow adding expectations after a
   * call).
   */
  private static HttpIdentityLinkClient clientReturning(
      String path, HttpStatus status, String body) {
    var builder = RestClient.builder().baseUrl("http://clinical");
    var server = MockRestServiceServer.bindTo(builder).build();
    var response =
        body == null
            ? withStatus(status)
            : withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body);
    server.expect(requestTo("http://clinical/internal/v1/identity/" + path)).andRespond(response);
    return new HttpIdentityLinkClient(builder.build());
  }

  @Test
  void httpClientMapsResponses() {
    assertThat(
            clientReturning(
                    "kc%7Cuser",
                    HttpStatus.OK,
                    "{\"fhirUser\":\"Practitioner/abc\",\"roles\":[\"doctor\"],\"disabled\":false}")
                .find("kc|user"))
        .hasValue(new IdentityLink("Practitioner", "abc", false));
    assertThat(clientReturning("x", HttpStatus.NOT_FOUND, null).find("x")).isEmpty();
    assertThatThrownBy(() ->
            clientReturning("x", HttpStatus.OK, "{\"fhirUser\":\"Device/1\",\"disabled\":false}")
                .find("x"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> clientReturning("x", HttpStatus.SERVICE_UNAVAILABLE, null).find("x"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void mfaCanBeDisabledForTheLocalRealm() {
    var jwt =
        Jwt.withTokenValue("t")
            .header("alg", "none")
            .issuer(TestApp.ISSUER)
            .audience(List.of("shp-api"))
            .subject("doc")
            .claim("roles", List.of("doctor"))
            .issuedAt(Instant.now().minusSeconds(10))
            .expiresAt(Instant.now().plusSeconds(600))
            .build();
    var strict =
        ShpJwt.validator(
            new ShpAuthProperties(TestApp.ISSUER, "shp-api", true, Duration.ofSeconds(30), ""),
            Clock.systemUTC());
    var local =
        ShpJwt.validator(
            new ShpAuthProperties(TestApp.ISSUER, "shp-api", false, Duration.ofSeconds(30), ""),
            Clock.systemUTC());
    assertThat(strict.validate(jwt).hasErrors()).isTrue();
    assertThat(local.validate(jwt).hasErrors()).isFalse();
  }

  @Test
  void unknownCodeCannotBeThrown() {
    assertThatThrownBy(() -> new ShpException("made-up-code"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void catalogMatchesTheErrorTableInTheDesignDocument() throws Exception {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null
        && !Files.exists(
            dir.resolve("docs/03-architecture/detailed-design/07-api-conventions.md"))) {
      dir = dir.getParent();
    }
    assertThat(dir).isNotNull();
    String text =
        Files.readString(dir.resolve("docs/03-architecture/detailed-design/07-api-conventions.md"));
    String section = text.substring(text.indexOf("## 5. Errors"), text.indexOf("## 6."));
    List<Map.Entry<String, Integer>> documented = new ArrayList<>();
    var row = Pattern.compile("(?m)^\\| (\\d{3}) \\|[^|]*\\|(.*)\\|\\s*$").matcher(section);
    while (row.find()) {
      var code = Pattern.compile("`([a-z-]+)`").matcher(row.group(2));
      while (code.find()) {
        documented.add(Map.entry(code.group(1), Integer.parseInt(row.group(1))));
      }
    }
    assertThat(documented).isNotEmpty();
    documented.forEach(d ->
        assertThat(ErrorCatalog.get(d.getKey()).status()).as(d.getKey()).isEqualTo(d.getValue()));
    assertThat(
            ErrorCatalog.all().stream()
                .map(ErrorInfo::code)
                .filter(c -> !c.equals("internal-error"))
                .sorted())
        .containsExactlyElementsOf(documented.stream().map(Map.Entry::getKey).sorted().toList());
  }

  private static final Instant T0 = Instant.parse("2026-11-20T08:00:00Z");

  private static LinkedProfile profile(String id, String scope, Instant expiresAt) {
    return new LinkedProfile(id, "guardian", scope, expiresAt);
  }

  @Test
  void linkedProfilesAreCachedForSixtySecondsAndAnExpiredOneIsDropped() {
    var links = new TestApp.FakeLinks();
    var expiring = profile("c1", "booking", T0.plusSeconds(30));
    var open = profile("c2", "full", null);
    links.links.put("s", new IdentityLink("Patient", "p1", false, List.of(expiring, open)));
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);

    assertThat(resolver.resolve("s").orElseThrow().linkedProfiles())
        .containsExactly(expiring, open);
    clock.now = T0.plusSeconds(29);
    assertThat(resolver.resolve("s").orElseThrow().linkedProfiles())
        .containsExactly(expiring, open);
    assertThat(links.calls).isEqualTo(1); // held from the cache, no second lookup

    clock.now = T0.plusSeconds(31); // still inside the 60 seconds, but c1 has expired
    assertThat(resolver.resolve("s").orElseThrow().linkedProfiles()).containsExactly(open);
    assertThat(links.calls).isEqualTo(1);

    links.links.put("s", new IdentityLink("Patient", "p1", false, List.of())); // link revoked
    clock.now = T0.plusSeconds(61);
    assertThat(resolver.resolve("s").orElseThrow().linkedProfiles()).isEmpty();
    assertThat(links.calls).isEqualTo(2);
  }

  @Test
  void staleIdentityDuringOutageDoesNotExtendDelegatedAccess() {
    var links = new FlakyLinks();
    var delegated = profile("c1", "booking", null);
    var identity = new IdentityLink("Patient", "p1", false, List.of(delegated));
    links.links.put("s", identity);
    var clock = new MutableClock();
    var resolver = new IdentityResolver(links, clock);
    assertThat(resolver.resolve("s")).hasValue(identity);

    // A revocation cannot be observed while clinical is down.
    links.links.put("s", new IdentityLink("Patient", "p1", false));
    links.down = true;
    clock.now = T0.plusSeconds(59);
    assertThat(resolver.resolve("s")).hasValue(identity);
    clock.now = T0.plusSeconds(60);
    assertThat(resolver.resolve("s")).hasValue(new IdentityLink("Patient", "p1", false));
    clock.now = T0.plusSeconds(180);
    assertThat(resolver.resolve("s")).hasValue(new IdentityLink("Patient", "p1", false));

    links.down = false;
    assertThat(resolver.resolve("s")).hasValue(new IdentityLink("Patient", "p1", false));
  }

  @Test
  void httpClientParsesLinkedProfilesAndDropsExpiredOrInvalidOnes() {
    var body =
        "{\"fhirUser\":\"Patient/p1\",\"roles\":[\"patient\"],\"disabled\":false,"
            + "\"linkedProfiles\":["
            + "{\"patientId\":\"c1\",\"relationship\":\"guardian\",\"scope\":\"full\",\"expiresAt\":null},"
            + "{\"patientId\":\"c2\",\"relationship\":\"proxy\",\"scope\":\"booking\","
            + "\"expiresAt\":\"2026-11-21T08:00:00Z\"},"
            + "{\"patientId\":\"c3\",\"relationship\":\"proxy\",\"scope\":\"records\","
            + "\"expiresAt\":\"2026-11-20T07:59:59Z\"},"
            + "{\"patientId\":\"c4\",\"relationship\":\"owner\",\"scope\":\"full\",\"expiresAt\":null},"
            + "{\"patientId\":\"c5\",\"relationship\":\"proxy\",\"scope\":\"all\",\"expiresAt\":null},"
            + "{\"patientId\":\"c6\",\"relationship\":\"proxy\",\"scope\":\"full\",\"expiresAt\":\"soon\"},"
            + "{\"relationship\":\"proxy\",\"scope\":\"full\",\"expiresAt\":null}]}";
    var builder = RestClient.builder().baseUrl("http://clinical");
    MockRestServiceServer.bindTo(builder)
        .build()
        .expect(requestTo("http://clinical/internal/v1/identity/s"))
        .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(body));
    var client = new HttpIdentityLinkClient(builder.build(), new MutableClock());

    assertThat(client.find("s").orElseThrow().linkedProfiles())
        .containsExactly(
            new LinkedProfile("c1", "guardian", "full", null),
            new LinkedProfile("c2", "proxy", "booking", Instant.parse("2026-11-21T08:00:00Z")));
  }

  @Test
  void httpClientToleratesAResponseWithoutLinkedProfiles() {
    assertThat(
            clientReturning(
                    "s",
                    HttpStatus.OK,
                    "{\"fhirUser\":\"Patient/p1\",\"roles\":[],\"disabled\":false}")
                .find("s")
                .orElseThrow()
                .linkedProfiles())
        .isEmpty();
  }
}
