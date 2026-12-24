package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Unit tests for {@link KeycloakStaffProvisioner} against an embedded local HTTP server. */
class KeycloakStaffProvisionerTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  HttpServer server;
  String baseUrl;
  final Map<String, ObjectNode> usersById = new ConcurrentHashMap<>();
  final Map<String, List<ObjectNode>> credentialsByUser = new ConcurrentHashMap<>();
  final Map<String, List<String>> realmRolesByUser = new ConcurrentHashMap<>();
  final List<String> deletedUserIds = Collections.synchronizedList(new ArrayList<>());
  volatile boolean omitLocationHeader;
  volatile int resetPasswordStatus = 204;

  @BeforeEach
  void startServer() throws IOException {
    usersById.clear();
    credentialsByUser.clear();
    realmRolesByUser.clear();
    deletedUserIds.clear();
    omitLocationHeader = false;
    resetPasswordStatus = 204;

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/idp/realms/master/protocol/openid-connect/token", this::handleToken);
    server.createContext("/idp/admin/realms/shp/roles/", this::handleRoles);
    server.createContext("/idp/admin/realms/shp/users", this::handleUsers);
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/idp/";
  }

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  KeycloakStaffProvisioner provisioner() {
    return new KeycloakStaffProvisioner(
        HttpClient.newHttpClient(), JSON, baseUrl, "shp", "master", "admin-cli", "admin", "secret");
  }

  @Test
  void unconfiguredProvisionerRefusesProvisionAndResetWith503AndSkipsBestEffortCalls() {
    var unconfigured = new KeycloakStaffProvisioner("", "shp", "master", "admin-cli", "admin", "");
    assertThat(unconfigured.isConfigured()).isFalse();

    assertThatThrownBy(() ->
            unconfigured.createStaffUser(
                "dr.chau",
                "chau@example.test",
                "StrongPass#1",
                "Chau",
                "Le",
                List.of("doctor"),
                true))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> {
              assertThat(ex.info().code()).isEqualTo("dependency-unavailable");
              assertThat(ex.info().status()).isEqualTo(503);
            });

    assertThatThrownBy(() -> unconfigured.resetTotp("sub-1"))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> assertThat(ex.info().code()).isEqualTo("dependency-unavailable"));

    assertThatCode(() -> unconfigured.setEnabled("sub-1", false)).doesNotThrowAnyException();
    assertThatCode(() -> unconfigured.deleteUserBestEffort("sub-1")).doesNotThrowAnyException();
  }

  @Test
  void createStaffUserProvisionsUserSetsPasswordAssignsRolesAndRequiresTotp() {
    var p = provisioner();
    assertThat(p.isConfigured()).isTrue();

    String subject =
        p.createStaffUser(
            "dr.chau",
            "chau.le@example.test",
            "StrongPass#2026",
            "Minh Châu",
            "Lê",
            List.of("doctor"),
            true);

    assertThat(subject).isNotBlank();
    ObjectNode stored = usersById.get(subject);
    assertThat(stored).isNotNull();
    assertThat(stored.get("username").asString()).isEqualTo("dr.chau");
    assertThat(stored.get("email").asString()).isEqualTo("chau.le@example.test");
    assertThat(stored.get("firstName").asString()).isEqualTo("Minh Châu");
    assertThat(stored.get("lastName").asString()).isEqualTo("Lê");
    assertThat(stored.get("enabled").asBoolean()).isTrue();
    assertThat(stored.get("emailVerified").asBoolean()).isTrue();
    assertThat(stored.get("requiredActions").get(0).asString()).isEqualTo("CONFIGURE_TOTP");
    assertThat(realmRolesByUser.get(subject)).containsExactly("doctor");
  }

  @Test
  void createStaffUserFallsBackToUsernameLookupWhenLocationHeaderIsMissing() {
    omitLocationHeader = true;
    var p = provisioner();

    String subject =
        p.createStaffUser(
            "nurse.hoa", null, "StrongPass#2026", null, null, List.of("nurse"), false);

    assertThat(subject).isNotBlank();
    ObjectNode stored = usersById.get(subject);
    assertThat(stored.get("username").asString()).isEqualTo("nurse.hoa");
    assertThat(stored.get("requiredActions").isEmpty()).isTrue();
    assertThat(realmRolesByUser.get(subject)).containsExactly("nurse");
  }

  @Test
  void duplicateUsernameOrEmailInKeycloakReturns409VietnameseConflict() {
    var p = provisioner();
    p.createStaffUser(
        "dr.dup", "dup@example.test", "StrongPass#2026", "An", "Nguyen", List.of("doctor"), true);

    assertThatThrownBy(() ->
            p.createStaffUser(
                "dr.dup",
                "other@example.test",
                "StrongPass#2026",
                "An",
                "Nguyen",
                List.of("doctor"),
                true))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> {
              assertThat(ex.info().status()).isEqualTo(409);
              assertThat(ex.detail())
                  .isEqualTo(
                      "Tên đăng nhập hoặc Email nhân sự đã tồn tại trên hệ thống định danh.");
            });
  }

  @Test
  void passwordPolicyRejectionDeletesPartialUserAndSurfacesVietnameseValidationError() {
    resetPasswordStatus = 400;
    var p = provisioner();

    assertThatThrownBy(() ->
            p.createStaffUser(
                "dr.weak",
                "weak@example.test",
                "weakpass123",
                "Binh",
                "Tran",
                List.of("doctor"),
                true))
        .isInstanceOfSatisfying(
            ShpException.class,
            ex -> {
              assertThat(ex.info().code()).isEqualTo("validation-failed");
              assertThat(ex.info().status()).isEqualTo(400);
              assertThat(ex.detail()).contains("Mật khẩu");
            });

    assertThat(usersById).isEmpty();
    assertThat(deletedUserIds).hasSize(1);
  }

  @Test
  void resetTotpDeletesOtpCredentialsAndMergesConfigureTotpAction() {
    var p = provisioner();
    String subject =
        p.createStaffUser(
            "dr.totp",
            "totp@example.test",
            "StrongPass#2026",
            "Chau",
            "Le",
            List.of("doctor"),
            false);

    // Simulate user having configured an OTP device + password credential
    ObjectNode pwdCred = JSON.createObjectNode().put("id", "cred-pwd-1").put("type", "password");
    ObjectNode otpCred = JSON.createObjectNode().put("id", "cred-otp-1").put("type", "otp");
    credentialsByUser.put(subject, new ArrayList<>(List.of(pwdCred, otpCred)));
    ObjectNode userNode = usersById.get(subject);
    userNode.putArray("requiredActions").add("VERIFY_PROFILE");

    p.resetTotp(subject);

    assertThat(credentialsByUser.get(subject))
        .extracting(c -> c.get("id").asString())
        .containsExactly("cred-pwd-1");
    List<String> actions = new ArrayList<>();
    usersById.get(subject).get("requiredActions").forEach(n -> actions.add(n.asString()));
    assertThat(actions).containsExactly("VERIFY_PROFILE", "CONFIGURE_TOTP");

    // Calling resetTotp again is idempotent and does not duplicate CONFIGURE_TOTP
    p.resetTotp(subject);
    List<String> actionsAfterSecond = new ArrayList<>();
    usersById
        .get(subject)
        .get("requiredActions")
        .forEach(n -> actionsAfterSecond.add(n.asString()));
    assertThat(actionsAfterSecond).containsExactly("VERIFY_PROFILE", "CONFIGURE_TOTP");
  }

  @Test
  void setEnabledAndDeleteUserBestEffortUpdateKeycloakAndTolerateMissingSubject() {
    var p = provisioner();
    String subject =
        p.createStaffUser(
            "dr.lock",
            "lock@example.test",
            "StrongPass#2026",
            "Dung",
            "Pham",
            List.of("doctor"),
            true);

    p.setEnabled(subject, false);
    assertThat(usersById.get(subject).get("enabled").asBoolean()).isFalse();

    p.setEnabled(subject, true);
    assertThat(usersById.get(subject).get("enabled").asBoolean()).isTrue();

    // Unknown subject in Keycloak does not throw
    assertThatCode(() -> p.setEnabled("missing-subject", false)).doesNotThrowAnyException();

    p.deleteUserBestEffort(subject);
    assertThat(usersById).doesNotContainKey(subject);
  }

  // ---------------- mock Keycloak HTTP handlers ----------------

  private void handleToken(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    if (!"POST".equals(ex.getRequestMethod())
        || !body.contains("grant_type=password")
        || !body.contains("client_id=admin-cli")) {
      respond(ex, 401, "{\"error\":\"invalid_client\"}");
      return;
    }
    respond(ex, 200, "{\"access_token\":\"kc-admin-token\",\"token_type\":\"Bearer\"}");
  }

  private void handleRoles(HttpExchange ex) throws IOException {
    if (!authorized(ex)) {
      respond(ex, 401, "{}");
      return;
    }
    String path = ex.getRequestURI().getPath();
    String roleName = path.substring(path.lastIndexOf('/') + 1);
    if (!List.of("doctor", "nurse").contains(roleName)) {
      respond(ex, 404, "{}");
      return;
    }
    ObjectNode role = JSON.createObjectNode();
    role.put("id", "role-id-" + roleName);
    role.put("name", roleName);
    respond(ex, 200, JSON.writeValueAsString(role));
  }

  private void handleUsers(HttpExchange ex) throws IOException {
    if (!authorized(ex)) {
      respond(ex, 401, "{}");
      return;
    }
    String method = ex.getRequestMethod();
    String path = ex.getRequestURI().getPath();
    String prefix = "/idp/admin/realms/shp/users";
    String subPath = path.substring(prefix.length());

    if (subPath.isEmpty() || "/".equals(subPath)) {
      if ("POST".equals(method)) {
        ObjectNode user =
            (ObjectNode)
                JSON.readTree(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String uname = user.path("username").asString("");
        String email = user.path("email").asString("");
        boolean conflict =
            usersById.values().stream()
                .anyMatch(u ->
                    uname.equalsIgnoreCase(u.path("username").asString(""))
                        || (!email.isEmpty()
                            && email.equalsIgnoreCase(u.path("email").asString(""))));
        if (conflict) {
          respond(ex, 409, "{\"errorMessage\":\"User exists\"}");
          return;
        }
        String id = UUID.randomUUID().toString();
        user.put("id", id);
        usersById.put(id, user);
        credentialsByUser.put(id, new ArrayList<>());
        realmRolesByUser.put(id, new ArrayList<>());
        if (!omitLocationHeader) {
          ex.getResponseHeaders().add("Location", baseUrl + "admin/realms/shp/users/" + id);
        }
        respond(ex, 201, "");
        return;
      }
      if ("GET".equals(method)) {
        String query = ex.getRequestURI().getQuery();
        ArrayNode arr = JSON.createArrayNode();
        for (ObjectNode u : usersById.values()) {
          if (query == null || query.contains("username=" + u.path("username").asString(""))) {
            arr.add(u);
          }
        }
        respond(ex, 200, JSON.writeValueAsString(arr));
        return;
      }
    }

    String[] parts = subPath.substring(1).split("/");
    String userId = parts[0];
    ObjectNode existing = usersById.get(userId);

    if (parts.length == 1) {
      if (existing == null) {
        respond(ex, 404, "{}");
        return;
      }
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
        usersById.put(userId, updated);
        respond(ex, 204, "");
        return;
      }
      if ("DELETE".equals(method)) {
        usersById.remove(userId);
        deletedUserIds.add(userId);
        respond(ex, 204, "");
        return;
      }
    }

    if (existing == null) {
      respond(ex, 404, "{}");
      return;
    }

    if (parts.length == 2 && "reset-password".equals(parts[1]) && "PUT".equals(method)) {
      ex.getRequestBody().readAllBytes();
      respond(
          ex,
          resetPasswordStatus,
          resetPasswordStatus == 204 ? "" : "{\"error\":\"invalidPasswordMinLengthMessage\"}");
      return;
    }

    if (parts.length == 3
        && "role-mappings".equals(parts[1])
        && "realm".equals(parts[2])
        && "POST".equals(method)) {
      JsonNode arr =
          JSON.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      for (JsonNode r : arr) {
        realmRolesByUser.get(userId).add(r.get("name").asString());
      }
      respond(ex, 204, "");
      return;
    }

    if (parts.length == 2 && "credentials".equals(parts[1]) && "GET".equals(method)) {
      ArrayNode arr = JSON.createArrayNode();
      credentialsByUser.getOrDefault(userId, List.of()).forEach(arr::add);
      respond(ex, 200, JSON.writeValueAsString(arr));
      return;
    }

    if (parts.length == 3 && "credentials".equals(parts[1]) && "DELETE".equals(method)) {
      String credId = parts[2];
      List<ObjectNode> creds = credentialsByUser.getOrDefault(userId, new ArrayList<>());
      boolean removed = creds.removeIf(c -> credId.equals(c.path("id").asString("")));
      respond(ex, removed ? 204 : 404, "");
      return;
    }

    respond(ex, 404, "{}");
  }

  private static boolean authorized(HttpExchange ex) {
    String auth = ex.getRequestHeaders().getFirst("Authorization");
    return "Bearer kc-admin-token".equals(auth);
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
