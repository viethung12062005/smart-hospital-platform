package org.shp.identity.keycloak.audit;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.AbstractKeycloakTransaction;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

/**
 * The {@code shp-audit} event listener (IAM-05). Option {@code uri} ({@code
 * KC_SPI_EVENTS_LISTENER_SHP_AUDIT_URI}): the AMQP URI of the platform's RabbitMQ (ADR-0024).
 */
public class AuditEventListenerProviderFactory implements EventListenerProviderFactory {
  public static final String ID = "shp-audit";

  private static final Logger LOG = Logger.getLogger(AuditEventListenerProviderFactory.class);
  private static final List<String> ROLES = List.of("admin", "dpo", "doctor", "nurse", "patient");

  private final AuditEventMapper mapper = new AuditEventMapper();
  private RabbitAuditPublisher publisher;

  @Override
  public void init(Config.Scope config) {
    String uri = config.get("uri");
    if (uri == null || uri.isBlank()) {
      LOG.warn("shp-audit has no RabbitMQ URI: identity events are NOT audited");
      return;
    }
    publisher = new RabbitAuditPublisher(uri);
  }

  @Override
  public EventListenerProvider create(KeycloakSession session) {
    Consumer<Map<String, Object>> sink = publisher == null ? event -> {} : publisher::publish;
    return new EventListenerProvider() {
      @Override
      public void onEvent(Event event) {
        var request = session.getContext().getHttpRequest();
        String userAgent =
            request == null ? null : request.getHttpHeaders().getHeaderString("User-Agent");
        mapper
            .map(event, role(session, event.getRealmId(), event.getUserId()), userAgent)
            .ifPresent(record -> afterTransaction(session, record, sink));
      }

      @Override
      public void onEvent(AdminEvent event, boolean includeRepresentation) {
        var auth = event.getAuthDetails();
        String role = auth == null ? "system" : role(session, auth.getRealmId(), auth.getUserId());
        mapper.map(event, role).ifPresent(record -> afterTransaction(session, record, sink));
      }

      @Override
      public void close() {}
    };
  }

  /** A success is recorded only if it was committed; a failure also when it rolls back. */
  private static void afterTransaction(
      KeycloakSession session, Map<String, Object> record, Consumer<Map<String, Object>> sink) {
    boolean success = ((Map<?, ?>) record.get("data")).get("outcome").equals("success");
    session
        .getTransactionManager()
        .enlistAfterCompletion(
            new AbstractKeycloakTransaction() {
              @Override
              protected void commitImpl() {
                sink.accept(record);
              }

              @Override
              protected void rollbackImpl() {
                if (!success) {
                  sink.accept(record);
                }
              }
            });
  }

  private static String role(KeycloakSession session, String realmId, String userId) {
    RealmModel realm = realmId == null ? null : session.realms().getRealm(realmId);
    UserModel user =
        realm == null || userId == null ? null : session.users().getUserById(realm, userId);
    if (user == null) {
      return "system";
    }
    List<String> held = user.getRoleMappingsStream().map(r -> r.getName()).toList();
    return ROLES.stream().filter(held::contains).findFirst().orElse("system");
  }

  @Override
  public void postInit(KeycloakSessionFactory factory) {}

  @Override
  public void close() {
    if (publisher != null) {
      publisher.close();
    }
  }

  @Override
  public String getId() {
    return ID;
  }
}
