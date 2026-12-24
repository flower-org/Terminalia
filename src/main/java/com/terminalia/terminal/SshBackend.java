package com.terminalia.terminal;

import com.terminalia.TerminaliaProperties;
import com.terminalia.tool.Tool;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.session.SessionHeartbeatController.HeartbeatType;
import org.jspecify.annotations.Nullable;

/** Runs a tool on another host, over SSH. */
final class SshBackend implements TerminalBackend, AutoCloseable {
  private final TerminaliaProperties.Ssh config;
  private final SshClient client;

  SshBackend(TerminaliaProperties.Ssh config) {
    this.config = config;
    client = SshClient.setUpDefaultClient();
    // Nothing from the gateway account's own ~/.ssh
    client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
    client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
    client.setServerKeyVerifier(
        config.knownHosts() == null
            ? RejectAllServerKeyVerifier.INSTANCE
            : new KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, config.knownHosts()));
    // Notices a host that's gone
    client.setSessionHeartbeat(HeartbeatType.IGNORE, java.time.Duration.ofSeconds(30));
    client.start();
  }

  @Override
  public TerminalProcess start(Launch launch, Cancellation cancellation) throws IOException {
    Tool tool = launch.tool();
    String target = Objects.requireNonNull(tool.host());
    int colon = target.lastIndexOf(':');
    String host = colon < 0 ? target : target.substring(0, colon);
    int port = colon < 0 ? 22 : Integer.parseInt(target.substring(colon + 1));
    cancellation.check();
    ConnectFuture connecting = client.connect(tool.runAs(), host, port);
    ClientSession session;
    try {
      cancellation.onCancel(connecting::cancel);
      session = connecting.verify(config.connectTimeout()).getSession();
    } catch (IOException | RuntimeException e) {
      connecting.cancel();
      // It may have connected at the last moment
      connecting.addListener(
          done -> {
            if (done.isConnected()) {
              done.getSession().close(true);
            }
          });
      throw e;
    }
    try {
      // Fails whatever waits for the session: the authentication, and opening the channel
      cancellation.onCancel(() -> session.close(true));
      new FileKeyPairProvider(key(tool.runAs(), host)).loadKeys(session).forEach(session::addPublicKeyIdentity);
      session.auth().verify(config.connectTimeout());
      List<String> command = new ArrayList<>();
      command.add(Objects.requireNonNull(tool.executable()));
      command.addAll(launch.args());
      ChannelExec channel = session.createExecChannel(quote(command));
      channel.setUsePty(true);
      // The remote sshd ignores variables that its AcceptEnv doesn't name
      launch.env().forEach(channel::setEnv);
      channel.setPtyType("xterm-256color");
      channel.setPtyColumns(launch.cols());
      channel.setPtyLines(launch.rows());
      channel.setRedirectErrorStream(true);
      channel.open().verify(config.connectTimeout());
      return new SshTerminal(session, channel);
    } catch (IOException | RuntimeException e) {
      session.close(true);
      throw e;
    }
  }

  private Path key(String user, String host) throws IOException {
    Path directory = config.keyDirectory();
    Path key = directory == null ? null : directory.resolve(user + "@" + host);
    if (key == null || !Files.isReadable(key)) {
      throw new IOException("No SSH key for " + user + "@" + host);
    }
    return key;
  }

  /**
   * SSH sends a command as one string, which the remote account's shell interprets. Single quotes keep a POSIX shell
   * from interpreting anything in an argument; accounts with another kind of shell aren't supported.
   */
  static String quote(List<String> command) {
    return command.stream().map(arg -> "'" + arg.replace("'", "'\\''") + "'").collect(Collectors.joining(" "));
  }

  @Override
  public void close() {
    client.stop();
  }

  private static final class SshTerminal implements TerminalProcess {
    private final ClientSession session;
    private final ChannelExec channel;

    SshTerminal(ClientSession session, ChannelExec channel) {
      this.session = session;
      this.channel = channel;
    }

    @Override
    public InputStream output() {
      return channel.getInvertedOut();
    }

    @Override
    public OutputStream input() {
      return channel.getInvertedIn();
    }

    @Override
    public void resize(int cols, int rows) throws IOException {
      channel.sendWindowChange(cols, rows);
    }

    @Override
    public int waitFor() {
      channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 0L);
      session.close(false);
      @Nullable Integer status = channel.getExitStatus();
      // No status: the connection was lost, or a signal ended the tool
      return status == null ? -1 : status;
    }

    /** Closes the PTY, on which the remote SSH server sends SIGHUP. There's no way to send SIGKILL. */
    @Override
    public void hangUp() {
      channel.close(false);
    }

    @Override
    public void kill() {
      session.close(true);
    }
  }
}
