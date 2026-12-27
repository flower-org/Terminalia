package com.terminalia.web;

import com.terminalia.api.AdminApi;
import com.terminalia.api.model.LaunchAccess;
import com.terminalia.api.model.LaunchOutcome;
import com.terminalia.api.model.LaunchSource;
import com.terminalia.api.model.ParameterLimit;
import com.terminalia.api.model.PeopleList;
import com.terminalia.api.model.Person;
import com.terminalia.api.model.PersonAccess;
import com.terminalia.api.model.Place;
import com.terminalia.api.model.RecordingAccess;
import com.terminalia.api.model.RecordingLevel;
import com.terminalia.api.model.RecordingSource;
import com.terminalia.api.model.RecoveryAdmin;
import com.terminalia.api.model.Scope;
import com.terminalia.api.model.ScopeKind;
import com.terminalia.api.model.ToolRecordingSetting;
import com.terminalia.db.EffectiveAccess;
import com.terminalia.db.People;
import com.terminalia.security.AppUser;
import com.terminalia.tool.Access;
import com.terminalia.tool.ToolPath;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Admin API, for installation admins only. The caller is looked up on every request, so whoever is no longer an
 * admin is refused from their next one. Nothing here writes.
 */
@RestController
public class AdminControllers implements AdminApi {
  private final People people;

  public AdminControllers(People people) {
    this.people = people;
  }

  /** Before anything else, so that others learn nothing, not even whether someone exists. */
  private static void requireAdmin() {
    AppUser user = AppUser.of(Objects.requireNonNull(SecurityContextHolder.getContext().getAuthentication()));
    if (!user.user().admin()) {
      throw ApiException.denied("Only admins may do this");
    }
  }

  @Override
  public CompletableFuture<ResponseEntity<PeopleList>> listPeople() {
    requireAdmin();
    return people
        .list()
        .thenApply(
            listing -> {
              PeopleList list =
                  new PeopleList(
                      listing.revision().toString(), listing.people().stream().map(AdminControllers::person).toList());
              if (listing.recoveryIdentity() != null) {
                list.setRecoveryAdmin(new RecoveryAdmin(listing.recoveryIdentity(), listing.recoveryStored()));
              }
              return ResponseEntity.ok(list);
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<PersonAccess>> getPersonAccess(String userId) {
    requireAdmin();
    return people
        .person(userId)
        .thenApply(
            found -> {
              People.Details details = found.orElseThrow(ApiException::notFound);
              return ResponseEntity.ok(access(details));
            });
  }

  static PersonAccess access(People.Details details) {
    EffectiveAccess.Details access = details.access();
    return new PersonAccess(
        details.revision().toString(), person(access.person()),
        access.launches().stream().map(AdminControllers::launch).toList(),
        access.recordings().stream().map(AdminControllers::recordings).toList());
  }

  private static Person person(EffectiveAccess.Person p) {
    return new Person(
        p.id(), p.certIdentity(), p.displayName(), p.enabled(), p.signsIn(), p.roles(), p.admin(), p.recoveryAdmin(),
        p.adminRoles(), p.manageTerminals(), p.manageRoles());
  }

  private static Scope scope(EffectiveAccess.Scope s) {
    Scope scope = new Scope(ScopeKind.fromValue(s.kind().name()), s.id(), s.name(), s.retired());
    scope.setZone(s.zone());
    scope.setSystem(s.system());
    return scope;
  }

  private static @Nullable Scope scopeOrNull(EffectiveAccess.@Nullable Scope s) {
    return s == null ? null : scope(s);
  }

  private static LaunchAccess launch(EffectiveAccess.Launch l) {
    LaunchAccess launch =
        new LaunchAccess(
            scope(l.tool()), new Place(l.path().zone(), l.path().zoneName()), l.allowed(), l.unlimited(), l.problems(),
            l.sources().stream().map(AdminControllers::source).toList());
    launch.setSystem(system(l.path()));
    if (l.ownPermission() != null) {
      launch.setOwnPermission(LaunchAccess.OwnPermissionEnum.fromValue(l.ownPermission().name()));
    }
    return launch;
  }

  private static @Nullable Place system(ToolPath path) {
    return path.system() == null ? null : new Place(path.system(), Objects.requireNonNullElse(path.systemName(), ""));
  }

  private static LaunchSource source(EffectiveAccess.LaunchSource s) {
    LaunchSource source = new LaunchSource(s.role(), LaunchOutcome.fromValue(s.outcome().name()), scope(s.scope()));
    source.setLimits(s.limits() == null ? null : s.limits().stream().map(AdminControllers::limit).toList());
    source.setOverrides(scopeOrNull(s.overrides()));
    source.setProblem(s.problem());
    return source;
  }

  private static ParameterLimit limit(EffectiveAccess.ShownLimit l) {
    ParameterLimit limit = new ParameterLimit(l.parameter(), l.hidden());
    // The model starts with an empty list, which would say that no value is allowed
    limit.setValues(null);
    if (!l.hidden()) {
      limit.setValues(l.values());
      limit.setMin(plain(l.min()));
      limit.setMax(plain(l.max()));
    }
    return limit;
  }

  private static @Nullable String plain(@Nullable BigDecimal number) {
    return number == null ? null : number.toPlainString();
  }

  private static RecordingAccess recordings(EffectiveAccess.Recordings r) {
    RecordingAccess access =
        new RecordingAccess(
            scope(r.scope()), level(r.own()), level(r.others()), r.ownSources().stream().map(AdminControllers::source).toList(),
            r.othersSources().stream().map(AdminControllers::source).toList(),
            r.settings().stream().map(AdminControllers::setting).toList());
    if (r.path() != null) {
      access.setZone(new Place(r.path().zone(), r.path().zoneName()));
      access.setSystem(system(r.path()));
    }
    return access;
  }

  private static RecordingSource source(EffectiveAccess.RecordingSource s) {
    RecordingSource source = new RecordingSource(scope(s.scope()), level(s.level()));
    source.setRole(s.role());
    source.setOverrides(scopeOrNull(s.overrides()));
    return source;
  }

  private static ToolRecordingSetting setting(EffectiveAccess.ToolSetting s) {
    ToolRecordingSetting setting = new ToolRecordingSetting(s.role());
    setting.setOwn(s.own() == null ? null : level(s.own()));
    setting.setOthers(s.others() == null ? null : level(s.others()));
    return setting;
  }

  private static RecordingLevel level(Access.Level level) {
    return RecordingLevel.fromValue(level.name());
  }

  /** For tests: what's sent for these people. */
  static List<Person> people(List<EffectiveAccess.Person> people) {
    return people.stream().map(AdminControllers::person).toList();
  }
}
