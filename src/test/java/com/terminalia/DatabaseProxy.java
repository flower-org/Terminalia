package com.terminalia;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Stands between the gateway and the database, to lose connections, and replies. */
final class DatabaseProxy implements AutoCloseable {
  private final String host;
  private final int port;
  private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

  // Guarded by this
  private boolean cut;
  private boolean stalled;
  private boolean losing;
  private boolean cutAfterwards;
  private boolean lost;

  DatabaseProxy(String host, int port) throws IOException {
    this.host = host;
    this.port = port;
    thread(this::accept);
  }

  int port() {
    return server.getLocalPort();
  }

  /** Closes all connections, and new ones as soon as they're made. */
  synchronized void cut() {
    cut = true;
    sockets.forEach(DatabaseProxy::close);
    sockets.clear();
    notifyAll();
  }

  /** Connections stay open, and new ones can be made, but nothing gets through any more. */
  synchronized void stall() {
    stalled = true;
  }

  /** What was stalled gets through now, if its connection is still there. */
  synchronized void restore() {
    cut = false;
    stalled = false;
    notifyAll();
  }

  /** The next COMMIT reaches the database, but the connection is lost instead of its reply; or all are. */
  synchronized void loseNextCommitReply(boolean cutAfterwards) {
    losing = true;
    lost = false;
    this.cutAfterwards = cutAfterwards;
  }

  synchronized boolean hasLostReply() {
    return lost;
  }

  private static void thread(Runnable body) {
    Thread thread = new Thread(body, "database-proxy");
    thread.setDaemon(true);
    thread.start();
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket client = server.accept();
        Socket database = new Socket(host, port);
        synchronized (this) {
          if (cut) {
            close(client);
            close(database);
            continue;
          }
          sockets.add(client);
          sockets.add(database);
        }
        boolean[] dropReply = new boolean[1];
        thread(() -> copy(client, database, true, dropReply));
        thread(() -> copy(database, client, false, dropReply));
      } catch (IOException e) {
        // Closed
      }
    }
  }

  private void copy(Socket from, Socket to, boolean fromClient, boolean[] dropReply) {
    byte[] buffer = new byte[65536];
    try (from; to) {
      InputStream in = from.getInputStream();
      OutputStream out = to.getOutputStream();
      for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
        synchronized (this) {
          while (stalled && !cut) {
            wait();
          }
          if (fromClient) {
            if (losing && new String(buffer, 0, n, StandardCharsets.ISO_8859_1).contains("COMMIT")) {
              losing = false;
              dropReply[0] = true;
            }
          } else if (dropReply[0]) {
            // The database has answered, so it has committed
            lost = true;
            if (cutAfterwards) {
              cut();
            }
            return;
          }
        }
        out.write(buffer, 0, n);
        out.flush();
      }
    } catch (IOException e) {
      // Closed
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void close(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      // It's closed anyway
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
    restore();
    cut();
  }
}
