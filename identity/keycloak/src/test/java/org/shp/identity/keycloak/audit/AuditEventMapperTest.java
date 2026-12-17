package org.shp.identity.keycloak.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.util.JsonSerialization;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;

class AuditEventMapperTest {
  private static final String USER = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private final AuditEventMapper mapper = new AuditEventMapper();

  private static Event event(EventType type, String userId) {
    Event e = new Event();
    e.setType(type);
    e.setTime(1_767_225_600_000L);
    e.setUserId(userId);
    e.setIpAddress("10.1.2.3");
    e.setError("invalid_user_credentials");
    e.setDetails(
        Map.of("username", "+84901234567", "code", "123456", "password", "hunter2-secret"));
    return e;
  }

  private static String validated(Map<String, Object> record) throws Exception {
    String json = JsonSerialization.writeValueAsString(record);
    assertThat(EventSchemas.validate(CloudEvents.JSON.readValue(json, CloudEvent.class))).isEmpty();
    assertThat(json).doesNotContain("901234567", "123456\"", "hunter2", "10.1.2.3");
    return json;
  }

  @ParameterizedTest
  @CsvSource({
    "LOGIN,login,success",
    "LOGIN_ERROR,login,denied",
    "REGISTER,create,success",
    "USER_DISABLED_BY_TEMPORARY_LOCKOUT,update,denied",
    "USER_DISABLED_BY_PERMANENT_LOCKOUT,update,denied",
    "UPDATE_PASSWORD,update,success",
    "UPDATE_PASSWORD_ERROR,update,error",
    "UPDATE_EMAIL,update,success",
    "UPDATE_PROFILE,update,success"
  })
  void mapsIdentityEventsWithoutSecrets(EventType type, String action, String outcome)
      throws Exception {
    String json = validated(mapper.map(event(type, USER), "patient", "test-agent").orElseThrow());
    assertThat(json)
        .contains("\"action\":\"" + action + "\"", "\"outcome\":\"" + outcome + "\"")
        .contains("\"resource\":\"User/" + USER + "\"", "10.1.2.x");
  }

  @Test
  void handlesUnknownUsersOtherIdFormatsAndIgnoredEvents() throws Exception {
    assertThat(validated(mapper.map(event(EventType.LOGIN_ERROR, null), "system", null).get()))
        .contains("anonymous");
    validated(mapper.map(event(EventType.LOGIN, "f:ldap:lan"), "system", null).get());
    assertThat(mapper.map(event(EventType.CODE_TO_TOKEN, USER), "patient", null)).isEmpty();
  }

  @Test
  void mapsAdminChangesOfUsersOnly() throws Exception {
    AdminEvent e = new AdminEvent();
    e.setTime(1_767_225_600_000L);
    e.setResourceType(ResourceType.USER);
    e.setOperationType(OperationType.ACTION);
    e.setResourcePath("users/" + USER + "/reset-password");
    e.setRepresentation("{\"value\":\"hunter2-secret\"}");
    AuthDetails auth = new AuthDetails();
    auth.setUserId("admin-1");
    auth.setIpAddress("2001:db8:1:2::5");
    e.setAuthDetails(auth);
    assertThat(validated(mapper.map(e, "admin").orElseThrow()))
        .contains("admin-password-reset", "2001:db8:1::x", "admin-1");

    e.setResourceType(ResourceType.CLIENT);
    assertThat(mapper.map(e, "admin")).isEmpty();
  }
}
