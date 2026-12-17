package org.shp.clinical.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.shp.authz.Principal;
import org.shp.clinical.app.AdultRelativeLinks;
import org.shp.clinical.app.AdultRelativeLinks.LinkRequest;
import org.shp.clinical.app.AdultRelativeLinks.Linked;
import org.shp.clinical.app.RecordClaims;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ErrorWriter;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 09 §9 C24 {@code POST /api/v1/me/profile-links} and C25 {@code POST
 * /api/v1/me/profile-links/{id}/confirm} (patients). The account always comes from the token; the
 * relative is found only through the code sent to the number in their record, and a request id of
 * another account answers 404. Matrix rules {@code PLINK-CREATE-PAT} and {@code PLINK-UPD-PAT}.
 */
@RestController
public class ProfileLinkController {
  private final AdultRelativeLinks links;

  public ProfileLinkController(AdultRelativeLinks links) {
    this.links = links;
  }

  public record Name(String family, List<String> given) {}

  public record LinkBody(Name name, String birthDate, String phone, String scope) {}

  public record ConfirmBody(String otp) {}

  public record Requested(String requestId) {}

  @PostMapping(path = "/api/v1/me/profile-links", consumes = "application/json")
  @RequireShpAuthz(resource = "ProfileLink", action = "create")
  public Requested request(@RequestBody LinkBody body, HttpServletRequest req) {
    Principal p = IdentityInterceptor.principal(req);
    LinkRequest r =
        body == null
            ? null
            : new LinkRequest(
                body.name() == null ? null : body.name().family(),
                body.name() == null ? null : body.name().given(),
                body.birthDate(),
                body.phone(),
                body.scope());
    return new Requested(links.request(p.subject(), p.fhirUserId(), r));
  }

  @PostMapping(path = "/api/v1/me/profile-links/{id}/confirm", consumes = "application/json")
  @RequireShpAuthz(resource = "ProfileLink", action = "update")
  public Linked confirm(
      @PathVariable("id") String id, @RequestBody ConfirmBody body, HttpServletRequest req) {
    Principal p = IdentityInterceptor.principal(req);
    return links.confirm(p.subject(), id, body == null ? null : body.otp());
  }

  @ExceptionHandler(RecordClaims.RuleException.class)
  void rule(RecordClaims.RuleException ex, HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    ErrorWriter.write(req, res, ex.info(), ex.getMessage(), null);
  }
}
