package com.terminalia.security;

import com.terminalia.TerminaliaProperties.SanType;
import com.terminalia.db.Audit;
import com.terminalia.db.UserStore;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.userdetails.AuthenticationUserDetailsService;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.authentication.preauth.x509.X509PrincipalExtractor;

/** Finds the user a certificate belongs to, on every request: disabling a user takes effect at once. */
public final class CertificateUsers
    implements X509PrincipalExtractor, AuthenticationUserDetailsService<PreAuthenticatedAuthenticationToken> {
  private final SanType sanType;
  private final UserStore users;
  private final Audit audit;

  public CertificateUsers(SanType sanType, UserStore users, Audit audit) {
    this.sanType = sanType;
    this.users = users;
    this.audit = audit;
  }

  /** The certificate's only SAN entry of the configured type. With none or several, it names nobody. */
  static Optional<String> identity(X509Certificate certificate, SanType type) {
    // The numbers are GeneralName's, from RFC 5280
    int tag = type == SanType.EMAIL ? 1 : 6;
    try {
      Collection<List<?>> names = certificate.getSubjectAlternativeNames();
      List<String> matching =
          names == null
              ? List.of()
              : names.stream().filter(n -> n.get(0).equals(tag)).map(n -> String.valueOf(n.get(1))).toList();
      return matching.size() == 1 ? Optional.of(matching.get(0)) : Optional.empty();
    } catch (CertificateParsingException e) {
      return Optional.empty();
    }
  }

  @Override
  public Object extractPrincipal(X509Certificate certificate) {
    // Not null for a certificate that names nobody, so that loadUserDetails reports it. No identity is blank
    return identity(certificate, sanType).orElse("");
  }

  @Override
  public UserDetails loadUserDetails(PreAuthenticatedAuthenticationToken token) {
    X509Certificate certificate = (X509Certificate) token.getCredentials();
    String identity = String.valueOf(token.getPrincipal());
    Optional<UserStore.User> user;
    try {
      user = identity.isEmpty() ? Optional.empty() : users.byIdentity(identity).get(15, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AuthenticationServiceException("Interrupted", e);
    } catch (ExecutionException | TimeoutException e) {
      throw new AuthenticationServiceException("Couldn't look the user up", e);
    }
    if (user.isEmpty() || !user.get().enabled()) {
      String userId = user.map(UserStore.User::id).orElse(null);
      String serial = certificate == null ? null : AppUser.serial(certificate);
      audit.record(
          new Audit.Event(
              Audit.Type.SIGN_IN, Audit.Outcome.DENIED, new Audit.Actor(userId, serial, address(token)), null, null,
              userId == null ? "unknown identity " + identity : "disabled"));
      throw new UsernameNotFoundException("Unknown or disabled user");
    }
    return AppUser.of(user.get(), java.util.Objects.requireNonNull(certificate));
  }

  private static @Nullable String address(PreAuthenticatedAuthenticationToken token) {
    return token.getDetails() instanceof WebAuthenticationDetails details ? details.getRemoteAddress() : null;
  }
}
