package com.terminalia.terminal;

import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.TerminationReason;
import com.terminalia.db.Json;
import com.terminalia.security.AppUser;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * The terminal stream: binary messages are the terminal's bytes, both ways. Text messages are JSON: from the client
 * {@code {"type":"resize","cols":80,"rows":24}} and {@code {"type":"ack","bytes":1234}}, to it {@code
 * {"type":"exit","state":"EXITED","exitCode":0}} and {@code {"type":"inputRoom","bytes":1234}}, which lets it
 * send that much more input.
 */
public final class TerminalWebSocketHandler extends AbstractWebSocketHandler {
  private static final int MAX_MESSAGE_BYTES = 64 * 1024;
  private static final int MAX_SIZE = 1000;

  /** There's no such terminal of this user's, or it ended a while ago. */
  static final CloseStatus NOT_FOUND = new CloseStatus(4404, "No such terminal");
  /** The terminal was opened elsewhere: the client mustn't reconnect, or the two would replace each other forever. */
  static final CloseStatus REPLACED = new CloseStatus(4409, "Opened in another tab");

  /** It can connect again, and then gets the recent output. */
  static final CloseStatus STALLED = new CloseStatus(4408, "The output wasn't acknowledged");

  /** Only for a client that sends more than it was given room for. */
  static final CloseStatus INPUT_FULL = new CloseStatus(4429, "The tool isn't reading its input");

  private static final String CONNECTION = "terminalia.connection";

  private final TerminalManager manager;

  public TerminalWebSocketHandler(TerminalManager manager) {
    this.manager = manager;
  }

  private record Connection(TerminalManager.User user, String terminalId, RunningTerminal.Attachment attachment) {}

  private static final class Client implements TerminalClient {
    private final WebSocketSession session;

    Client(WebSocketSession session) {
      this.session = session;
    }

    private synchronized void send(WebSocketMessage<?> message) throws IOException {
      session.sendMessage(message);
    }

    @Override
    public void output(byte[] data, int length) throws IOException {
      send(new BinaryMessage(data, 0, length, true));
    }

    @Override
    public void inputRoom(int bytes) throws IOException {
      send(new TextMessage(Json.write(Map.of("type", "inputRoom", "bytes", bytes))));
    }

    @Override
    public void ended(TerminalState state, @Nullable TerminationReason reason, @Nullable Integer exitCode)
        throws IOException {
      Map<String, Object> message = new LinkedHashMap<>();
      message.put("type", "exit");
      message.put("state", state.getValue());
      if (reason != null) {
        message.put("terminationReason", reason.getValue());
      }
      if (exitCode != null) {
        message.put("exitCode", exitCode);
      }
      send(new TextMessage(Json.write(message)));
      session.close(CloseStatus.NORMAL);
    }

    @Override
    public void replaced() {
      closeQuietly(session, REPLACED);
    }

    @Override
    public void stalled() {
      closeQuietly(session, STALLED);
    }
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) throws IOException {
    session.setBinaryMessageSizeLimit(MAX_MESSAGE_BYTES);
    session.setTextMessageSizeLimit(1024);
    String id = terminalId(session.getUri());
    TerminalManager.User user =
        AppUser.of(Objects.requireNonNull(session.getPrincipal())).asLauncher(address(session));
    if (id == null) {
      session.close(NOT_FOUND);
      return;
    }
    var attachment = manager.attach(user, id, new Client(session));
    if (attachment.isEmpty()) {
      session.close(NOT_FOUND);
      return;
    }
    session.getAttributes().put(CONNECTION, new Connection(user, id, attachment.get()));
  }

  private static @Nullable String terminalId(@Nullable URI uri) {
    if (uri == null) {
      return null;
    }
    String path = uri.getPath();
    try {
      return UUID.fromString(path.substring(path.lastIndexOf('/') + 1)).toString();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static @Nullable String address(WebSocketSession session) {
    var address = session.getRemoteAddress();
    return address == null || address.getAddress() == null ? null : address.getAddress().getHostAddress();
  }

  private static @Nullable Connection connection(WebSocketSession session) {
    return (Connection) session.getAttributes().get(CONNECTION);
  }

  @Override
  protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) throws IOException {
    Connection connection = connection(session);
    byte[] data = new byte[message.getPayload().remaining()];
    message.getPayload().get(data);
    if (connection != null && !connection.attachment().input(data)) {
      session.close(INPUT_FULL);
    }
  }

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
    Connection connection = connection(session);
    if (connection == null) {
      return;
    }
    JsonNode json;
    try {
      json = Json.MAPPER.readTree(message.getPayload());
    } catch (JacksonException e) {
      session.close(CloseStatus.BAD_DATA);
      return;
    }
    switch (json.path("type").asString("")) {
      case "ack" -> connection.attachment().acknowledge(json.path("bytes").asLong(0));
      case "resize" -> {
        int cols = json.path("cols").asInt(0);
        int rows = json.path("rows").asInt(0);
        if (cols > 0 && rows > 0 && cols <= MAX_SIZE && rows <= MAX_SIZE) {
          connection.attachment().resize(cols, rows);
        }
      }
      default -> session.close(CloseStatus.BAD_DATA);
    }
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    Connection connection = connection(session);
    if (connection != null) {
      connection.attachment().detach();
      manager.detached(connection.user(), connection.terminalId());
    }
  }

  private static void closeQuietly(WebSocketSession session, CloseStatus status) {
    try {
      session.close(status);
    } catch (IOException e) {
      // It's gone, which is what was wanted
    }
  }
}
