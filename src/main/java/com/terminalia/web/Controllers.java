package com.terminalia.web;

import com.terminalia.api.IdentityApi;
import com.terminalia.api.RecordingsApi;
import com.terminalia.api.TerminalsApi;
import com.terminalia.api.ToolsApi;
import com.terminalia.api.model.CommandPart;
import com.terminalia.api.model.CreateTerminalRequest;
import com.terminalia.api.model.CommandPreview;
import com.terminalia.api.model.CurrentUser;
import com.terminalia.api.model.Place;
import com.terminalia.api.model.PreviewArgument;
import com.terminalia.api.model.PreviewRequest;
import com.terminalia.api.model.Recording;
import com.terminalia.api.model.RecordingPage;
import com.terminalia.api.model.RecordingState;
import com.terminalia.api.model.Terminal;
import com.terminalia.api.model.TerminalPage;
import com.terminalia.api.model.TerminalState;
import com.terminalia.api.model.Tool;
import com.terminalia.api.model.ToolList;
import com.terminalia.api.model.ToolParameter;
import com.terminalia.api.model.ToolParameterType;
import com.terminalia.db.Audit;
import com.terminalia.db.Database;
import com.terminalia.db.Page;
import com.terminalia.db.TerminalStore;
import com.terminalia.db.TerminalStore.RecordingRow;
import com.terminalia.db.TerminalStore.TerminalRow;
import com.terminalia.db.ToolStore;
import com.terminalia.recording.RecordingReads;
import com.terminalia.security.AppUser;
import com.terminalia.terminal.TerminalManager;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Masker;
import com.terminalia.tool.Tool.Param;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.DeferredResultProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncUtils;

/**
 * The API, as generated from api/openapi.yaml. The user and the address are read on the request's thread, before
 * anything asynchronous: neither follows a future to other threads.
 */
@RestController
public class Controllers implements IdentityApi, ToolsApi, TerminalsApi, RecordingsApi {
  private final ToolStore tools;
  private final TerminalStore store;
  private final TerminalManager manager;
  private final RecordingReads reads;
  private final Audit audit;
  private final HttpServletRequest request;

  public Controllers(
      ToolStore tools,
      TerminalStore store,
      TerminalManager manager,
      RecordingReads reads,
      Audit audit,
      HttpServletRequest request) {
    this.tools = tools;
    this.store = store;
    this.manager = manager;
    this.reads = reads;
    this.audit = audit;
    this.request = request;
  }

  private static AppUser user() {
    return AppUser.of(java.util.Objects.requireNonNull(SecurityContextHolder.getContext().getAuthentication()));
  }

  private TerminalManager.User launcher() {
    return user().asLauncher(request.getRemoteAddr());
  }

  @Override
  public CompletableFuture<ResponseEntity<CurrentUser>> getCurrentUser() {
    AppUser user = user();
    return CompletableFuture.completedFuture(
        ResponseEntity.ok(
            new CurrentUser(
                user.user().id(),
                user.user().displayName(),
                new ArrayList<>(user.user().roles()),
                user.certExpiresAt().atOffset(ZoneOffset.UTC),
                user.user().downloadRecordings())));
  }

  @Override
  public CompletableFuture<ResponseEntity<ToolList>> listTools() {
    return tools
        .permitted(user().user().id())
        .thenApply(found -> ResponseEntity.ok(new ToolList(found.stream().map(Controllers::tool).toList())));
  }

  private static Place zone(ToolPath path) {
    return new Place(path.zone(), path.zoneName());
  }

  private static @Nullable Place system(ToolPath path) {
    return path.system() == null || path.systemName() == null ? null : new Place(path.system(), path.systemName());
  }

  static Tool tool(ToolAccess access) {
    com.terminalia.tool.Tool tool = access.tool();
    Tool result =
        new Tool(
            tool.id(),
            tool.name(),
            tool.params().stream().map(p -> parameter(p, access.permissions())).toList(),
            tool.recording() != com.terminalia.tool.Tool.Recording.OFF,
            zone(access.path()));
    result.setSystem(system(access.path()));
    result.setDescription(tool.description());
    // Null rather than none, which would say that it's shown but empty
    result.setCommand(null);
    if (tool.showCommand()) {
      result.setCommand(
          CommandResolver.layout(tool).stream()
              .map(
                  shown -> {
                    CommandPart part = new CommandPart();
                    part.setText(shown.text());
                    part.setParameter(shown.param());
                    part.setExecutable(shown.executable());
                    part.setMasked(shown.masked());
                    return part;
                  })
              .toList());
    }
    return result;
  }

  @Override
  public CompletableFuture<ResponseEntity<CommandPreview>> previewCommand(String toolId, PreviewRequest body) {
    Map<String, Object> params = body.getParams();
    return tools
        .permitted(user().user().id(), toolId)
        .thenApply(
            access -> {
              ToolAccess found = access.orElseThrow(() -> ApiException.denied("You may not run this tool"));
              var preview = CommandResolver.preview(found, params == null ? Map.of() : params);
              return ResponseEntity.ok(new CommandPreview(
                      preview.command().stream().map(a -> new PreviewArgument(a.text(), a.masked())).toList(),
                      preview.partial()));
            });
  }

  /** The parameter, narrowed to what at least one of the permissions allows. */
  private static ToolParameter parameter(Param param, List<Map<String, Limit>> permissions) {
    ToolParameter result =
        new ToolParameter(
            param.name(), ToolParameterType.fromValue(param.type().name()), param.required(), param.sensitive());
    result.setLabel(param.label());
    result.setDescription(param.description());
    result.setPattern(param.pattern());
    result.setMaxLength(param.maxLength());
    if (param.sensitive()) {
      // Nothing that could have a value in it. ToolStore doesn't load such tools, but this mustn't rely on that
      result.setType(ToolParameterType.STRING);
      result.setMinLength(Masker.MIN_LENGTH);
      result.setOptional(param.optional());
      result.setIncluded(param.optional() && !param.startsOmitted());
      return result;
    }

    List<Limit> limits = new ArrayList<>();
    boolean unlimited = false;
    for (Map<String, Limit> permission : permissions) {
      Limit limit = permission.get(param.name());
      if (limit == null) {
        unlimited = true;
      } else {
        limits.add(limit);
      }
    }
    // A limited one can't be left out: see CommandResolver
    boolean optional = param.optional() && (unlimited || limits.isEmpty());
    result.setOptional(optional);
    result.setIncluded(optional && !param.startsOmitted());
    result.setRequired(param.required() || (param.optional() && !optional));
    BigDecimal min = param.min();
    BigDecimal max = param.max();
    List<String> values = param.values();
    if (!unlimited && !limits.isEmpty()) {
      if (isNumeric(param) && min != null && max != null) {
        BigDecimal lowest = max;
        BigDecimal highest = min;
        for (Limit limit : limits) {
          BigDecimal from = limit.min();
          BigDecimal to = limit.max();
          if (limit.values() != null) {
            from = limit.values().stream().map(BigDecimal::new).min(Comparator.naturalOrder()).orElse(min);
            to = limit.values().stream().map(BigDecimal::new).max(Comparator.naturalOrder()).orElse(max);
          }
          lowest = lowest.min(from == null ? min : from.max(min));
          highest = highest.max(to == null ? max : to.min(max));
        }
        min = lowest;
        max = highest;
      } else if (limits.stream().allMatch(l -> l.values() != null)) {
        Set<String> allowed = new LinkedHashSet<>();
        limits.forEach(l -> allowed.addAll(l.values() == null ? List.of() : l.values()));
        values = new ArrayList<>(allowed);
        if (param.type() == com.terminalia.tool.Tool.Type.STRING) {
          result.setType(ToolParameterType.ENUM);
        }
      }
    }
    result.setMinimum(min == null ? null : min.toPlainString());
    result.setMaximum(max == null ? null : max.toPlainString());
    result.setAllowedValues(values.isEmpty() ? null : values);
    // Only what the user may choose
    boolean any = unlimited || limits.isEmpty();
    List<String> suggestions =
        param.suggestions().stream().filter(s -> any || limits.stream().anyMatch(l -> l.allows(param, s))).toList();
    result.setSuggestions(suggestions.isEmpty() ? null : suggestions);
    String given = param.defaultValue();
    if (given != null) {
      switch (param.type()) {
        case INTEGER, NUMBER -> result.setDefaultValue(new BigDecimal(given).toPlainString());
        case BOOLEAN -> result.setDefaultValue(Boolean.parseBoolean(given));
        default -> result.setDefaultValue(given);
      }
    }
    return result;
  }

  private static boolean isNumeric(Param param) {
    return param.type() == com.terminalia.tool.Tool.Type.INTEGER || param.type() == com.terminalia.tool.Tool.Type.NUMBER;
  }

  @Override
  public CompletableFuture<ResponseEntity<Terminal>> createTerminal(CreateTerminalRequest body) {
    Map<String, Object> params = body.getParams();
    return manager
        .launch(
            launcher(), body.getToolId(), params == null ? Map.of() : params, body.getSize().getCols(),
            body.getSize().getRows())
        .thenApply(
            t -> ResponseEntity.created(URI.create("/api/v1/terminals/" + t.id())).body(terminal(t)));
  }

  @Override
  public CompletableFuture<ResponseEntity<Terminal>> getTerminal(UUID terminalId) {
    return manager.get(launcher(), terminalId.toString()).thenApply(t -> ResponseEntity.ok(terminal(t)));
  }

  @Override
  public CompletableFuture<ResponseEntity<Terminal>> terminateTerminal(UUID terminalId) {
    return manager
        .terminate(launcher(), terminalId.toString())
        .thenApply(t -> ResponseEntity.accepted().body(terminal(t)));
  }

  @Override
  public CompletableFuture<ResponseEntity<TerminalPage>> listTerminals(
      @Nullable List<TerminalState> state, @Nullable String cursor, Integer limit) {
    return manager
        .list(launcher(), state == null ? Set.of() : Set.copyOf(state), Page.Cursor.parse(cursor), limit)
        .thenApply(
            page -> {
              TerminalPage result = new TerminalPage(page.items().stream().map(Controllers::terminal).toList());
              result.setNextCursor(page.next());
              return ResponseEntity.ok(result);
            });
  }

  private static Terminal terminal(TerminalRow row) {
    Terminal result =
        new Terminal(
            UUID.fromString(row.id()), row.toolId(), row.toolName(), zone(row.path()), row.state(),
            Database.utc(row.createdAt()));
    result.setSystem(system(row.path()));
    LocalDateTime endedAt = row.endedAt();
    result.setEndedAt(endedAt == null ? null : Database.utc(endedAt));
    result.setExitCode(row.exitCode());
    result.setTerminationReason(row.reason());
    String recordingId = row.recordingId();
    result.setRecordingId(recordingId == null ? null : UUID.fromString(recordingId));
    result.setRecorded(row.recorded());
    return result;
  }

  @Override
  public CompletableFuture<ResponseEntity<RecordingPage>> listRecordings(
      @Nullable String toolId,
      @Nullable String userId,
      @Nullable OffsetDateTime startedAfter,
      @Nullable OffsetDateTime startedBefore,
      @Nullable String cursor,
      Integer limit) {
    AppUser user = user();
    String own = user.user().id();
    if (!user.user().viewRecordings() && userId != null && !userId.equals(own)) {
      return CompletableFuture.completedFuture(ResponseEntity.ok(new RecordingPage(List.of())));
    }
    return store
        .recordings(
            user.user().viewRecordings() ? userId : own,
            toolId,
            startedAfter == null ? null : Database.utc(startedAfter.toInstant()),
            startedBefore == null ? null : Database.utc(startedBefore.toInstant()),
            Page.Cursor.parse(cursor),
            limit)
        .thenApply(
            page -> {
              RecordingPage result = new RecordingPage(page.items().stream().map(Controllers::recording).toList());
              result.setNextCursor(page.next());
              return ResponseEntity.ok(result);
            });
  }

  private static Recording recording(RecordingRow row) {
    Recording result =
        new Recording(
            UUID.fromString(row.id()), UUID.fromString(row.terminalId()), row.toolId(), row.toolName(),
            zone(row.path()), row.userId(), row.state(), Database.utc(row.startedAt()),
            row.inputRecorded(), Database.utc(row.expiresAt()));
    result.setSystem(system(row.path()));
    result.setProblem(row.problem());
    result.setSizeBytes(row.sizeBytes());
    result.setDurationMillis(row.durationMillis());
    return result;
  }

  private static boolean mayView(AppUser user, RecordingRow recording) {
    return user.user().viewRecordings() || recording.userId().equals(user.user().id());
  }

  @Override
  public CompletableFuture<ResponseEntity<Recording>> getRecording(UUID recordingId) {
    AppUser user = user();
    return store
        .recording(recordingId.toString())
        .thenApply(
            found ->
                ResponseEntity.ok(
                    recording(found.filter(row -> mayView(user, row)).orElseThrow(ApiException::notFound))));
  }

  @Override
  public CompletableFuture<ResponseEntity<Resource>> getRecordingContent(UUID recordingId) {
    return content(recordingId, Audit.Type.VIEW_RECORDING);
  }

  @Override
  public CompletableFuture<ResponseEntity<Resource>> downloadRecording(UUID recordingId) {
    return content(recordingId, Audit.Type.DOWNLOAD_RECORDING);
  }

  /** Closed however the request ends: also if it times out, or its client goes, before the recording is open. */
  private RecordingReads.Read readForRequest() {
    RecordingReads.Read read = reads.forRequest();
    WebAsyncUtils.getAsyncManager(request)
        .registerDeferredResultInterceptor(
            read,
            new DeferredResultProcessingInterceptor() {
              @Override
              public <T> boolean handleTimeout(NativeWebRequest late, DeferredResult<T> result) {
                result.setErrorResult(
                    new ApiException(
                        HttpStatus.SERVICE_UNAVAILABLE, "unreadable", "The recording can't be read at the moment"));
                return false;
              }

              @Override
              public <T> void afterCompletion(NativeWebRequest over, DeferredResult<T> result) {
                read.close();
              }
            });
    return read;
  }

  private CompletableFuture<ResponseEntity<Resource>> content(UUID recordingId, Audit.Type purpose) {
    AppUser user = user();
    Audit.Actor actor = user.actor(request.getRemoteAddr());
    String id = recordingId.toString();
    RecordingReads.Read read = readForRequest();
    return store
        .recording(id)
        .thenCompose(
            found -> {
              RecordingRow row = found.orElse(null);
              if (row == null || !mayView(user, row)) {
                // The user is told the same in both cases, but the audit log has what it was about
                audit.record(
                    new Audit.Event(
                        purpose, Audit.Outcome.DENIED, actor, row == null ? null : row.terminalId(),
                        row == null ? null : row.toolId(), id));
                throw ApiException.notFound();
              }
              boolean download = purpose == Audit.Type.DOWNLOAD_RECORDING;
              if (download && !user.user().downloadRecordings()) {
                audit.record(
                    new Audit.Event(purpose, Audit.Outcome.DENIED, actor, row.terminalId(), row.toolId(), id));
                throw ApiException.denied("You have no permission to download recordings");
              }
              if (row.state() == RecordingState.UNREADABLE) {
                throw new ApiException(HttpStatus.CONFLICT, "unreadable", "The recording can't be read at the moment");
              }
              Long size = row.sizeBytes();
              if (row.state() == RecordingState.RECORDING || size == null) {
                throw new ApiException(HttpStatus.CONFLICT, "still_recording", "The terminal is still being recorded");
              }
              if (row.state() == RecordingState.FAILED) {
                throw new ApiException(HttpStatus.CONFLICT, "nothing_recorded", "Nothing was recorded");
              }
              audit.record(
                  new Audit.Event(purpose, Audit.Outcome.ALLOWED, actor, row.terminalId(), row.toolId(), id));
              ResponseEntity.BodyBuilder response =
                  ResponseEntity.ok().contentType(MediaType.parseMediaType("application/x-asciicast"));
              if (download) {
                response.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"recording-" + id + ".cast\"");
              }
              return read.open(id, size).thenApply(in -> response.body(new InputStreamResource(in)));
            });
  }
}
