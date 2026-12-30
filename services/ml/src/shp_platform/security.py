"""Keycloak JWT authentication for FastAPI (PY-01). Rules match org.shp.security.ShpJwt.

- Verify the signature (JWKS), token expiry (allowed clock skew), issuer, audience.
- Audience is an isolation boundary (ADR-0017): a user token carries `shp-api`, a service token carries only
  `svc-<target>`. A service accepts both: its own service audience and `shp-api`, nothing else.
- `roles` claim: keep only valid roles, case-insensitive.
- Staff (doctor, nurse, admin, dpo) must have `amr` containing "mfa" (NFR-SEC1); `SHP_REQUIRE_MFA_FOR_STAFF=false`
  disables the check, and the local chart sets it because the local realm has no staff-MFA flow (same variable as Java).
Tokens are never logged.
"""

import os
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from typing import Annotated, Any

import jwt
from fastapi import Depends, Request

from shp_platform.errors import ShpError

ALL_ROLES = frozenset({"patient", "doctor", "nurse", "admin", "dpo"})
STAFF_ROLES = frozenset({"doctor", "nurse", "admin", "dpo"})
# Roles that never receive clinical data (contracts/authz/matrix.yaml header, line 30: "admin/dpo may never touch
# clinical data"; matrix `clinical: true`).
# An account that also holds a clinical role is refused on clinical routes: deny wins, the other role does not
# open them.
CLINICAL_BARRED_ROLES = frozenset({"admin", "dpo"})
# Why a dependency refused the caller; passed to the service's audit hook (NFR-SEC5: refusals are audited too).
REASON_FORBIDDEN_ROLE = "forbidden-role"
REASON_CLINICAL_ROLE_BARRED = "clinical-role-barred"
ALGORITHMS = ["RS256", "PS256", "ES256"]
# Audience of user (interactive) tokens; every service accepts it in addition to its own service audience.
SHARED_AUDIENCE = "shp-api"


@dataclass(frozen=True)
class AuthSettings:
    """authority = Keycloak issuer (cloud: https://<domain>/idp/realms/shp); reads env like the Java version.

    `audience` is this service's own audience, `svc-<name>` (OIDC_AUDIENCE); `shp-api` is always accepted too, because
    user tokens carry it (ADR-0017).
    """

    authority: str
    audience: str
    require_mfa_for_staff: bool = True
    clock_skew_seconds: int = 30
    jwks_uri: str = ""

    def accepted_audiences(self) -> tuple[str, ...]:
        return tuple(dict.fromkeys(a for a in (self.audience, SHARED_AUDIENCE) if a))

    @staticmethod
    def from_env() -> "AuthSettings":
        return AuthSettings(
            authority=os.environ.get("OIDC_AUTHORITY", ""),
            audience=os.environ.get("OIDC_AUDIENCE", ""),
            require_mfa_for_staff=os.environ.get("SHP_REQUIRE_MFA_FOR_STAFF", "true").lower() != "false",
            clock_skew_seconds=int(os.environ.get("SHP_AUTH_CLOCK_SKEW_SECONDS", "30")),
            jwks_uri=os.environ.get("SHP_AUTH_JWK_SET_URI", ""),
        )

    def resolved_jwks_uri(self) -> str:
        # Keycloak: <issuer>/protocol/openid-connect/certs
        return self.jwks_uri or self.authority.rstrip("/") + "/protocol/openid-connect/certs"


@dataclass(frozen=True)
class Principal:
    subject: str
    roles: frozenset[str]
    token: str = field(repr=False)  # needed for token exchange; repr=False so it never leaks into logs
    claims: dict[str, Any] = field(repr=False, default_factory=dict)

    @property
    def is_staff(self) -> bool:
        return bool(self.roles & STAFF_ROLES)

    @property
    def is_clinically_barred(self) -> bool:
        """True when the account holds admin or dpo: it is refused on every clinical route, whatever else it holds."""
        return bool(self.roles & CLINICAL_BARRED_ROLES)

    def has_any(self, roles: Iterable[str]) -> bool:
        return bool(self.roles & frozenset(roles))


KeyResolver = Callable[[str], Any]  # token -> public key for signature verification
# (request, principal, reason) -> None: records the refusal; it runs before the 403 is raised.
DenyHook = Callable[[Request, Principal, str], None]


def jwks_key_resolver(settings: AuthSettings) -> KeyResolver:
    client = jwt.PyJWKClient(settings.resolved_jwks_uri(), cache_keys=True, lifespan=300)

    def resolve(token: str) -> Any:
        return client.get_signing_key_from_jwt(token).key

    return resolve


def roles_of(claims: dict[str, Any]) -> frozenset[str]:
    raw = claims.get("roles")
    if not isinstance(raw, list):
        return frozenset()
    return frozenset(r.lower() for r in raw if isinstance(r, str) and r.lower() in ALL_ROLES)


def verify_token(token: str, settings: AuthSettings, key_resolver: KeyResolver) -> Principal:
    """Return a Principal or raise ShpError("unauthenticated"). Do not distinguish the reason to the client (one
    error code only)."""
    if not settings.authority or not settings.accepted_audiences():
        raise ShpError("unauthenticated")
    try:
        claims: dict[str, Any] = jwt.decode(
            token,
            key=key_resolver(token),
            algorithms=ALGORITHMS,
            audience=list(settings.accepted_audiences()),
            issuer=settings.authority,
            leeway=settings.clock_skew_seconds,
            options={"require": ["exp", "iat", "iss", "sub"]},
        )
    except (jwt.PyJWTError, ValueError) as exc:
        raise ShpError("unauthenticated") from exc
    if claims.get("typ") == "ID":  # An OIDC ID token is not an API access token.
        raise ShpError("unauthenticated")
    roles = roles_of(claims)
    if settings.require_mfa_for_staff and roles & STAFF_ROLES:
        amr = claims.get("amr")
        if not (isinstance(amr, list) and any(isinstance(a, str) and a.lower() == "mfa" for a in amr)):
            raise ShpError("unauthenticated", "mfa-required")
    return Principal(subject=str(claims["sub"]), roles=roles, token=token, claims=claims)


class Authenticator:
    """Dependency FastAPI: `principal: Annotated[Principal, Depends(auth.principal)]`."""

    def __init__(self, settings: AuthSettings, key_resolver: KeyResolver | None = None) -> None:
        self.settings = settings
        self._resolver = key_resolver

    def _key_resolver(self) -> KeyResolver:
        if self._resolver is None:
            self._resolver = jwks_key_resolver(self.settings)
        return self._resolver

    def principal(self, request: Request) -> Principal:
        header = request.headers.get("authorization", "")
        scheme, _, token = header.partition(" ")
        if scheme.lower() != "bearer" or not token.strip():
            raise ShpError("unauthenticated")
        return verify_token(token.strip(), self.settings, self._key_resolver())

    def require_roles(
        self, *roles: str, clinical: bool = False, on_deny: DenyHook | None = None
    ) -> Callable[..., Principal]:
        """Allow the caller when it holds one of `roles`.

        `clinical=True` marks a route that returns patient data: an account holding admin or dpo is refused there even
        when it also holds an allowed role (deny wins). `on_deny` is called with the reason before the 403, so the
        service can write its audit record for the refusal."""
        unknown = set(roles) - ALL_ROLES
        if unknown:
            raise ValueError(f"invalid role: {sorted(unknown)}")

        def dependency(request: Request, principal: Annotated[Principal, Depends(self.principal)]) -> Principal:
            if not principal.has_any(roles):
                reason = REASON_FORBIDDEN_ROLE
            elif clinical and principal.is_clinically_barred:
                reason = REASON_CLINICAL_ROLE_BARRED
            else:
                return principal
            if on_deny is not None:
                on_deny(request, principal, reason)
            raise ShpError("forbidden")

        return dependency

    def require_service(self, service: str, *callers: str, on_deny: DenyHook | None = None) -> Callable[..., Principal]:
        """`/internal/*` endpoint (15 §7): a service token (client credentials) with role `internal.<service>` and `azp`
        in the list of allowed callers. The gateway always blocks `/internal/**` from outside. `on_deny` is called
        before the 403, as in `require_roles`."""
        allowed = frozenset(callers)

        def dependency(request: Request, principal: Annotated[Principal, Depends(self.principal)]) -> Principal:
            raw = principal.claims.get("roles")
            roles = raw if isinstance(raw, list) else []
            if principal.claims.get("azp") not in allowed or f"internal.{service}" not in roles:
                if on_deny is not None:
                    on_deny(request, principal, REASON_FORBIDDEN_ROLE)
                raise ShpError("forbidden")
            return principal

        return dependency
