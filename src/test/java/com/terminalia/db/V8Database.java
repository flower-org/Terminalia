package com.terminalia.db;

import com.terminalia.tool.Access;
import com.terminalia.tool.CommandResolver;
import com.terminalia.tool.ImportFile;
import com.terminalia.tool.Limit;
import com.terminalia.tool.Tool;
import com.terminalia.tool.ToolAccess;
import com.terminalia.tool.ToolPath;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Databases of version 8, as it wrote them, for the upgrade's tests, and what the upgrade must keep of them: who may
 * launch what, with which limits; what each user may do with each recording; and the history.
 */
public final class V8Database {
  private V8Database() {}

  /** The tables of version 8, as its committed schema had them, in an empty database. */
  public static void createTables(Database database) throws IOException {
    String schema;
    try (InputStream in = V8Database.class.getResourceAsStream("terminalia-schema-v8.sql")) {
      schema = new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
    }
    for (String statement : schema.replaceAll("(?m)^\\s*--.*$", "").split(";", -1)) {
      if (!statement.isBlank()) {
        database.unretried(c -> c.query(statement).execute()).join();
      }
    }
  }

  /** What the file of format 1 has, written as version 8 wrote it. */
  public static void write(Database database, String yaml) {
    write(database, Snapshot.EMPTY.replacedBy(ImportFile.parse(yaml)));
  }

  static void write(Database database, Snapshot v8) {
    database.transaction(db -> write(db, v8)).join();
  }

  private static Future<Void> write(SqlClient db, Snapshot v8) {
    var now = Database.utc(Instant.now());
    Future<?> done = Future.succeededFuture();
    for (Snapshot.Role role : v8.roles().values()) {
      done = done.compose(x -> run(db, "INSERT INTO roles (id, description, manage_terminals, admin) VALUES (?, ?, ?, ?)",
          role.id(), role.description(), role.manageTerminals(), role.admin()));
    }
    for (Snapshot.User user : v8.users().values()) {
      done = done.compose(x -> run(db,
          "INSERT INTO users (id, cert_identity, display_name, enabled, created_at) VALUES (?, ?, ?, ?, ?)",
          user.id(), user.certIdentity(), user.displayName(), user.enabled(), now));
      for (String role : user.roles()) {
        done = done.compose(x -> run(db, "INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user.id(), role));
      }
    }
    // Parents first
    List<Snapshot.Scope> scopes = new ArrayList<>(v8.scopes().values());
    scopes.sort(Comparator.comparingInt(scope -> depth(v8, scope)));
    for (Snapshot.Scope s : scopes) {
      done = done.compose(x -> run(db,
          "INSERT INTO scopes (id, kind, parent_id, name, retired, recording_optional, own_replay)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?)",
          s.id(), s.kind(), s.parent(), s.name(), s.retired(), s.recordingOptional(), s.ownReplay()));
    }
    for (Snapshot.StoredTool tool : v8.tools().values()) {
      done = done.compose(x -> run(db,
              "INSERT INTO tool_versions (tool_id, version, definition, created_at) VALUES (?, ?, ?, ?)",
              tool.id(), tool.version(), tool.definition(), now))
          .compose(x -> run(db, "INSERT INTO tools (id, scope_id, version, updated_at) VALUES (?, ?, ?, ?)",
              tool.id(), tool.scope(), tool.version(), now));
    }
    for (Snapshot.Permission p : v8.permissions()) {
      done = done.compose(x -> run(db,
          "INSERT INTO role_permissions (role_id, scope_id, launch, limits, own_recordings, others_recordings)"
              + " VALUES (?, ?, ?, ?, ?, ?)",
          p.role(), p.scope(), p.launch(), p.limits(), p.own(), p.others()));
    }
    return done.mapEmpty();
  }

  private static int depth(Snapshot snapshot, Snapshot.Scope scope) {
    int depth = 0;
    for (String parent = scope.parent(); parent != null;
        parent = Objects.requireNonNull(snapshot.scopes().get(parent)).parent()) {
      depth++;
    }
    return depth;
  }

  static Future<?> run(SqlClient db, String sql, @Nullable Object... values) {
    return db.preparedQuery(sql).execute(Tuple.from(values));
  }

  /**
   * Who may launch what, as version 8 decided it, read from a database of version 8: by certificate identity, then by
   * tool, the sets of limits a launch must fit one of; {@code {}} if any launch will do. Only tools someone may launch.
   */
  public static Map<String, Map<String, Set<String>>> launchesBefore(Database database) {
    return launches(database.transaction(db -> Snapshot.read(db, Snapshot.Layout.V8)).join());
  }

  static Map<String, Map<String, Set<String>>> launches(Snapshot v8) {
    Map<String, Map<String, Set<String>>> launches = new TreeMap<>();
    for (Snapshot.User user : v8.users().values()) {
      Access access = v8.access(user.roles());
      Map<String, Set<String>> theirs = new TreeMap<>();
      for (String id : v8.tools().keySet()) {
        Tool tool = v8.tool(id);
        ToolPath path = v8.path(id);
        if (tool == null || path == null) {
          continue;
        }
        Set<String> limits = new TreeSet<>();
        access.launches(tool, path).permissions().forEach(each -> limits.add(limits(each)));
        if (!limits.isEmpty()) {
          theirs.put(id, normalized(limits));
        }
      }
      launches.put(user.certIdentity(), theirs);
    }
    return launches;
  }

  /**
   * The same, as the gateway of version 9 has it now: through the tools it offers, where a variant's limits count for
   * its base. Read with {@link ToolStore}, as each launch is.
   */
  public static Map<String, Map<String, Set<String>>> launchesAfter(Database database) {
    Map<String, String> variantOf = new HashMap<>();
    rows(database, "SELECT id, variant_of FROM tools WHERE variant_of IS NOT NULL")
        .forEach(row -> variantOf.put(row.get(0), row.get(1)));
    ToolStore store = new ToolStore(database);
    Map<String, Map<String, Set<String>>> launches = new TreeMap<>();
    for (List<String> user : rows(database, "SELECT id, cert_identity FROM users")) {
      Map<String, Set<String>> theirs = new TreeMap<>();
      for (ToolAccess access : store.permitted(user.get(0)).join()) {
        String id = access.tool().id();
        theirs.computeIfAbsent(variantOf.getOrDefault(id, id), base -> new TreeSet<>())
            .add(limits(CommandResolver.limits(access.tool())));
      }
      theirs.replaceAll((tool, limits) -> normalized(limits));
      launches.put(user.get(1), theirs);
    }
    return launches;
  }

  private static String limits(Map<String, Limit> limits) {
    return new TreeMap<>(limits).toString();
  }

  /** Any launch: then no limits count. */
  private static Set<String> normalized(Set<String> limits) {
    return limits.contains("{}") ? Set.of("{}") : Set.copyOf(new TreeSet<>(limits));
  }

  /**
   * What each user may do with each recording, as the gateway's list of recordings says: by certificate identity and
   * recording. Reads only what both versions have.
   */
  public static Map<String, String> recordingLevels(Database database) {
    List<List<String>> recordings = rows(database, "SELECT id, user_id, tool_id, parent_id FROM recordings");
    ToolStore store = new ToolStore(database);
    Map<String, String> levels = new TreeMap<>();
    for (List<String> user : rows(database, "SELECT id, cert_identity FROM users")) {
      Access access = store.recordingAccess(user.get(0)).join();
      for (List<String> recording : recordings) {
        Access.Level level = access.recordings(recording.get(1).equals(user.get(0)), recording.get(2), recording.get(3));
        levels.put(user.get(1) + " " + recording.get(0), level.name());
      }
    }
    return levels;
  }

  /**
   * What the upgrade must leave as it was: the history of the configuration, tool versions, terminals, recordings and the
   * audit, without what the upgrade adds itself: its revision, its audit entry, and its variants' tool versions.
   *
   * @param upgraded whether the tables are of version 9, where variants are known
   */
  public static List<String> history(Database database, boolean upgraded) {
    List<String> history = new ArrayList<>();
    for (String sql :
        List.of(
            "SELECT 'revision', revision, revision_id, changed_at, source, user_id FROM configuration_revisions"
                + " WHERE source <> 'UPGRADE' ORDER BY revision",
            "SELECT 'change', c.revision, c.kind, c.item_id, c.details FROM configuration_changes c"
                + " JOIN configuration_revisions r ON r.revision = c.revision WHERE r.source <> 'UPGRADE'"
                + " ORDER BY c.revision, c.kind, c.item_id",
            "SELECT 'edited', admin_edited FROM configuration",
            "SELECT 'version', tool_id, version, definition, created_at FROM tool_versions"
                + (upgraded ? " WHERE tool_id NOT IN (SELECT id FROM tools WHERE variant_of IS NOT NULL)" : "")
                + " ORDER BY tool_id, version",
            "SELECT 'terminal', id, user_id, tool_id, parent_id, zone_name, system_name, tool_name, tool_version, backend,"
                + " host, command, state, termination_reason, exit_code, recording_required, recorded, created_at,"
                + " ended_at FROM terminals ORDER BY id",
            "SELECT 'recording', id, user_id, tool_id, parent_id, terminal_id, input_recorded, state, problem, size_bytes,"
                + " duration_millis, started_at, expires_at, deleted_at, deleted_by, file_deleted_at FROM recordings"
                + " ORDER BY id",
            "SELECT 'audit', id, occurred_at, event_type, outcome, user_id, cert_serial, source_address, terminal_id,"
                + " tool_id, details FROM audit_events WHERE event_type <> 'UPGRADE' ORDER BY id")) {
      rows(database, sql).forEach(row -> history.add(String.join(" | ", row)));
    }
    return history;
  }

  /** Each row's values as text, null as "NULL". */
  static List<List<String>> rows(Database database, String sql) {
    List<List<String>> rows = new ArrayList<>();
    database.read(c -> c.query(sql).execute()).join().forEach(row -> rows.add(values(row)));
    return rows;
  }

  private static List<String> values(Row row) {
    List<String> values = new ArrayList<>();
    for (int i = 0; i < row.size(); i++) {
      values.add(String.valueOf(row.getValue(i)));
    }
    return values;
  }
}
