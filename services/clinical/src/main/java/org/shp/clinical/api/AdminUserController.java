package org.shp.clinical.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.shp.clinical.app.IdentityAccountService;
import org.shp.clinical.app.RoleMismatchException;
import org.shp.clinical.domain.IdentityAccount;
import org.shp.clinical.infra.KeycloakStaffProvisioner;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ErrorInfo;
import org.shp.web.errors.ErrorWriter;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.PreconditionInterceptor;
import org.shp.web.precondition.Versioned;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * C21 user administration (09 §5): list, link, provision staff accounts, reset TOTP QR, and lock
 * accounts. Admin only; the matrix rule {@code User/manage} audits every allow and deny. An Admin
 * never reads clinical data here: the rows hold identifiers and roles only.
 */
@RestController
@RequestMapping("/api/v1/admin/users")
class AdminUserController {
  private static final Pattern STAFF_USERNAME = Pattern.compile("^[A-Za-z0-9._@-]{3,64}$");
  private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
  private static final int MIN_PASSWORD_LENGTH = 8;

  /**
   * Error for a role that disagrees with the linked profile. The code is documented in 09 §5; the
   * shared catalog (07 §5) does not list it yet.
   */
  static final ErrorInfo ROLE_MISMATCH =
      new ErrorInfo(
          "role-mismatch",
          422,
          "business-rule",
          "Vai trò không khớp với hồ sơ được liên kết.",
          "The roles do not match the linked profile.");

  record LinkRequest(
      String subject,
      String fhirUser,
      List<String> roles,
      String username,
      String email,
      String password,
      String firstName,
      String lastName,
      Boolean requireTotp) {}

  record LockRequest(Boolean disabled, Boolean resetTotp) {}

  record AccountView(
      String subject,
      String fhirUser,
      List<String> roles,
      boolean disabled,
      long version,
      Instant createdAt,
      Instant updatedAt,
      String username,
      Boolean totpRequired)
      implements Versioned {
    static AccountView of(IdentityAccount a) {
      return of(a, null, null);
    }

    static AccountView of(IdentityAccount a, String username, Boolean totpRequired) {
      return new AccountView(
          a.subject(),
          a.fhirUser(),
          a.roles(),
          a.disabled(),
          a.version(),
          a.createdAt(),
          a.updatedAt(),
          username,
          totpRequired);
    }
  }

  record AccountPage(List<AccountView> items, String nextPageToken) {}

  private final IdentityAccountService service;
  private final KeycloakStaffProvisioner provisioner;

  AdminUserController(IdentityAccountService service, KeycloakStaffProvisioner provisioner) {
    this.service = service;
    this.provisioner = provisioner;
  }

  @GetMapping
  @RequireShpAuthz(resource = "User", action = "manage")
  AccountPage list(
      @RequestParam(name = "_count", required = false) Integer count,
      @RequestParam(name = "_page_token", required = false) String pageToken) {
    var page = service.list(count, pageToken);
    return new AccountPage(
        page.items().stream().map(AccountView::of).toList(), page.nextPageToken());
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequireShpAuthz(resource = "User", action = "manage")
  AccountView link(@RequestBody LinkRequest body, HttpServletRequest req) {
    var admin = IdentityInterceptor.principal(req);
    if (body != null
        && (body.subject() == null || body.subject().isBlank())
        && body.username() != null
        && !body.username().isBlank()) {
      return provisionAndLinkStaff(body, admin.subject());
    }
    return AccountView.of(
        service.link(
            body == null ? null : body.subject(),
            body == null ? null : body.fhirUser(),
            body == null ? null : body.roles(),
            admin.subject()));
  }

  private AccountView provisionAndLinkStaff(LinkRequest body, String actorSubject) {
    String staffUsername = body.username().strip();
    if (!STAFF_USERNAME.matcher(staffUsername).matches()) {
      throw new ShpException(
          "validation-failed",
          "Tên đăng nhập không hợp lệ (3–64 ký tự chữ, số, dấu chấm, gạch ngang hoặc gạch dưới).");
    }
    if (body.password() == null || body.password().length() < MIN_PASSWORD_LENGTH) {
      throw new ShpException("validation-failed", "Mật khẩu khởi tạo phải có ít nhất 8 ký tự.");
    }
    if (body.email() != null
        && !body.email().isBlank()
        && !SIMPLE_EMAIL.matcher(body.email().strip()).matches()) {
      throw new ShpException("validation-failed", "Địa chỉ email không hợp lệ.");
    }
    List<String> staffRoles = service.validateStaffProvisioning(body.fhirUser(), body.roles());
    if (!provisioner.isConfigured()) {
      throw new ShpException(
          "dependency-unavailable",
          "Hệ thống quản trị định danh (Keycloak Admin) chưa được cấu hình.");
    }
    boolean requireTotp = body.requireTotp() == null || body.requireTotp();
    String createdSubject =
        provisioner.createStaffUser(
            staffUsername,
            body.email(),
            body.password(),
            body.firstName(),
            body.lastName(),
            staffRoles,
            requireTotp);
    IdentityAccount linked;
    try {
      linked = service.link(createdSubject, body.fhirUser(), staffRoles, actorSubject);
    } catch (RuntimeException ex) {
      provisioner.deleteUserBestEffort(createdSubject);
      throw ex;
    }
    return AccountView.of(linked, staffUsername, requireTotp);
  }

  @PutMapping("/{subject}")
  @RequireShpAuthz(resource = "User", action = "manage")
  AccountView lock(
      @PathVariable String subject, @RequestBody LockRequest body, HttpServletRequest req) {
    var admin = IdentityInterceptor.principal(req);
    long expectedVersion = PreconditionInterceptor.expectedVersion(req);
    if (body != null && Boolean.TRUE.equals(body.resetTotp()) && body.disabled() == null) {
      IdentityAccount current = service.requireAtVersion(subject, expectedVersion);
      provisioner.resetTotp(subject);
      return AccountView.of(current, null, true);
    }
    Boolean disabled = body == null ? null : body.disabled();
    IdentityAccount updated =
        service.setDisabled(subject, disabled, expectedVersion, admin.subject());
    if (provisioner.isConfigured()) {
      provisioner.setEnabled(subject, !disabled);
    }
    Boolean totpRequired = null;
    if (body != null && Boolean.TRUE.equals(body.resetTotp())) {
      provisioner.resetTotp(subject);
      totpRequired = true;
    }
    return AccountView.of(updated, null, totpRequired);
  }

  @ExceptionHandler(RoleMismatchException.class)
  void roleMismatch(RoleMismatchException ex, HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    ErrorWriter.write(req, res, ROLE_MISMATCH, ex.getMessage(), null);
  }
}
