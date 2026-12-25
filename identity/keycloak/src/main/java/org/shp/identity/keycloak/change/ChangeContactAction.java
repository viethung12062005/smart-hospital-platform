package org.shp.identity.keycloak.change;

import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;
import org.keycloak.authentication.InitiatedActionSupport;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.authentication.RequiredActionProvider;
import org.keycloak.events.EventType;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.shp.identity.keycloak.otp.Channel;
import org.shp.identity.keycloak.otp.OtpChannelUnsupportedException;
import org.shp.identity.keycloak.otp.OtpProvider;
import org.shp.identity.keycloak.otp.OtpPurpose;
import org.shp.identity.keycloak.otp.OtpRateLimitedException;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpUnavailableException;
import org.shp.identity.keycloak.otp.OtpVerification;
import org.shp.identity.keycloak.registration.Identifier;

/**
 * Application-initiated action ({@code kc_action=shp-change-contact}, IAM-09): a new phone number
 * or email address is stored only after its one-time code was entered. Users cannot edit these
 * attributes anywhere else (user profile: admin only).
 */
public class ChangeContactAction implements RequiredActionProvider {
  private static final Logger LOG = Logger.getLogger(ChangeContactAction.class);
  private static final Pattern CODE = Pattern.compile("^[0-9]{6}$");
  private static final String TEMPLATE = "shp-change-contact.ftl";
  private static final String NOTE_CHALLENGE = "shp.change.challenge";
  private static final String NOTE_DESTINATION = "shp.change.destination";
  private static final String PHONE_NUMBER = "phoneNumber";

  @Override
  public InitiatedActionSupport initiatedActionSupport() {
    return InitiatedActionSupport.SUPPORTED;
  }

  @Override
  public void evaluateTriggers(RequiredActionContext context) {}

  @Override
  public void requiredActionChallenge(RequiredActionContext context) {
    clear(context.getAuthenticationSession());
    context.challenge(page(context, null));
  }

  @Override
  public void processAction(RequiredActionContext context) {
    AuthenticationSessionModel session = context.getAuthenticationSession();
    MultivaluedMap<String, String> form = context.getHttpRequest().getDecodedFormParameters();
    String challengeId = session.getAuthNote(NOTE_CHALLENGE);
    Identifier pending = Identifier.parse(session.getAuthNote(NOTE_DESTINATION)).orElse(null);
    if (form.containsKey("change")) {
      requiredActionChallenge(context);
    } else if (challengeId == null || pending == null) {
      request(context, form.getFirst("identifier"));
    } else {
      confirm(context, challengeId, pending, form.getFirst("code"));
    }
  }

  private void request(RequiredActionContext context, String raw) {
    Identifier id = Identifier.parse(raw).orElse(null);
    if (id == null) {
      context.challenge(page(context, "shpIdentifierInvalid"));
      return;
    }
    AuthenticationSessionModel session = context.getAuthenticationSession();
    try {
      OtpProvider otpProvider = provider(context);
      if (!otpProvider.supports(id.channel())) {
        context.challenge(page(context, "shpPhoneOtpUnsupported"));
        return;
      }
      String locale = context.getSession().getContext().resolveLocale(null).toLanguageTag();
      var challenge =
          otpProvider.send(
              new OtpRequest(OtpPurpose.CHANGE_PHONE, id.channel(), id.value(), locale));
      session.setAuthNote(NOTE_CHALLENGE, challenge.challengeId());
      session.setAuthNote(NOTE_DESTINATION, id.value());
      context.challenge(page(context, null));
    } catch (OtpChannelUnsupportedException ignored) {
      context.challenge(page(context, "shpPhoneOtpUnsupported"));
    } catch (OtpRateLimitedException ignored) {
      context.challenge(page(context, "shpCodeRateLimited"));
    } catch (OtpUnavailableException ignored) {
      LOG.warn("one-time code service unavailable while sending");
      context.challenge(page(context, "shpCodeUnavailable"));
    }
  }

  private void confirm(
      RequiredActionContext context, String challengeId, Identifier id, String raw) {
    String code = raw == null ? "" : raw.strip();
    if (!CODE.matcher(code).matches()) {
      context.challenge(page(context, "shpCodeInvalid"));
      return;
    }
    OtpVerification result;
    try {
      result = provider(context).verify(challengeId, code);
    } catch (OtpRateLimitedException ignored) {
      context.challenge(page(context, "shpCodeRateLimited"));
      return;
    } catch (OtpUnavailableException ignored) {
      LOG.warn("one-time code service unavailable while verifying");
      context.challenge(page(context, "shpCodeUnavailable"));
      return;
    }
    if (result != OtpVerification.VALID) {
      context.challenge(
          page(context, result == OtpVerification.LOCKED ? "shpCodeLocked" : "shpCodeInvalid"));
      return;
    }
    clear(context.getAuthenticationSession());
    // Told only after ownership is proven, so this does not reveal accounts to anyone else.
    if (usedByAnother(context, id)) {
      context.challenge(page(context, "shpContactInUse"));
      return;
    }
    apply(context.getUser(), id);
    boolean phone = id.channel() == Channel.PHONE;
    context
        .getEvent()
        .clone()
        .event(phone ? EventType.UPDATE_PROFILE : EventType.UPDATE_EMAIL)
        .detail("shp_change", id.channel().wire())
        .success();
    context.success();
  }

  private static boolean usedByAnother(RequiredActionContext context, Identifier id) {
    var users = context.getSession().users();
    var realm = context.getRealm();
    String self = context.getUser().getId();
    UserModel byName = users.getUserByUsername(realm, id.value());
    if (byName != null && !byName.getId().equals(self)) {
      return true;
    }
    if (id.channel() == Channel.EMAIL) {
      UserModel byEmail = users.getUserByEmail(realm, id.value());
      return byEmail != null && !byEmail.getId().equals(self);
    }
    return users
        .searchForUserByUserAttributeStream(realm, PHONE_NUMBER, id.value())
        .anyMatch(u -> !u.getId().equals(self));
  }

  /** A user who signs in with the replaced number or address signs in with the new one. */
  private static void apply(UserModel user, Identifier id) {
    boolean phone = id.channel() == Channel.PHONE;
    String old = phone ? user.getFirstAttribute(PHONE_NUMBER) : user.getEmail();
    if (old != null && old.equalsIgnoreCase(user.getUsername())) {
      user.setUsername(id.value());
    }
    if (phone) {
      user.setSingleAttribute(PHONE_NUMBER, id.value());
      user.setSingleAttribute("phoneNumberVerified", "true");
    } else {
      user.setEmail(id.value());
      user.setEmailVerified(true);
    }
  }

  private static Response page(RequiredActionContext context, String error) {
    var form = context.form();
    Identifier pending =
        Identifier.parse(context.getAuthenticationSession().getAuthNote(NOTE_DESTINATION))
            .orElse(null);
    form.setAttribute("shpChannel", pending == null ? "" : pending.channel().wire());
    form.setAttribute("shpDestination", pending == null ? "" : pending.value());
    if (error != null) {
      form.setError(error);
    }
    return form.createForm(TEMPLATE);
  }

  private static void clear(AuthenticationSessionModel session) {
    session.removeAuthNote(NOTE_CHALLENGE);
    session.removeAuthNote(NOTE_DESTINATION);
  }

  private static OtpProvider provider(RequiredActionContext context) {
    OtpProvider provider = context.getSession().getProvider(OtpProvider.class);
    if (provider == null) {
      throw new OtpUnavailableException("no shp-otp provider is installed", null);
    }
    return provider;
  }

  @Override
  public void close() {}
}
