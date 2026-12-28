package org.shp.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoders;
import org.springframework.security.oauth2.jwt.SupplierReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Layer 1 at the gateway: the token must be valid (signature, issuer, audience, expiry, staff MFA)
 * for every routed path. {@code /internal/**} never passes through the gateway. Services still
 * validate the token again (defense in depth).
 */
@Configuration
class GatewaySecurity {

  @Bean
  @ConditionalOnMissingBean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  @ConditionalOnMissingBean
  ReactiveJwtDecoder jwtDecoder(ShpAuthProperties props, Clock clock) {
    if (props.authority().isBlank() || props.audience().isBlank()) {
      throw new IllegalStateException(
          "Missing shp.auth.authority/audience (or OIDC_AUTHORITY, OIDC_AUDIENCE)");
    }
    return new SupplierReactiveJwtDecoder(() -> {
      var d =
          props.jwkSetUri().isBlank()
              ? (NimbusReactiveJwtDecoder) ReactiveJwtDecoders.fromIssuerLocation(props.authority())
              : NimbusReactiveJwtDecoder.withJwkSetUri(props.jwkSetUri()).build();
      d.setJwtValidator(ShpJwt.validator(props, clock));
      return d;
    });
  }

  @Bean
  SecurityWebFilterChain gatewaySecurityChain(ServerHttpSecurity http) {
    return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
        .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
        .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
        .authorizeExchange(a ->
            a.pathMatchers("/internal/**")
                .denyAll()
                .pathMatchers("/health", "/health/**", "/info", "/prometheus")
                .permitAll()
                .anyExchange()
                .authenticated())
        .oauth2ResourceServer(o ->
            o.jwt(j ->
                    j.jwtAuthenticationConverter(
                        new ReactiveJwtAuthenticationConverterAdapter(
                            ShpJwt.authenticationConverter())))
                .authenticationEntryPoint(
                    (ex, e) -> problem(ex, HttpStatus.UNAUTHORIZED, "unauthenticated"))
                .accessDeniedHandler((ex, e) -> problem(ex, HttpStatus.NOT_FOUND, "not-found")))
        .exceptionHandling(e ->
            e.authenticationEntryPoint(
                (ex, err) -> problem(ex, HttpStatus.UNAUTHORIZED, "unauthenticated")))
        .build();
  }

  /**
   * Error per Problem Details of 07 §5 (the gateway has no separate error page). {@code detail} is
   * what the web app shows; the texts are those of {@code ErrorCatalog} in shp-web, a servlet
   * library the reactive gateway cannot use.
   */
  static Mono<Void> problem(ServerWebExchange exchange, HttpStatus status, String code) {
    ServerHttpResponse res = exchange.getResponse();
    String lang = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ACCEPT_LANGUAGE);
    boolean english = lang != null && lang.toLowerCase(Locale.ROOT).startsWith("en");
    res.setStatusCode(status);
    res.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
    String body =
        "{\"type\":\"https://shp.example.org/errors/%s\",\"title\":\"%s\",\"status\":%d,\"code\":\"%s\",\"detail\":\"%s\"}"
            .formatted(code, code, status.value(), code, detail(code, english));
    DataBuffer buf = res.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
    return res.writeWith(Mono.just(buf));
  }

  private static String detail(String code, boolean english) {
    return switch (code) {
      case "unauthenticated" -> english ? "Authentication is required." : "Bạn cần đăng nhập.";
      case "not-found" -> english ? "Not found." : "Không tìm thấy.";
      case "rate-limited" ->
          english ? "Too many requests." : "Bạn gửi quá nhiều yêu cầu. Vui lòng thử lại sau.";
      default -> throw new IllegalArgumentException("No message for error code " + code);
    };
  }
}
