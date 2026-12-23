package com.terminalia.security;

import com.terminalia.db.Audit;
import com.terminalia.db.UserStore;
import com.terminalia.terminal.TerminalManager;
import java.security.Principal;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** The user a request's certificate belongs to. */
public record AppUser(UserStore.User user, String certSerial, Instant certExpiresAt) implements UserDetails {
  static AppUser of(UserStore.User user, X509Certificate certificate) {
    return new AppUser(user, serial(certificate), certificate.getNotAfter().toInstant());
  }

  static String serial(X509Certificate certificate) {
    return certificate.getSerialNumber().toString(16);
  }

  public static AppUser of(Principal principal) {
    if (principal instanceof Authentication authentication
        && authentication.getPrincipal() instanceof AppUser user) {
      return user;
    }
    throw new IllegalStateException("Not authenticated by certificate");
  }

  public Audit.Actor actor(@Nullable String sourceAddress) {
    return new Audit.Actor(user.id(), certSerial, sourceAddress);
  }

  public TerminalManager.User asLauncher(@Nullable String sourceAddress) {
    return new TerminalManager.User(user.id(), user.manageTerminals(), actor(sourceAddress));
  }

  /** Terminalia's roles are checked against the database, not with Spring's authorities. */
  @Override
  public Collection<? extends GrantedAuthority> getAuthorities() {
    return List.of();
  }

  @Override
  public String getPassword() {
    return "";
  }

  @Override
  public String getUsername() {
    return user.id();
  }

  @Override
  public boolean isEnabled() {
    return user.enabled();
  }
}
