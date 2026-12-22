package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.authz.Principal;
import org.shp.clinical.app.IdentityAccountService;
import org.shp.clinical.app.IdentityAccounts;
import org.shp.clinical.app.ProfileDirectory;
import org.shp.clinical.app.RoleMismatchException;
import org.shp.clinical.domain.IdentityAccount;
import org.shp.clinical.infra.KeycloakStaffProvisioner;
import org.shp.security.ShpAuthProperties;
import org.shp.web.errors.ShpException;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tests {@link AdminUserController} staff provisioning and TOTP QR reset flows end-to-end against
 * an embedded local HTTP Keycloak mock server.
 */
class AdminUserProvisioningTest {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String DOCTOR_ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e11";
  static final String NURSE_ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e12";
  static final String PATIENT_ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e13";

  static final class MemoryAccounts implements IdentityAccounts {
    final Map<String, IdentityAccount> bySub = new LinkedHashMap<>();
    boolean forceInsertConflict;

    @Override
    public Optional<IdentityAccount> find(String subject) {
      return Optional.ofNullable(bySub.get(subject));
    }

    @Override
    public boolean existsByFhirUser(String fhirUser) {
      return bySub.values().stream().anyMatch(a -> fhirUser.equals(a.fhirUser()));
    }

    @Override
    public List<IdentityAccount> page(String afterSubject, int limit) {
      return bySub.values().stream().limit(limit).toList();
    }

    @Override
    public boolean insert(IdentityAccount account, String issuer, String createdBy) {
      if (forceInsertConflict
          || bySub.containsKey(account.subject())
          || existsByFhirUser(account.fhirUser())) {
        return false;
      }
      bySub.put(account.subject(), account);
      return true;
    }

    @Override
    public Optional<IdentityAccount> setDisabled(
        String subject, boolean disabled, long expectedVersion, Instant at, String updatedBy) {
      IdentityAccount cur = bySub.get(subject);
      if (cur == null || cur.version() != expectedVersion) {
        return Optional.empty();
      }
      IdentityAccount next =
          new IdentityAccount(
              subject,
              cur.fhirUser(),
              cur.roles(),
              disabled,
              expectedVersion + 1,
              cur.createdAt(),
              at);
      bySub.put(subject, next);
      return Optional.of(next);
    }
  }

  static final class MemoryProfiles implements ProfileDirectory {
    @Override
    public boolean patientExists(String patientId) {
      return PATIENT_ID.equals(patientId);
    }

    @Override
    public boolean practitionerExists(String practitionerId) {
      return DOCTOR_ID.equals(practitionerId) || NURSE_ID.equals(practitionerId);
    }

    @Override
    public Set<String> activeRoleCodes(String practitionerId) {
      if (DOCTOR_ID.equals(practitionerId)) {
        return Set.of("doctor");
      }
      if (NURSE_ID.equals(practitionerId)) {
        return Set.of("nurse");
      }
      return Set.of();
    }
  }

  HttpServer server;
  String baseUrl;
  final Map<String, ObjectNode> kcUsers = new ConcurrentHashMap<>();
  final Map<String, List<ObjectNode>> kcCreds = new ConcurrentHashMap<>();
  final Map<String, List<String>> kcRoles = new ConcurrentHashMap<>();

  MemoryAccounts accounts;
  IdentityAccountService service;
  KeycloakStaffProvisioner provisioner;
  AdminUserController controller;

  @BeforeEach
  void setUp() throws IOException {
    kcUsers.clear();
    kcCreds.clear();
    kcRoles.clear();

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/idp/realms/master/protocol/openid-connect/token", this::handleToken);
    server.createContext("/idp/admin/realms/shp/roles/", this::handleRoles);
    server.createContext("/idp/admin/realms/shp/users", this::handleUsers);
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/idp";

    accounts = new MemoryAccounts();
    Clock clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC);
    ShpAuthProperties authProps =
        new ShpAuthProperties("https://idp.test/realms/shp", "shp-api", null, null, null);
    service = new IdentityAccountService(accounts, new MemoryProfiles(), authProps, clock);
    provisioner =
        new KeycloakStaffProvisioner(
            HttpClient.newHttpClient(),
            JSON,
            baseUrl,
            "shp",
            "master",
            "admin-cli",
            "admin",
            "secret");
    controller = new AdminUserController(service, provisioner);
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private static MockHttpServletRequest adminRequest(Long expectedVersion) {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setAttribute(
        "shp.principal", new Principal("admin-sub", Set.of("admin"), "prac-admin", List.of()));
    if (expectedVersion != null) {
      req.setAttribute("shp.precondition.version", expectedVersion);
    }
    return req;
  }

  @Test
  void provisionsNewDoctorAccountInKeycloakAndLinksToPractitioner() {
    var req =
        new AdminUserController.LinkRequest(
            null,
            "Practitioner/" + DOCTOR_ID,
            List.of("doctor"),
            "dr.minhchau",
            "chau.le@hospital.test",
            "StrongPass#2026",
            "Minh Châu",
            "Lê",
            null);

    AdminUserController.AccountView view = controller.link(req, adminRequest(null));

    assertThat(view.subject()).isNotBlank();
    assertThat(view.fhirUser()).isEqualTo("Practitioner/" + DOCTOR_ID);
    assertThat(view.roles()).containsExactly("doctor");
    assertThat(view.username()).isEqualTo("dr.minhchau");
    assertThat(view.totpRequired()).isTrue();
    assertThat(view.disabled()).isFalse();
    assertThat(accounts.find(view.subject())).isPresent();
    assertThat(kcUsers).containsKey(view.subject());
    assertThat(kcRoles.get(view.subject())).containsExactly("doctor");
  }

  @Test
  void rollsBackCreatedKeycloakUserIfLocalDatabaseInsertConflicts() {
    accounts.forceInsertConflict = true;
    var req =
        new AdminUserController.LinkRequest(
            null,
            "Practitioner/" + NURSE_ID,
            List.of("nurse"),
            "nurse.rollback",
            "nurse@hospital.test",
            "StrongPass#2026",
            "Hoa",
            "Tran",
            true);

    assertThatThrownBy(() -> controller.link(req, adminRequest(null)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().status()).isEqualTo(409));

    assertThat(kcUsers).isEmpty();
  }

  @Test
  void validatesUsernamePasswordEmailAndRoleBeforeCallingKeycloak() {
    // Bad username
    assertThatThrownBy(() ->
            controller.link(
                new AdminUserController.LinkRequest(
                    null,
                    "Practitioner/" + DOCTOR_ID,
                    List.of("doctor"),
                    "ab",
                    null,
                    "StrongPass#2026",
                    null,
                    null,
                    true),
                adminRequest(null)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().code()).isEqualTo("validation-failed"));

    // Short password (< 8 chars)
    assertThatThrownBy(() ->
            controller.link(
                new AdminUserController.LinkRequest(
                    null,
                    "Practitioner/" + DOCTOR_ID,
                    List.of("doctor"),
                    "dr.short",
                    null,
                    "1234567",
                    null,
                    null,
                    true),
                adminRequest(null)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().code()).isEqualTo("validation-failed"));

    // Bad email
    assertThatThrownBy(() ->
            controller.link(
                new AdminUserController.LinkRequest(
                    null,
                    "Practitioner/" + DOCTOR_ID,
                    List.of("doctor"),
                    "dr.bademail",
                    "not-an-email",
                    "StrongPass#2026",
                    null,
                    null,
                    true),
                adminRequest(null)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().code()).isEqualTo("validation-failed"));

    // Role mismatch (doctor Practitioner requested as nurse)
    assertThatThrownBy(() ->
            controller.link(
                new AdminUserController.LinkRequest(
                    null,
                    "Practitioner/" + DOCTOR_ID,
                    List.of("nurse"),
                    "dr.mismatch",
                    null,
                    "StrongPass#2026",
                    null,
                    null,
                    true),
                adminRequest(null)))
        .isInstanceOf(RoleMismatchException.class);

    // Patient profile rejected for staff provisioning
    assertThatThrownBy(() ->
            controller.link(
                new AdminUserController.LinkRequest(
                    null,
                    "Patient/" + PATIENT_ID,
                    List.of("patient"),
                    "pat.staff",
                    null,
                    "StrongPass#2026",
                    null,
                    null,
                    true),
                adminRequest(null)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().code()).isEqualTo("validation-failed"));

    assertThat(kcUsers).isEmpty();
  }

  @Test
  void resetTotpOnlyChecksPreconditionVersionResetsOtpInKeycloakAndReturnsTotpRequired() {
    var created =
        controller.link(
            new AdminUserController.LinkRequest(
                null,
                "Practitioner/" + DOCTOR_ID,
                List.of("doctor"),
                "dr.qrreset",
                "qr@hospital.test",
                "StrongPass#2026",
                "Chau",
                "Le",
                false),
            adminRequest(null));
    String subject = created.subject();
    kcCreds.put(
        subject,
        new ArrayList<>(List.of(JSON.createObjectNode().put("id", "otp-1").put("type", "otp"))));

    // Stale version -> 412
    assertThatThrownBy(() ->
            controller.lock(
                subject, new AdminUserController.LockRequest(null, true), adminRequest(99L)))
        .isInstanceOfSatisfying(
            ShpException.class, ex -> assertThat(ex.info().status()).isEqualTo(412));

    // Correct version -> resets TOTP and returns totpRequired = true
    var afterReset =
        controller.lock(subject, new AdminUserController.LockRequest(null, true), adminRequest(1L));
    assertThat(afterReset.totpRequired()).isTrue();
    assertThat(afterReset.disabled()).isFalse();
    assertThat(kcCreds.get(subject)).isEmpty();
    assertThat(kcUsers.get(subject).get("requiredActions").get(0).asString())
        .isEqualTo("CONFIGURE_TOTP");
  }

  @Test
  void lockAndUnlockSyncEnabledFlagToKeycloakAndSupportCombinedResetTotp() {
    var created =
        controller.link(
            new AdminUserController.LinkRequest(
                null,
                "Practitioner/" + NURSE_ID,
                List.of("nurse"),
                "nurse.sync",
                "sync@hospital.test",
                "StrongPass#2026",
                "Lan",
                "Pham",
                false),
            adminRequest(null));
    String subject = created.subject();

    var locked =
        controller.lock(subject, new AdminUserController.LockRequest(true, null), adminRequest(1L));
    assertThat(locked.disabled()).isTrue();
    assertThat(locked.version()).isEqualTo(2L);
    assertThat(kcUsers.get(subject).get("enabled").asBoolean()).isFalse();

    var unlockedWithTotp =
        controller.lock(
            subject, new AdminUserController.LockRequest(false, true), adminRequest(2L));
    assertThat(unlockedWithTotp.disabled()).isFalse();
    assertThat(unlockedWithTotp.totpRequired()).isTrue();
    assertThat(kcUsers.get(subject).get("enabled").asBoolean()).isTrue();
    assertThat(kcUsers.get(subject).get("requiredActions").get(0).asString())
        .isEqualTo("CONFIGURE_TOTP");
  }

  // ---------------- mock Keycloak HTTP handlers ----------------

  private void handleToken(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    respond(ex, 200, "{\"access_token\":\"kc-admin-token\"}");
  }

  private void handleRoles(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath();
    String roleName = path.substring(path.lastIndexOf('/') + 1);
    ObjectNode role = JSON.createObjectNode().put("id", "role-" + roleName).put("name", roleName);
    respond(ex, 200, JSON.writeValueAsString(role));
  }

  private void handleUsers(HttpExchange ex) throws IOException {
    String method = ex.getRequestMethod();
    String subPath = ex.getRequestURI().getPath().substring("/idp/admin/realms/shp/users".length());
    if (subPath.isEmpty() || "/".equals(subPath)) {
      if ("POST".equals(method)) {
        ObjectNode u =
            (ObjectNode)
                JSON.readTree(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String id = UUID.randomUUID().toString();
        u.put("id", id);
        kcUsers.put(id, u);
        kcCreds.put(id, new ArrayList<>());
        kcRoles.put(id, new ArrayList<>());
        ex.getResponseHeaders().add("Location", baseUrl + "/admin/realms/shp/users/" + id);
        respond(ex, 201, "");
        return;
      }
    }
    String[] parts = subPath.substring(1).split("/");
    String userId = parts[0];
    ObjectNode existing = kcUsers.get(userId);
    if (existing == null) {
      respond(ex, 404, "{}");
      return;
    }
    if (parts.length == 1) {
      if ("GET".equals(method)) {
        respond(ex, 200, JSON.writeValueAsString(existing));
        return;
      }
      if ("PUT".equals(method)) {
        ObjectNode updated =
            (ObjectNode)
                JSON.readTree(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        updated.put("id", userId);
        kcUsers.put(userId, updated);
        respond(ex, 204, "");
        return;
      }
      if ("DELETE".equals(method)) {
        kcUsers.remove(userId);
        respond(ex, 204, "");
        return;
      }
    }
    if (parts.length == 2 && "reset-password".equals(parts[1]) && "PUT".equals(method)) {
      ex.getRequestBody().readAllBytes();
      respond(ex, 204, "");
      return;
    }
    if (parts.length == 3 && "role-mappings".equals(parts[1]) && "POST".equals(method)) {
      JsonNode arr =
          JSON.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      for (JsonNode r : arr) {
        kcRoles.get(userId).add(r.get("name").asString());
      }
      respond(ex, 204, "");
      return;
    }
    if (parts.length == 2 && "credentials".equals(parts[1]) && "GET".equals(method)) {
      ArrayNode arr = JSON.createArrayNode();
      kcCreds.getOrDefault(userId, List.of()).forEach(arr::add);
      respond(ex, 200, JSON.writeValueAsString(arr));
      return;
    }
    if (parts.length == 3 && "credentials".equals(parts[1]) && "DELETE".equals(method)) {
      kcCreds
          .getOrDefault(userId, new ArrayList<>())
          .removeIf(c -> parts[2].equals(c.path("id").asString("")));
      respond(ex, 204, "");
      return;
    }
    respond(ex, 404, "{}");
  }

  private static void respond(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      ex.getResponseBody().write(bytes);
    }
    ex.close();
  }
}
