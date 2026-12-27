package com.terminalia;

import com.terminalia.tool.ImportFile;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** The settings, all of which start with "terminalia."; see application.yml. */
@ConfigurationProperties("terminalia")
public record TerminaliaProperties(
    @DefaultValue Identity identity,
    @DefaultValue Database database,
    @DefaultValue Terminals terminals,
    @DefaultValue Local local,
    @DefaultValue Ssh ssh,
    @DefaultValue Podman podman,
    @DefaultValue Secrets secrets,
    @DefaultValue Recordings recordings,
    @DefaultValue Admin admin) {

  public enum SanType { EMAIL, URI }

  /**
   * Who users are.
   *
   * @param sanType which Subject Alternative Name entry of a certificate names the user
   * @param admin the identity of a user who is always an admin and can always sign in, whatever an import says. It's as
   *     in the user's certificate. The import adds the user if the file doesn't have them
   */
  public record Identity(@DefaultValue("EMAIL") SanType sanType, @Nullable String admin) {
    public Identity {
      // An environment variable can be set, but to nothing
      admin = admin == null || admin.isEmpty() ? null : admin;
      String problem = admin == null ? null : ImportFile.identityProblem(admin);
      if (problem != null) {
        throw new IllegalArgumentException("terminalia.identity.admin " + problem + ": \"" + admin + "\"");
      }
    }
  }

  /**
   * The Admin pages.
   *
   * @param readOnly whether admins may only look: every change in the browser is refused, whatever the database account
   *     may do. The import still changes the configuration, and admins may still delete recordings
   */
  public record Admin(@DefaultValue("false") boolean readOnly) {}

  /**
   * The database.
   *
   * @param hosts the server, or the Galera members, as host or host:port
   * @param galera whether it's a Galera cluster: reads then wait for what other members have committed
   * @param createSchema whether to create the tables if the database is empty. They are never changed
   * @param responseTimeout how long a connection may be without any traffic before it counts as lost and is closed
   */
  public record Database(
      @DefaultValue("localhost") List<String> hosts,
      @DefaultValue("terminalia") String name,
      @DefaultValue("terminalia") String user,
      @DefaultValue("") String password,
      @DefaultValue("8") int poolSize,
      @DefaultValue("false") boolean galera,
      @DefaultValue("false") boolean createSchema,
      @DefaultValue("20s") Duration responseTimeout) {}

  public record Terminals(
      @DefaultValue("5") int maxPerUser,
      @DefaultValue("100") int maxTotal,
      @DefaultValue("15m") Duration idleTimeout,
      @DefaultValue("8h") Duration maxDuration,
      @DefaultValue("2m") Duration detachGrace,
      @DefaultValue("5s") Duration killDelay) {}

  /**
   * Tools on the gateway's host.
   *
   * @param launcher the command that runs what follows it as {@code {runAs}}. A part with
   *     {@code {env}}, the names of the environment variables to pass on, is left out if there are none
   * @param allowGatewayAccount whether tools may run as the gateway's own account, without the launcher. For
   *     development: such a tool can read the gateway's keys and database password
   * @param requireCgroups whether to refuse to start if the gateway can't give each tool a cgroup, which it needs to
   *     find everything a tool has started. For production: with systemd, set {@code Delegate=yes} in its unit
   */
  public record Local(
      @DefaultValue({"/usr/bin/sudo", "-n", "-u", "{runAs}", "--preserve-env={env}", "--"}) List<String> launcher,
      @DefaultValue("false") boolean allowGatewayAccount,
      @DefaultValue("false") boolean requireCgroups) {}

  /**
   * Tools on other hosts.
   *
   * @param knownHosts pinned host keys, in OpenSSH's format. Other hosts are refused
   * @param keyDirectory private keys, one per remote account, named {@code user@host}
   */
  public record Ssh(@Nullable Path knownHosts, @Nullable Path keyDirectory, @DefaultValue("15s") Duration connectTimeout) {}

  public record Podman(@DefaultValue("/usr/bin/podman") String executable) {}

  /**
   * Secrets for tools.
   *
   * @param directory one file per secret, named by it, that only the gateway's account can read
   */
  public record Secrets(@Nullable Path directory) {}

  /**
   * Recordings.
   *
   * @param key 32 random bytes in Base64, which recordings are encrypted with
   */
  public record Recordings(
      @DefaultValue("recordings") Path directory, @Nullable String key, @DefaultValue("30d") Duration retention) {}
}
