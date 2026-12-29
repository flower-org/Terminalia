package com.terminalia.web;

import com.terminalia.TerminaliaProperties;
import com.terminalia.api.AdminApi;
import com.terminalia.api.model.AdminPreview;
import com.terminalia.api.model.AdminProblem;
import com.terminalia.api.model.AdminSaved;
import com.terminalia.api.model.Confirmed;
import com.terminalia.api.model.Impact;
import com.terminalia.api.model.LastChange;
import com.terminalia.api.model.PersonChange;
import com.terminalia.api.model.RoleChoice;
import com.terminalia.db.AdminWriter;
import com.terminalia.db.Audit;
import com.terminalia.db.Configuration.Revision;
import com.terminalia.db.PersonEdit;
import com.terminalia.db.RoleEdit;
import com.terminalia.db.RoleRemoval;
import com.terminalia.db.RoleView;
import com.terminalia.api.model.LaunchChange;
import com.terminalia.api.model.LaunchChangeReason;
import com.terminalia.api.model.LaunchDecision;
import com.terminalia.api.model.LaunchTier;
import com.terminalia.api.model.PersonLaunchChanges;
import com.terminalia.api.model.VariantOf;
import com.terminalia.api.model.LostRecordings;
import com.terminalia.api.model.MemberLoss;
import com.terminalia.api.model.RoleChange;
import com.terminalia.api.model.RoleDetails;
import com.terminalia.api.model.RoleList;
import com.terminalia.api.model.RoleMember;
import com.terminalia.api.model.RoleRemovalImpact;
import com.terminalia.api.model.RoleSetting;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import com.terminalia.api.model.LaunchAccess;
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
 * admin is refused from their next one. Changes go through {@link AdminWriter}, which checks that again.
 */
@RestController
public class AdminControllers implements AdminApi {
  static final String READ_ONLY =
      "Read-only: the configuration can only be changed by import (terminalia.admin.read-only)";

  private final People people;
  private final AdminWriter writer;
  private final Audit audit;
  private final boolean readOnly;
  private final HttpServletRequest request;

  public AdminControllers(
      People people, AdminWriter writer, Audit audit, TerminaliaProperties config, HttpServletRequest request) {
    this.people = people;
    this.writer = writer;
    this.audit = audit;
    this.readOnly = config.admin().readOnly();
    this.request = request;
  }

  private static AppUser user() {
    return AppUser.of(Objects.requireNonNull(SecurityContextHolder.getContext().getAuthentication()));
  }

  /** Before anything else, so that others learn nothing, not even whether someone exists. */
  private static void requireAdmin() {
    if (!user().user().admin()) {
      throw ApiException.denied("Only admins may do this");
    }
  }

  /**
   * Before anything else, as {@link #requireAdmin}, and also when the pages are read-only. A save that's refused so is
   * written to the audit log on its own: it's refused also if that fails.
   *
   * @param save what's saved, for the audit log, or null for a preview, which isn't logged
   */
  private AdminWriter.Caller writer(@Nullable String save) {
    AppUser user = user();
    Audit.Actor actor = user.actor(request.getRemoteAddr());
    String refused = !user.user().admin() ? "Only admins may do this" : readOnly ? READ_ONLY : null;
    if (refused != null) {
      if (save != null) {
        audit.record(new Audit.Event(Audit.Type.CONFIGURE, Audit.Outcome.DENIED, actor, null, null, save));
      }
      throw ApiException.denied(refused);
    }
    return new AdminWriter.Caller(user.user().id(), actor);
  }

  private static Revision revision(PersonChange change) {
    return revision(change.getRevision());
  }

  private static Revision revision(String revision) {
    return Revision.parse(revision)
        .orElseThrow(
            () ->
                ApiException.invalidParameters(
                    List.of(new ApiException.Field("revision", "isn't a revision, such as 13-<UUID>"))));
  }

  private static AdminWriter.Confirmed confirmed(PersonChange change) {
    return confirmed(change.getConfirmed());
  }

  private static AdminWriter.Confirmed confirmed(@Nullable Confirmed c) {
    return c == null
        ? AdminWriter.Confirmed.NOTHING
        : new AdminWriter.Confirmed(
            Boolean.TRUE.equals(c.getAdmin()), Boolean.TRUE.equals(c.getDisable()),
            Math.max(0, Objects.requireNonNullElse(c.getRecordings(), 0)), Boolean.TRUE.equals(c.getRemoval()));
  }

  private static PersonEdit change(String userId, PersonChange change) {
    if (change.getCertIdentity() != null) {
      throw ApiException.invalidParameters(
          List.of(new ApiException.Field("certIdentity", "can't be changed: add someone with the new one instead")));
    }
    return PersonEdit.change(userId, change.getDisplayName(), change.getEnabled(), change.getRoles());
  }

  private static PersonEdit add(PersonChange change) {
    return PersonEdit.add(
        Objects.requireNonNullElse(change.getCertIdentity(), ""), change.getDisplayName(), change.getEnabled(),
        change.getRoles());
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminPreview>> previewPerson(PersonChange change) {
    AdminWriter.Caller caller = writer(null);
    return writer.preview(caller, revision(change), add(change))
        .handle(
            (preview, error) -> {
              refused(error, null);
              return ResponseEntity.ok(preview(Objects.requireNonNull(preview)));
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminPreview>> previewPersonChange(String userId, PersonChange change) {
    AdminWriter.Caller caller = writer(null);
    return writer.preview(caller, revision(change), change(userId, change))
        .handle(
            (preview, error) -> {
              refused(error, null);
              return ResponseEntity.ok(preview(Objects.requireNonNull(preview)));
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminSaved>> addPerson(PersonChange change) {
    String save = "Add user " + change.getCertIdentity();
    AdminWriter.Caller caller = writer(save);
    return writer.save(caller, revision(change), add(change), confirmed(change))
        .handle(
            (saved, error) -> {
              refused(error, new Refusal(caller, save));
              return ResponseEntity.ok(saved(Objects.requireNonNull(saved)));
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminSaved>> changePerson(String userId, PersonChange change) {
    String save = "Change user " + userId;
    AdminWriter.Caller caller = writer(save);
    return writer.save(caller, revision(change), change(userId, change), confirmed(change))
        .handle(
            (saved, error) -> {
              refused(error, new Refusal(caller, save));
              return ResponseEntity.ok(saved(Objects.requireNonNull(saved)));
            });
  }

  private static RoleEdit roleChange(String roleId, RoleChange change) {
    if (change.getId() != null && !change.getId().equals(roleId)) {
      throw ApiException.invalidParameters(
          List.of(new ApiException.Field("id", "can't be changed: add a role with the new one instead")));
    }
    return RoleEdit.change(roleId, change.getDescription(), change.getManageTerminals(), change.getAdmin());
  }

  private static RoleEdit roleAdd(RoleChange change) {
    return RoleEdit.add(
        Objects.requireNonNullElse(change.getId(), ""), change.getDescription(), change.getManageTerminals(),
        change.getAdmin());
  }

  /** Who may save is checked first, before anything of the change: {@code edit} may refuse it as invalid. */
  private CompletableFuture<ResponseEntity<AdminPreview>> previewed(
      String revision, Supplier<AdminWriter.Edit> edit) {
    AdminWriter.Caller caller = writer(null);
    return writer.preview(caller, revision(revision), edit.get())
        .handle(
            (preview, error) -> {
              refused(error, null);
              return ResponseEntity.ok(preview(Objects.requireNonNull(preview)));
            });
  }

  private CompletableFuture<ResponseEntity<AdminSaved>> saved(
      String save, String revision, Supplier<AdminWriter.Edit> edit, @Nullable Confirmed confirmed) {
    AdminWriter.Caller caller = writer(save);
    return writer.save(caller, revision(revision), edit.get(), confirmed(confirmed))
        .handle(
            (saved, error) -> {
              refused(error, new Refusal(caller, save));
              return ResponseEntity.ok(saved(Objects.requireNonNull(saved)));
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminPreview>> previewRole(RoleChange change) {
    return previewed(change.getRevision(), () -> roleAdd(change));
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminPreview>> previewRoleChange(String roleId, RoleChange change) {
    return previewed(change.getRevision(), () -> roleChange(roleId, change));
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminPreview>> previewRoleRemoval(
      String roleId, com.terminalia.api.model.RoleRemoval removal) {
    return previewed(removal.getRevision(), () -> new RoleRemoval(roleId));
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminSaved>> addRole(RoleChange change) {
    return saved("Add role " + change.getId(), change.getRevision(), () -> roleAdd(change), change.getConfirmed());
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminSaved>> changeRole(String roleId, RoleChange change) {
    return saved("Change role " + roleId, change.getRevision(), () -> roleChange(roleId, change), change.getConfirmed());
  }

  @Override
  public CompletableFuture<ResponseEntity<AdminSaved>> removeRole(
      String roleId, com.terminalia.api.model.RoleRemoval removal) {
    return saved("Remove role " + roleId, removal.getRevision(), () -> new RoleRemoval(roleId), removal.getConfirmed());
  }

  /** Of a save, to log it if the writer finds the caller is no longer an admin. */
  private record Refusal(AdminWriter.Caller caller, String save) {}

  /**
   * Throws what the API reports for the error, if there is one.
   *
   * @param save null for a preview
   */
  private void refused(@Nullable Throwable error, @Nullable Refusal save) {
    if (error == null) {
      return;
    }
    Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    if (cause instanceof AdminWriter.Denied) {
      if (save != null) {
        audit.record(
            new Audit.Event(Audit.Type.CONFIGURE, Audit.Outcome.DENIED, save.caller().actor(), null, null, save.save()));
      }
      throw ApiException.denied("Only admins may do this");
    }
    if (cause instanceof AdminWriter.NotFound) {
      throw ApiException.notFound();
    }
    if (cause instanceof AdminWriter.Invalid invalid) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_change", String.valueOf(invalid.getMessage()));
    }
    if (cause instanceof AdminWriter.Conflict conflict) {
      throw conflict(HttpStatus.CONFLICT, "revision_conflict", String.valueOf(conflict.getMessage()), conflict.current());
    }
    if (cause instanceof AdminWriter.Taken taken) {
      throw conflict(HttpStatus.CONFLICT, "identity_taken", String.valueOf(taken.getMessage()), taken.current());
    }
    if (cause instanceof AdminWriter.RoleTaken taken) {
      throw conflict(HttpStatus.CONFLICT, "role_taken", String.valueOf(taken.getMessage()), taken.current());
    }
    if (cause instanceof AdminWriter.ConfirmationNeeded needed) {
      AdminProblemException e =
          conflict(HttpStatus.CONFLICT, "confirmation_needed", String.valueOf(needed.getMessage()), needed.preview().revision());
      e.problem().setPreview(preview(needed.preview()));
      throw e;
    }
    if (cause instanceof RuntimeException e) {
      throw e;
    }
    throw new CompletionException(cause);
  }

  private static AdminProblemException conflict(HttpStatus status, String code, String detail, Revision current) {
    AdminProblem problem = new AdminProblem(status.getReasonPhrase(), status.value(), code);
    problem.setDetail(detail);
    problem.setCurrentRevision(current.toString());
    return new AdminProblemException(status, problem);
  }

  static AdminPreview preview(AdminWriter.Preview p) {
    AdminWriter.Impact i = p.impact();
    Impact impact =
        new Impact(
            i.needs().stream().map(n -> Impact.NeedsEnum.fromValue(n.name())).toList(), i.newAdmins(), i.lostAdmins(),
            i.ownAdminLost(), i.disabled(), i.runningTerminals(), i.exposure(), i.exposureCapped(), i.gainedManage(),
            i.lostManage(),
            i.launches().stream()
                .map(l -> new PersonLaunchChanges(
                    l.certIdentity(), l.changes().stream().map(AdminControllers::change).toList()))
                .toList());
    if (!i.you().isEmpty()) {
      impact.setYou(i.you());
    }
    RoleView.Removal removal = i.removal();
    if (removal != null) {
      impact.setRemoval(
          new RoleRemovalImpact(
              removal.role(), removal.members().stream().map(AdminControllers::member).toList(),
              removal.settings().stream().map(AdminControllers::setting).toList(),
              removal.losses().stream().map(AdminControllers::loss).toList()));
    }
    return new AdminPreview(p.revision().toString(), p.changed(), impact);
  }

  private static RoleMember member(RoleView.Member m) {
    return new RoleMember(m.id(), m.certIdentity(), m.displayName(), m.signsIn());
  }

  private static RoleSetting setting(RoleView.Setting s) {
    RoleSetting setting = new RoleSetting(scope(s.scope()), s.retired());
    if (s.launch() != null) {
      setting.setLaunch(LaunchDecision.fromValue(s.launch().name()));
    }
    setting.setOwn(s.own() == null ? null : level(s.own()));
    setting.setOthers(s.others() == null ? null : level(s.others()));
    setting.setProblem(s.problem());
    return setting;
  }

  private static MemberLoss loss(RoleView.Loss l) {
    return new MemberLoss(
        member(l.member()), l.otherRoles(), l.admin(), l.manageTerminals(),
        l.launches().stream().map(AdminControllers::change).toList(),
        l.recordings().stream().map(AdminControllers::lostRecordings).toList());
  }

  private static LaunchChange change(EffectiveAccess.LaunchChange c) {
    LaunchChange change =
        new LaunchChange(
            scope(c.tool()), new Place(c.path().zone(), c.path().zoneName()), c.allowed(),
            LaunchChangeReason.fromValue(c.because().name()),
            c.sources().stream().map(AdminControllers::source).toList());
    change.setSystem(system(c.path()));
    return change;
  }

  private static LostRecordings lostRecordings(RoleView.LostRecordings r) {
    LostRecordings lost =
        new LostRecordings(
            scope(r.scope()), level(r.ownBefore()), level(r.ownAfter()), level(r.othersBefore()),
            level(r.othersAfter()));
    if (r.path() != null) {
      lost.setZone(new Place(r.path().zone(), r.path().zoneName()));
      lost.setSystem(system(r.path()));
    }
    return lost;
  }

  private static AdminSaved saved(AdminWriter.Saved s) {
    return new AdminSaved(s.revision().toString(), s.changed(), s.subject());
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
                      listing.revision().toString(), readOnly,
                      listing.roles().stream().map(AdminControllers::role).toList(),
                      listing.people().stream().map(AdminControllers::person).toList());
              if (listing.recoveryIdentity() != null) {
                list.setRecoveryAdmin(new RecoveryAdmin(listing.recoveryIdentity(), listing.recoveryStored()));
              }
              return ResponseEntity.ok(list);
            });
  }

  @Override
  public CompletableFuture<ResponseEntity<RoleList>> listRoles() {
    requireAdmin();
    return people
        .roles()
        .thenApply(
            listing ->
                ResponseEntity.ok(
                    new RoleList(
                        listing.revision().toString(), readOnly,
                        listing.roles().stream().map(AdminControllers::role).toList())));
  }

  private static RoleDetails role(RoleView.Role r) {
    RoleDetails role =
        new RoleDetails(
            r.id(), r.admin(), r.manageTerminals(), r.members().stream().map(AdminControllers::member).toList(),
            r.settings().stream().map(AdminControllers::setting).toList());
    role.setDescription(r.description());
    return role;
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
    PersonAccess result =
        new PersonAccess(
            details.revision().toString(), person(access.person()),
            access.launches().stream().map(AdminControllers::launch).toList(),
            access.recordings().stream().map(AdminControllers::recordings).toList());
    People.LastChange last = details.lastChange();
    if (last != null) {
      LastChange change =
          new LastChange(
              last.revision().toString(), LastChange.SourceEnum.fromValue(last.source().name()),
              last.at().atOffset(ZoneOffset.UTC));
      change.setBy(last.by());
      result.setLastChange(change);
    }
    return result;
  }

  private static RoleChoice role(People.RoleChoice r) {
    RoleChoice role = new RoleChoice(r.id(), r.admin(), r.manageTerminals());
    role.setDescription(r.description());
    return role;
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
            scope(l.tool()), new Place(l.path().zone(), l.path().zoneName()), l.allowed(), l.problems(),
            l.sources().stream().map(AdminControllers::source).toList());
    launch.setSystem(system(l.path()));
    if (l.decidedBy() != null) {
      launch.setDecidedBy(LaunchTier.fromValue(l.decidedBy().name()));
    }
    EffectiveAccess.Variant variant = l.variant();
    if (variant != null) {
      launch.setVariant(
          new VariantOf(scope(variant.base()), variant.limits().stream().map(AdminControllers::limit).toList()));
    }
    return launch;
  }

  private static @Nullable Place system(ToolPath path) {
    return path.system() == null ? null : new Place(path.system(), Objects.requireNonNullElse(path.systemName(), ""));
  }

  private static LaunchSource source(EffectiveAccess.LaunchSource s) {
    LaunchSource source =
        new LaunchSource(
            LaunchTier.fromValue(s.tier().name()), LaunchDecision.fromValue(s.decision().name()), scope(s.scope()),
            s.inherited());
    source.setRole(s.role());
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
