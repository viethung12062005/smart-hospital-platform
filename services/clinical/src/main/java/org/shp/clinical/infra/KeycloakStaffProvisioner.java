package org.shp.clinical.infra;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Provisions clinical staff accounts (doctors and nurses), resets TOTP MFA credentials, and syncs
 * enabled state against the Keycloak Admin REST API.
 */
@Component
public class KeycloakStaffProvisioner {
  private static final Logger LOG = LoggerFactory.getLogger(KeycloakStaffProvisioner.class);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String CONFIGURE_TOTP = "CONFIGURE_TOTP";

  private final HttpClient http;
  private final JsonMapper json;
  private final String baseUrl;
  private final String realm;
  private final String adminRealm;
  private final String clientId;
  private final String username;
  private final String password;

  @Autowired
  public KeycloakStaffProvisioner(
      @Value("${shp.keycloak-admin.base-url:}") String baseUrl,
      @Value("${shp.keycloak-admin.realm:shp}") String realm,
      @Value("${shp.keycloak-admin.admin-realm:master}") String adminRealm,
      @Value("${shp.keycloak-admin.client-id:admin-cli}") String clientId,
      @Value("${shp.keycloak-admin.username:admin}") String username,
      @Value("${shp.keycloak-admin.password:}") String password) {
    this(
        HttpClient.newBuilder().connectTimeout(TIMEOUT).build(),
        JsonMapper.builder().build(),
        baseUrl,
        realm,
        adminRealm,
        clientId,
        username,
        password);
  }

  public KeycloakStaffProvisioner(
      HttpClient http,
      JsonMapper json,
      String baseUrl,
      String realm,
      String adminRealm,
      String clientId,
      String username,
      String password) {
    this.http = http;
    this.json = json;
    this.baseUrl = trimTrailingSlash(baseUrl);
    this.realm = stripOrEmpty(realm);
    this.adminRealm = stripOrEmpty(adminRealm);
    this.clientId = stripOrEmpty(clientId);
    this.username = stripOrEmpty(username);
    this.password = password == null ? "" : password;
  }

  public boolean isConfigured() {
    return !baseUrl.isEmpty()
        && !realm.isEmpty()
        && !adminRealm.isEmpty()
        && !clientId.isEmpty()
        && !username.isEmpty()
        && !password.isEmpty();
  }

  /**
   * Creates a staff user in Keycloak, sets a permanent password, assigns realm roles ({@code
   * doctor}/{@code nurse}), and optionally requires TOTP configuration on first login.
   *
   * @return the created Keycloak user UUID ({@code subject})
   */
  public String createStaffUser(
      String staffUsername,
      String email,
      String rawPassword,
      String firstName,
      String lastName,
      List<String> roles,
      boolean requireTotp) {
    requireConfigured();
    String token = obtainAdminToken();

    ObjectNode userPayload = json.createObjectNode();
    userPayload.put("username", staffUsername.strip());
    if (email != null && !email.isBlank()) {
      userPayload.put("email", email.strip());
    }
    if (firstName != null && !firstName.isBlank()) {
      userPayload.put("firstName", firstName.strip());
    }
    if (lastName != null && !lastName.isBlank()) {
      userPayload.put("lastName", lastName.strip());
    }
    userPayload.put("enabled", true);
    userPayload.put("emailVerified", true);
    ArrayNode requiredActions = userPayload.putArray("requiredActions");
    if (requireTotp) {
      requiredActions.add(CONFIGURE_TOTP);
    }

    HttpResponse<String> createRes =
        sendJson("POST", usersRootUrl(), token, json.writeValueAsString(userPayload));
    if (createRes.statusCode() == 409) {
      throw new ShpException(
          "invalid-state-transition",
          "Tên đăng nhập hoặc Email nhân sự đã tồn tại trên hệ thống định danh.");
    }
    if (createRes.statusCode() == 400) {
      throw new ShpException(
          "validation-failed", "Thông tin tài khoản nhân sự không hợp lệ trên hệ thống định danh.");
    }
    if (!is2xx(createRes.statusCode())) {
      throw new ShpException(
          "dependency-unavailable",
          "Không thể khởi tạo tài khoản nhân sự trên hệ thống định danh.");
    }

    String userId = extractCreatedUserId(createRes, staffUsername.strip(), token);

    ObjectNode passwordPayload = json.createObjectNode();
    passwordPayload.put("type", "password");
    passwordPayload.put("value", rawPassword);
    passwordPayload.put("temporary", false);

    HttpResponse<String> pwdRes =
        sendJson(
            "PUT",
            userUrl(userId) + "/reset-password",
            token,
            json.writeValueAsString(passwordPayload));
    if (pwdRes.statusCode() == 400 || pwdRes.statusCode() == 422) {
      deleteUserQuietly(token, userId);
      throw new ShpException(
          "validation-failed", "Mật khẩu không đáp ứng chính sách bảo mật của hệ thống định danh.");
    }
    if (!is2xx(pwdRes.statusCode())) {
      deleteUserQuietly(token, userId);
      throw new ShpException(
          "dependency-unavailable",
          "Không thể thiết lập mật khẩu cho tài khoản nhân sự trên hệ thống định danh.");
    }

    for (String role : roles) {
      HttpResponse<String> roleRes =
          sendJson(
              "GET",
              baseUrl + "/admin/realms/" + encodeSegment(realm) + "/roles/" + encodeSegment(role),
              token,
              null);
      if (!is2xx(roleRes.statusCode())) {
        deleteUserQuietly(token, userId);
        throw new ShpException(
            "dependency-unavailable",
            "Không tìm thấy vai trò " + role + " trên hệ thống định danh.");
      }
      JsonNode roleNode = parseJson(roleRes.body());
      String roleId = roleNode.path("id").asString("");
      String roleName = roleNode.path("name").asString(role);
      if (roleId.isBlank()) {
        deleteUserQuietly(token, userId);
        throw new ShpException(
            "dependency-unavailable",
            "Dữ liệu vai trò " + role + " trên hệ thống định danh không hợp lệ.");
      }
      ArrayNode mappingArray = json.createArrayNode();
      ObjectNode mappingItem = mappingArray.addObject();
      mappingItem.put("id", roleId);
      mappingItem.put("name", roleName);

      HttpResponse<String> mapRes =
          sendJson(
              "POST",
              userUrl(userId) + "/role-mappings/realm",
              token,
              json.writeValueAsString(mappingArray));
      if (!is2xx(mapRes.statusCode())) {
        deleteUserQuietly(token, userId);
        throw new ShpException(
            "dependency-unavailable",
            "Không thể gán vai trò " + role + " cho tài khoản nhân sự trên hệ thống định danh.");
      }
    }

    return userId;
  }

  /**
   * Removes existing OTP credentials for {@code subject} and adds {@code CONFIGURE_TOTP} to the
   * user's {@code requiredActions} so Keycloak prompts for a fresh QR code setup on next login.
   */
  public void resetTotp(String subject) {
    requireConfigured();
    String token = obtainAdminToken();
    String targetUserUrl = userUrl(subject);

    HttpResponse<String> credsRes = sendJson("GET", targetUserUrl + "/credentials", token, null);
    if (credsRes.statusCode() == 404) {
      throw new ShpException("not-found", "Không tìm thấy tài khoản trên hệ thống định danh.");
    }
    if (!is2xx(credsRes.statusCode())) {
      throw new ShpException(
          "dependency-unavailable",
          "Không thể truy vấn thông tin xác thực hai lớp trên hệ thống định danh.");
    }
    JsonNode creds = parseJson(credsRes.body());
    if (creds.isArray()) {
      for (JsonNode cred : creds) {
        if ("otp".equalsIgnoreCase(cred.path("type").asString(""))) {
          String credId = cred.path("id").asString("");
          if (!credId.isBlank()) {
            HttpResponse<String> delRes =
                sendJson(
                    "DELETE", targetUserUrl + "/credentials/" + encodeSegment(credId), token, null);
            if (!is2xx(delRes.statusCode()) && delRes.statusCode() != 404) {
              throw new ShpException(
                  "dependency-unavailable",
                  "Không thể xóa thiết bị xác thực TOTP cũ trên hệ thống định danh.");
            }
          }
        }
      }
    }

    HttpResponse<String> userRes = sendJson("GET", targetUserUrl, token, null);
    if (userRes.statusCode() == 404) {
      throw new ShpException("not-found", "Không tìm thấy tài khoản trên hệ thống định danh.");
    }
    if (!is2xx(userRes.statusCode())) {
      throw new ShpException(
          "dependency-unavailable", "Không thể tải thông tin tài khoản từ hệ thống định danh.");
    }
    JsonNode parsedUser = parseJson(userRes.body());
    if (!(parsedUser instanceof ObjectNode userObj)) {
      throw new ShpException(
          "dependency-unavailable", "Dữ liệu tài khoản từ hệ thống định danh không hợp lệ.");
    }
    mergeRequiredAction(userObj, CONFIGURE_TOTP);

    HttpResponse<String> updateRes =
        sendJson("PUT", targetUserUrl, token, json.writeValueAsString(userObj));
    if (!is2xx(updateRes.statusCode())) {
      throw new ShpException(
          "dependency-unavailable",
          "Không thể bật yêu cầu quét lại mã QR TOTP trên hệ thống định danh.");
    }
  }

  /** Best-effort sync of the account's {@code enabled} state when Keycloak Admin is configured. */
  public void setEnabled(String subject, boolean enabled) {
    if (!isConfigured() || subject == null || subject.isBlank()) {
      return;
    }
    try {
      String token = obtainAdminToken();
      String targetUserUrl = userUrl(subject);
      HttpResponse<String> userRes = sendJson("GET", targetUserUrl, token, null);
      if (!is2xx(userRes.statusCode())) {
        LOG.warn("Keycloak user lookup during setEnabled returned {}", userRes.statusCode());
        return;
      }
      JsonNode parsed = parseJson(userRes.body());
      if (parsed instanceof ObjectNode userObj) {
        userObj.put("enabled", enabled);
        HttpResponse<String> putRes =
            sendJson("PUT", targetUserUrl, token, json.writeValueAsString(userObj));
        if (!is2xx(putRes.statusCode())) {
          LOG.warn("Keycloak user update during setEnabled returned {}", putRes.statusCode());
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("Keycloak setEnabled skipped: {}", e.getClass().getSimpleName());
    }
  }

  /** Best-effort rollback of a newly created Keycloak user when local DB linking fails. */
  public void deleteUserBestEffort(String subject) {
    if (!isConfigured() || subject == null || subject.isBlank()) {
      return;
    }
    try {
      String token = obtainAdminToken();
      deleteUserQuietly(token, subject);
    } catch (RuntimeException e) {
      LOG.warn("Keycloak rollback delete skipped: {}", e.getClass().getSimpleName());
    }
  }

  private void requireConfigured() {
    if (!isConfigured()) {
      throw new ShpException(
          "dependency-unavailable",
          "Hệ thống quản trị định danh (Keycloak Admin) chưa được cấu hình.");
    }
  }

  private String obtainAdminToken() {
    String tokenUrl =
        baseUrl + "/realms/" + encodeSegment(adminRealm) + "/protocol/openid-connect/token";
    String form =
        "grant_type=password"
            + "&client_id="
            + encodeQuery(clientId)
            + "&username="
            + encodeQuery(username)
            + "&password="
            + encodeQuery(password);
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(tokenUrl))
            .timeout(TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build();
    HttpResponse<String> res = execute(req);
    if (!is2xx(res.statusCode())) {
      throw new ShpException(
          "dependency-unavailable", "Không thể xác thực quản trị với hệ thống định danh Keycloak.");
    }
    String accessToken = parseJson(res.body()).path("access_token").asString("");
    if (accessToken.isBlank()) {
      throw new ShpException(
          "dependency-unavailable", "Hệ thống định danh Keycloak không trả về access token.");
    }
    return accessToken;
  }

  private String extractCreatedUserId(
      HttpResponse<String> createRes, String staffUsername, String token) {
    String location = createRes.headers().firstValue("Location").orElse("");
    if (!location.isBlank()) {
      int qIdx = location.indexOf('?');
      String clean = qIdx >= 0 ? location.substring(0, qIdx) : location;
      clean = trimTrailingSlash(clean);
      int slash = clean.lastIndexOf('/');
      if (slash >= 0 && slash + 1 < clean.length()) {
        String candidate = clean.substring(slash + 1);
        if (!candidate.isBlank()) {
          return candidate;
        }
      }
    }
    String queryUrl = usersRootUrl() + "?username=" + encodeQuery(staffUsername) + "&exact=true";
    HttpResponse<String> searchRes = sendJson("GET", queryUrl, token, null);
    if (is2xx(searchRes.statusCode())) {
      JsonNode arr = parseJson(searchRes.body());
      if (arr.isArray()) {
        for (JsonNode item : arr) {
          if (staffUsername.equalsIgnoreCase(item.path("username").asString(""))) {
            String id = item.path("id").asString("");
            if (!id.isBlank()) {
              return id;
            }
          }
        }
        if (!arr.isEmpty()) {
          String id = arr.get(0).path("id").asString("");
          if (!id.isBlank()) {
            return id;
          }
        }
      }
    }
    throw new ShpException(
        "dependency-unavailable", "Không đọc được mã định danh tài khoản vừa tạo từ Keycloak.");
  }

  private void deleteUserQuietly(String token, String userId) {
    try {
      sendJson("DELETE", userUrl(userId), token, null);
    } catch (RuntimeException e) {
      LOG.warn("Failed to clean up partial Keycloak user: {}", e.getClass().getSimpleName());
    }
  }

  private void mergeRequiredAction(ObjectNode userObj, String action) {
    JsonNode existing = userObj.get("requiredActions");
    ArrayNode actions;
    if (existing instanceof ArrayNode arr) {
      actions = arr;
    } else {
      actions = userObj.putArray("requiredActions");
    }
    for (JsonNode item : actions) {
      if (action.equals(item.asString(""))) {
        return;
      }
    }
    actions.add(action);
  }

  private String usersRootUrl() {
    return baseUrl + "/admin/realms/" + encodeSegment(realm) + "/users";
  }

  private String userUrl(String userId) {
    return usersRootUrl() + "/" + encodeSegment(userId);
  }

  private HttpResponse<String> sendJson(String method, String url, String token, String body) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(TIMEOUT)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/json");
    if (body != null) {
      builder
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    } else {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    }
    return execute(builder.build());
  }

  private HttpResponse<String> execute(HttpRequest req) {
    try {
      return http.send(req, HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ShpException(
          "dependency-unavailable", "Kết nối tới hệ thống định danh Keycloak bị gián đoạn.");
    } catch (IOException e) {
      throw new ShpException(
          "dependency-unavailable", "Không thể kết nối tới hệ thống định danh Keycloak.");
    }
  }

  private JsonNode parseJson(String raw) {
    try {
      return raw == null || raw.isBlank() ? json.createObjectNode() : json.readTree(raw);
    } catch (RuntimeException e) {
      throw new ShpException(
          "dependency-unavailable", "Phản hồi từ hệ thống định danh Keycloak không hợp lệ.");
    }
  }

  private static boolean is2xx(int status) {
    return status >= 200 && status < 300;
  }

  private static String encodeQuery(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String encodeSegment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String stripOrEmpty(String s) {
    return s == null ? "" : s.strip();
  }

  private static String trimTrailingSlash(String s) {
    if (s == null) {
      return "";
    }
    String trimmed = s.strip();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }
}
