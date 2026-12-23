package com.terminalia.security;

import com.terminalia.TerminaliaProperties;
import com.terminalia.db.Audit;
import com.terminalia.db.Json;
import com.terminalia.db.UserStore;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class SecurityConfig {
  private static final String CONTENT_SECURITY_POLICY =
      // xterm.js sets styles from scripts
      "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none';"
          + " base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

  @Bean
  SecurityFilterChain security(HttpSecurity http, TerminaliaProperties config, UserStore users, Audit audit)
      throws Exception {
    CertificateUsers certificateUsers = new CertificateUsers(config.identity().sanType(), users, audit);
    return http.x509(
            x509 -> x509.x509PrincipalExtractor(certificateUsers).authenticationUserDetailsService(certificateUsers))
        .authorizeHttpRequests(
            requests ->
                // The request itself was authorized before it went async
                requests.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll().anyRequest().authenticated())
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(csrf -> csrf.spa())
        .requestCache(cache -> cache.disable())
        .logout(logout -> logout.disable())
        .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY)))
        .exceptionHandling(
            errors ->
                errors
                    .authenticationEntryPoint((request, response, e) -> forbidden(response))
                    .accessDeniedHandler((request, response, e) -> forbidden(response)))
        .build();
  }

  private static void forbidden(HttpServletResponse response) throws IOException {
    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    response.setContentType("application/problem+json");
    response
        .getWriter()
        .write(
            Json.write(
                Map.of(
                    "title", "Forbidden", "status", 403, "code", "forbidden",
                    "detail", "Your certificate belongs to no active user, or the CSRF token is missing")));
  }
}
