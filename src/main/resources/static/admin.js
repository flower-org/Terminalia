// The Admin pages: People, Roles and Rules. The API refuses anyone who isn't an admin, on every request, and checks every save
// again: what the page shows of a change is only to decide by.
import { call, element, formatTime, get } from '/api.js';

const byId = (id) => document.getElementById(id);
let people = [];
/** As the last list had them: the roles someone can be given, and whether the configuration only changes by import. */
let roles = [];
let readOnly = true;
let listRevision = '';
/** Items of the list with an editor open, by person: kept when the list is shown again, with what was typed. */
const editing = new Map();
/** Once the API has said the user may no longer see this. Nothing is shown again then, whatever arrives later. */
let cleared = false;
/** Numbers each request for someone's access: only the latest of each person's is shown. */
let asked = 0;
/** Who's signed in, as /me has it. */
let me = null;

/** Also takes away all that was shown, once the API says the user may no longer see it. */
function showError(error) {
  if (cleared) return;
  byId('error').textContent = error ? error.message : '';
  byId('error').hidden = !error;
  if (error?.status === 403) {
    cleared = true;
    people = [];
    editing.clear();
    byId('people').replaceChildren();
    byId('new-person').replaceChildren();
    byId('recovery').replaceChildren();
    byId('recovery').hidden = true;
    byId('people-page').hidden = true;
    roleDetails = [];
    roleEditing.clear();
    byId('roles').replaceChildren();
    byId('new-role').replaceChildren();
    byId('roles-page').hidden = true;
    ruleTree = null;
    ruleForms.clear();
    byId('rules-tree').replaceChildren();
    byId('rule-scope').replaceChildren();
    byId('rules-page').hidden = true;
  }
}

function place(scope) {
  const retired = scope.retired ? ' (retired)' : '';
  if (scope.kind === 'ZONE') return `zone ${scope.name}${retired}`;
  if (scope.kind === 'SYSTEM') return `system ${scope.name}${retired}`;
  return `tool ${scope.name}${retired}`;
}

function limitText({ parameter, hidden, values, min, max }) {
  if (hidden) return `${parameter}: limited, not shown`;
  const parts = [];
  if (values) parts.push(values.length === 1 ? `${parameter} = ${values[0]}` : `${parameter} one of ${values.join(', ')}`);
  if (min != null && max != null) parts.push(`${min} ≤ ${parameter} ≤ ${max}`);
  else if (min != null) parts.push(`${parameter} ≥ ${min}`);
  else if (max != null) parts.push(`${parameter} ≤ ${max}`);
  return parts.join(', ');
}

const DECIDES = { ALLOW: 'allows', DENY: 'denies' };

/** Where a rule is, said from the tool. */
const ruleWhere = (scope, tool) => (scope.kind === 'TOOL' && scope.id === tool.id ? 'on the tool itself' : `on ${place(scope)}, inherited`);

/** One rule, said from the tool: one that decides, or one that's overridden. */
function sourceText(source, tool) {
  const who = source.tier === 'USER' ? 'Their own rule' : source.tier === 'ALL' ? 'The rule for all' : source.role;
  return `${who} ${DECIDES[source.decision] ?? 'denies'} launching it ${ruleWhere(source.scope, tool)}`;
}

/** Why the rules that decide are those, of the nearest tier that has any, with what they override. */
function tierText(launch) {
  const overridden = launch.overridden ?? [];
  if (launch.decidedBy === 'USER') {
    const decision = launch.sources[0]?.decision === 'ALLOW' ? 'ALLOW' : 'DENY';
    const roles = overridden.filter((o) => o.tier === 'ROLE');
    const differ = roles.filter((o) => o.decision !== decision);
    const agree = [...new Set(roles.filter((o) => o.decision === decision).map((o) => o.role))];
    const agreeing = agree.length ? `; ${agree.join(' and ')} ${agree.length === 1 ? 'agrees' : 'agree'}, though only their own rule counts` : '';
    if (!differ.length) return `Their own rule decides, whatever their roles' rules say${agreeing}.`;
    const contrast = differ.map((o) => `${o.role} ${DECIDES[o.decision]} it`).join(' and ');
    return `Their own rule ${DECIDES[decision]} it, though ${contrast}${agreeing}.`;
  }
  if (launch.decidedBy === 'ROLE') {
    const losing = launch.sources.every((s) => s.decision === 'ALLOW') && overridden.some((o) => o.tier === 'ROLE' && o.decision === 'DENY');
    return losing ? "Their roles' rules decide: an Allow of one role wins over a Deny of another." : "Their roles' rules decide.";
  }
  if (launch.decidedBy === 'ALL') return 'Neither they nor their roles have a rule for it: the rule for all decides.';
  return 'No rule allows it.';
}

/** What kind of denial decided, when the rules deny it: never for a tool they allow that can't be used. */
function denialText(launch) {
  const denies = launch.sources.filter((s) => s.decision === 'DENY');
  switch (launch.denial) {
    case 'EXPLICIT':
      return 'Denied by a rule on the tool itself.';
    case 'INHERITED':
      return `Denied by a rule inherited from ${[...new Set(denies.map((s) => place(s.scope)))].join(' and ')}.`;
    case 'ALL':
      return `Denied by the rule for all, ${ruleWhere(denies[0]?.scope ?? launch.tool, launch.tool)}.`;
    case 'DEFAULT':
      return 'No rule allows it: denied by default.';
    default:
      return null;
  }
}

const where = (change) => [change.zone.name, change.system?.name].filter(Boolean).join(' / ');

/** Where a zone's, system's or tool's rules are, in the API and after #rules in the page's address. */
function rulePath(scope) {
  const part = encodeURIComponent;
  if (scope.kind === 'TOOL') return `/tools/${part(scope.id)}`;
  if (scope.kind === 'SYSTEM') return `/zones/${part(scope.zone)}/systems/${part(scope.system)}`;
  return `/zones/${part(scope.zone ?? scope.id)}`;
}

const rulesLink = (scope, text = 'Rules') => element('a', { href: `#rules${rulePath(scope)}`, className: 'rules-link', textContent: text });

function launchItem(launch) {
  return element(
    'li',
    {},
    element('strong', { textContent: launch.tool.name }),
    element('span', { className: 'soft', textContent: `  ${where(launch)}  ` }),
    rulesLink(launch.tool),
    ...launchLines(launch),
  );
}

/** Whether someone may launch a tool, and why: as People's Access and a tool's rules say it. */
function launchLines(launch) {
  const base = launch.variant?.base.name;
  const variant = launch.variant
    ? `A variant of ${base}${launch.variant.limits.length ? `, limited to ${launch.variant.limits.map(limitText).join('; ')}` : ''}. Its own rules decide; whether they may launch ${base} doesn't count.`
    : null;
  const denial = denialText(launch);
  return [
    element('p', { className: launch.allowed ? '' : 'soft', textContent: launch.allowed ? 'May launch it' : 'May not launch it' }),
    denial ? element('p', { textContent: denial }) : null,
    variant ? element('p', { className: 'soft', textContent: variant }) : null,
    ...launch.problems.map((problem) => element('p', { className: 'error', textContent: `Nobody can: ${problem}` })),
    launch.denial === 'DEFAULT' ? null : element('p', { className: 'soft', textContent: tierText(launch) }),
    ...launch.sources.map((source) => element('p', { className: 'soft', textContent: `${sourceText(source, launch.tool)}.` })),
    ...(launch.overridden ?? []).map((o) => element('p', { className: 'soft', textContent: `Overridden: ${sourceText(o, launch.tool)}.` })),
  ].filter(Boolean);
}

/**
 * Tools they may launch, or that their rules allow but that can't be used; then those their own rules or their roles'
 * deny them; then, folded, those only the rule for all or no rule keeps from them.
 */
function toolsOf(access) {
  const open = access.launches.filter((l) => !l.denial);
  const denied = access.launches.filter((l) => l.denial === 'EXPLICIT' || l.denial === 'INHERITED');
  const notForThem = access.launches.filter((l) => l.denial === 'ALL' || l.denial === 'DEFAULT');
  return [
    open.length
      ? element('ul', { className: 'list' }, ...open.map(launchItem))
      : element('p', { className: 'soft', textContent: 'No rule of theirs allows a tool' }),
    denied.length ? element('h4', { textContent: "Denied by their own rules or their roles'" }) : null,
    denied.length ? element('ul', { className: 'list denied' }, ...denied.map(launchItem)) : null,
    notForThem.length
      ? element(
          'details',
          { className: 'not-for-them' },
          element('summary', { textContent: `Not for them (${notForThem.length})` }),
          element('ul', { className: 'list' }, ...notForThem.map(launchItem)),
        )
      : null,
  ];
}

/** A tool someone may launch now and couldn't before, or the other way round, with the rules that decide now. */
const NOT_FOR_RULES = {
  DISABLED: "they're disabled, so they can't sign in",
  REMOVED: "they're removed",
  RETIRED: "it's retired",
  UNUSABLE: "it can't be used as it's stored, though the rules allow it",
};

function launchChangeText(change) {
  const rules = change.sources.length ? change.sources.map((s) => sourceText(s, change.tool)).join('; ') : 'no rule allows it';
  const why = NOT_FOR_RULES[change.because] ?? rules;
  if (!change.allowed) return `Can no longer launch ${change.tool.name} (${where(change)}): ${why}.`;
  const again = change.because === 'ENABLED' ? ', as they can sign in again' : '';
  return `May launch ${change.tool.name} (${where(change)}) now${again}: ${why}.`;
}

const capital = (text) => text[0].toUpperCase() + text.slice(1);

/** Which recordings each kind sees, of the tools they may launch now. Of other tools, nobody sees any. */
const KIND = { USER: 'user', REVIEWER: 'reviewer', ADMIN: 'admin' };
const SEES = {
  USER: 'their own recordings of the tools they may launch',
  REVIEWER: "everyone's recordings of the tools they may launch",
  ADMIN: "everyone's recordings of the tools they may launch",
};

function kindLine(person) {
  const through = person.kindRoles.length ? `, through ${person.kindRoles.join(', ')}` : '';
  const recovery = person.recoveryAdmin && person.kind !== 'ADMIN' ? ' Being the admin the settings name gives no more.' : '';
  return `${capital(KIND[person.kind])}${through}: sees ${SEES[person.kind]}.${recovery}`;
}

function adminLine(person) {
  if (person.recoveryAdmin) {
    const roles = person.adminRoles.length ? ` Also through ${person.adminRoles.join(', ')}.` : '';
    return `Admin, as the settings name them (terminalia.identity.admin): always an admin, and able to sign in even if disabled, whatever an import says. That can only be changed in the settings.${roles}`;
  }
  if (person.adminRoles.length) return `Admin through ${person.adminRoles.join(', ')}`;
  return 'Not an admin';
}

function signInLine(person) {
  if (person.enabled) return 'Enabled';
  return person.signsIn ? 'Disabled, but may sign in as the admin the settings name' : "Disabled: can't sign in";
}

function details(access) {
  const { person } = access;
  return element(
    'div',
    { className: 'person' },
    element('p', { textContent: `${signInLine(person)}. Roles: ${person.roles.join(', ') || 'none'}` }),
    element('p', { textContent: adminLine(person) }),
    element('p', { className: 'soft', textContent: 'Being an admin gives no rights to tools.' }),
    element('p', {
      textContent: person.manageTerminals ? `Manages all terminals, through ${person.manageRoles.join(', ')}` : "Doesn't manage others' terminals",
    }),
    element('h3', { textContent: 'Tools' }),
    ...toolsOf(access),
    element('h3', { textContent: 'Recordings' }),
    element('p', { textContent: kindLine(person) }),
    element('p', {
      className: 'soft',
      textContent: 'A recording goes by its tool, wherever that was then. Of a tool they may not launch now, they see none, not even their own.',
    }),
    element('p', { className: 'soft', textContent: `Revision ${access.revision}` }),
  );
}

function marks(person) {
  return [
    person.enabled ? null : 'disabled',
    person.recoveryAdmin ? 'recovery admin' : person.admin ? 'admin' : null,
    person.kind === 'REVIEWER' ? 'reviewer' : null,
    person.manageTerminals ? 'manages terminals' : null,
  ].filter(Boolean).join(' · ');
}

/**
 * Opens or closes someone's access. A click while it's loading closes it, and its answer is then ignored: only the latest
 * request of each person counts, and what's on the page always matches the button.
 */
async function toggle(item, person, button) {
  if (cleared) return;
  const open = button.getAttribute('aria-expanded') === 'true';
  const number = ++asked;
  item.latest = number;
  item.querySelector('.person')?.remove();
  button.setAttribute('aria-expanded', String(!open));
  if (open) return;
  const shown = element('div', { className: 'person' }, element('p', { className: 'soft', textContent: 'Loading' }));
  item.append(shown);
  try {
    const access = await get(`/admin/people/${encodeURIComponent(person.id)}`);
    if (cleared || !item.isConnected || item.latest !== number) return;
    showError(null);
    shown.replaceWith(details(access));
  } catch (error) {
    // Whichever request it was: the page is cleared
    if (error?.status === 403) {
      showError(error);
      return;
    }
    if (cleared || !item.isConnected || item.latest !== number) return;
    shown.remove();
    button.setAttribute('aria-expanded', 'false');
    showError(error);
  }
}

const sameRoles = (a, b) => a.length === b.length && [...a].sort().every((role, i) => role === [...b].sort()[i]);
const list = (items) => items.join(', ');

/** What someone is now, said briefly: beside what was typed, when another change came first. */
function currently(person, lastChange) {
  const by = !lastChange ? '' : lastChange.source === 'IMPORT' ? ', by CLI import' : `, by ${lastChange.by ?? 'an admin'}`;
  const when = lastChange ? ` at ${formatTime(lastChange.changedAt)}` : '';
  return `Now: ${person.displayName}, ${person.enabled ? 'enabled' : 'disabled'}, roles ${list(person.roles) || 'none'}${by}${when}.`;
}

/** What a one-line input shows of a text: it leaves out line breaks, so a name that has them shows otherwise. */
function shownAs(text) {
  const input = document.createElement('input');
  input.value = text;
  return input.value;
}

/** A list of identities, with the admin saving marked. */
const named = (ids, you) => list(ids.map((id) => (id === you ? `${id} (you)` : id)));

/**
 * What a change does, as every editor shows it: those it asks to confirm, and what it only warns of. {@code confirm}
 * makes a question that has to be ticked before it can be saved.
 */
function impactLines(answer, confirm) {
  const shown = [];
  const { impact: i } = answer;
  if (!answer.changed) {
    shown.push(element('p', { className: 'soft', textContent: 'Nothing to save: it is so already.' }));
  }
  if (i.newAdmins.length) {
    shown.push(confirm('admin', `${list(i.newAdmins)} will be an admin: able to change everything here, also their own rights.`));
  }
  if (i.disabled.length) {
    const ends = i.runningTerminals ? ` Their ${i.runningTerminals} running terminal${i.runningTerminals === 1 ? '' : 's'} will end.` : '';
    shown.push(confirm('disable', `${list(i.disabled)} won't be able to sign in.${ends}`));
  }
  if (i.exposure) {
    const count = i.exposureCapped ? `More than ${i.exposure - 1}` : String(i.exposure);
    const who = i.exposedPeople?.length ? `, to ${list(i.exposedPeople)}` : '';
    shown.push(confirm('recordings', `${count} of others' recordings become visible${who}, also those made earlier.`));
  }
  if (i.ownAdminLost) {
    shown.push(element('p', { className: 'error', textContent: 'You are taking away your own admin rights: once saved, you can no longer see or change this page.' }));
  }
  // Others too, also when it's taken away from you
  const othersLost = !i.ownAdminLost ? i.lostAdmins : i.you ? i.lostAdmins.filter((id) => id !== i.you) : [];
  if (othersLost.length) {
    const what = !i.ownAdminLost ? 'an admin' : othersLost.length === 1 ? 'an admin either' : 'admins either';
    shown.push(element('p', { className: 'error', textContent: `${list(othersLost)} will no longer be ${what}.` }));
  }
  if (i.gainedManage?.length) {
    shown.push(element('p', { textContent: `${named(i.gainedManage, i.you)} will manage all terminals: see and end everyone's.` }));
  }
  if (i.lostManage?.length) {
    shown.push(element('p', { className: 'soft', textContent: `${named(i.lostManage, i.you)} will no longer manage all terminals.` }));
  }
  // A removal says it member by member
  if (!i.removal) {
    for (const person of i.launches ?? []) {
      for (const change of person.changes) {
        shown.push(element('p', { className: change.allowed ? '' : 'soft', textContent: `${named([person.certIdentity], i.you)}: ${launchChangeText(change)}` }));
      }
    }
  }
  return shown;
}

/**
 * What every editor here has in common. What a change would do is asked for as it's made, and only the latest answer
 * counts; it has to be confirmed where it matters, and changing anything again takes back what was confirmed. While a
 * save is on its way nothing can be changed. A save that's refused leaves what was typed, and is never sent again by
 * itself: after another change it starts from what's there now, and has to be saved again.
 *
 * @param spec.content the fields, before what it would do
 * @param spec.previewPath where to ask, or null if there's nothing to ask about yet
 * @param spec.proposed the change, with the revision it's against
 * @param spec.send saves it
 * @param spec.describe what it would do, as elements, given the answer and a way to ask for a confirmation
 * @param spec.taken the code of a refusal as something is taken already, what to say then, and what to do with the
 *     revision it names
 * @param spec.refresh after another change: reads what's there now, and starts from that. Says whether to ask again
 * @param spec.done called after it's saved or cancelled, with whether it was saved
 */
function editorForm(spec) {
  /** The latest preview, save or refresh asked for: only its answer counts. */
  let latest = 0;
  let preview = null;
  let timer = null;

  const impact = element('div', { className: 'impact' });
  impact.setAttribute('role', 'status');
  const notice = element('p', { className: 'error', hidden: true });
  notice.setAttribute('role', 'alert');
  const save = element('button', { type: 'submit', className: 'main', textContent: spec.saveText, disabled: true });
  const cancel = element('button', { type: 'button', textContent: 'Cancel' });
  const confirmations = () => [...impact.querySelectorAll('input[data-confirm]')];

  function ready() {
    save.disabled = !preview || !preview.changed || confirmations().some((box) => !box.checked);
  }

  function forget() {
    preview = null;
    impact.replaceChildren();
    ready();
  }

  const confirm = (kind, text) => {
    const box = element('input', { type: 'checkbox' });
    box.dataset.confirm = kind;
    return element('label', { className: 'check' }, box, text);
  };

  function showImpact(answer) {
    preview = answer;
    impact.replaceChildren(...spec.describe(answer, confirm));
    confirmations().forEach((box) => box.addEventListener('change', ready));
    ready();
  }

  /** Asks again what it would do. What was confirmed is taken back: it was for another change. */
  function changed() {
    // An answer still on its way was for what it was before
    latest++;
    notice.hidden = true;
    forget();
    clearTimeout(timer);
    timer = setTimeout(ask, 300);
  }

  async function ask() {
    const number = ++latest;
    const path = spec.previewPath();
    if (!path) return;
    try {
      const answer = await (await call('POST', path, spec.proposed())).json();
      if (cleared || latest !== number) return;
      showImpact(answer);
    } catch (error) {
      if (error?.status === 403) {
        showError(error);
        return;
      }
      if (cleared || latest !== number) return;
      await refused(error);
    }
  }

  async function refused(error) {
    const code = error?.problem?.code;
    notice.hidden = false;
    if (code === 'confirmation_needed' && error.problem.preview) {
      notice.textContent = 'What this does has changed since you confirmed it. Review it, and save again.';
      showImpact(error.problem.preview);
      return;
    }
    if (spec.taken && code === spec.taken.code) {
      notice.textContent = spec.taken.text;
      if (error.problem.currentRevision) spec.taken.revision(error.problem.currentRevision);
      forget();
      return;
    }
    if (code !== 'revision_conflict') {
      notice.textContent = error?.message ?? String(error);
      forget();
      return;
    }
    notice.textContent = 'Something else changed. Review the impact and save again.';
    forget();
    const number = ++latest;
    let again;
    try {
      again = await spec.refresh(() => cleared || latest !== number, notice);
    } catch (failed) {
      if (failed?.status === 403) {
        showError(failed);
        return;
      }
      if (cleared || latest !== number) return;
      notice.textContent = failed?.message ?? String(failed);
      return;
    }
    if (again && !cleared && latest === number) await ask();
  }

  /** Everything that can be changed: disabled while a save is on its way, each keeping what it is otherwise. */
  const fields = element('fieldset', { className: 'fields' }, ...spec.content, impact, notice, element('div', { className: 'actions' }, save, cancel));
  const form = element('form', { className: 'editor' }, fields);
  cancel.addEventListener('click', () => {
    clearTimeout(timer);
    latest++;
    spec.done(false);
  });
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    if (save.disabled || fields.disabled) return;
    const change = spec.proposed();
    const boxes = confirmations();
    const ticked = (kind) => boxes.some((box) => box.dataset.confirm === kind && box.checked);
    change.confirmed = { admin: ticked('admin'), disable: ticked('disable'), recordings: ticked('recordings') ? preview.impact.exposure : 0 };
    if (boxes.some((box) => box.dataset.confirm === 'removal')) change.confirmed.removal = ticked('removal');
    if (boxes.some((box) => box.dataset.confirm === 'damaged')) change.confirmed.damaged = ticked('damaged');
    clearTimeout(timer);
    const number = ++latest;
    save.disabled = true;
    fields.disabled = true;
    try {
      await spec.send(change);
      if (cleared) return;
      spec.done(true);
    } catch (error) {
      if (error?.status === 403) {
        showError(error);
        return;
      }
      fields.disabled = false;
      if (cleared || latest !== number) return;
      await refused(error);
    }
  });
  return { form, changed, proposedNow: () => spec.proposed() };
}

/**
 * A form to add someone, or change them. Only what was changed in it is sent: what's left as it was, or changed back,
 * stays as it is, also when someone else changed it meanwhile.
 *
 * @param person null to add someone
 * @param revision what the form starts from: the one the person was shown at
 * @param done called after it's saved or cancelled, with whether it was saved
 */
function editor(person, revision, done) {
  let base = person;
  let baseRevision = revision;
  let roleList = roles;
  let control = null;

  const identity = element('input', { type: 'text', required: true, autocomplete: 'off', spellcheck: false });
  const name = element('input', { type: 'text', autocomplete: 'off', value: person?.displayName ?? '' });
  if (!person) name.placeholder = 'The certificate identity, if left empty';
  /** What the name showed before it was typed in: as it is, it's not changed. */
  let nameStart = name.value;
  const enabled = element('input', { type: 'checkbox', checked: person ? person.enabled : true });
  let enabledStart = enabled.checked;
  // The settings' admin can't be disabled here, and may sign in disabled: their stored flag stays as it is
  const fixedEnabled = person?.recoveryAdmin && person.enabled;
  enabled.disabled = Boolean(fixedEnabled);
  const roleSet = element('fieldset', { className: 'roles' });
  /** One checkbox for each role there is; data-start says whether they had it, so that only one ticked otherwise counts. */
  let roleBoxes = [];
  const touched = (box) => box.checked !== (box.dataset.start === 'yes');

  /**
   * The roles there are, ticked as they have them, except those ticked otherwise in {@code kept}.
   *
   * @param had the roles they have
   * @param kept the role ids ticked or not by hand, and how
   */
  function showRoles(had, kept) {
    roleBoxes = roleList.map((role) => {
      const box = element('input', { type: 'checkbox', value: role.id, checked: kept.has(role.id) ? kept.get(role.id) : had.includes(role.id) });
      box.dataset.start = had.includes(role.id) ? 'yes' : '';
      box.addEventListener('input', () => control.changed());
      return box;
    });
    const labels = roleBoxes.map((box, i) => {
      const role = roleList[i];
      const marks = [role.admin ? 'admin' : role.reviewer ? 'reviewer' : null, role.manageTerminals ? 'manages terminals' : null].filter(Boolean).join(', ');
      return element(
        'label',
        { className: 'check' },
        box,
        element('span', {}, role.id, marks ? element('span', { className: 'soft', textContent: ` (${marks})` }) : null),
      );
    });
    roleSet.replaceChildren(
      element('legend', { textContent: 'Roles' }),
      ...(labels.length ? labels : [element('p', { className: 'soft', textContent: 'There are no roles yet' })]),
    );
  }

  /** In the order roles are listed. */
  const ordered = (ids) => [...roleList.map((role) => role.id).filter((id) => ids.has(id)), ...[...ids].filter((id) => !roleList.some((role) => role.id === id))];

  /** The roles they'd have: those they have now, with those ticked otherwise added or taken away. */
  function proposedRoles() {
    if (!base) return ordered(new Set(roleBoxes.filter((box) => box.checked).map((box) => box.value)));
    const changes = roleBoxes.filter(touched);
    const removed = changes.filter((box) => !box.checked).map((box) => box.value);
    const added = changes.filter((box) => box.checked).map((box) => box.value);
    return ordered(new Set([...base.roles.filter((role) => !removed.includes(role)), ...added]));
  }

  /** Only what was changed here, and differs from what the person is: what's left out stays. */
  function proposed() {
    const change = { revision: baseRevision };
    if (!base) {
      change.certIdentity = identity.value.trim();
      if (name.value.trim()) change.displayName = name.value;
      change.enabled = enabled.checked;
      change.roles = proposedRoles();
      return change;
    }
    if (name.value !== nameStart && name.value !== base.displayName) change.displayName = name.value;
    if (!fixedEnabled && enabled.checked !== enabledStart && enabled.checked !== base.enabled) change.enabled = enabled.checked;
    const next = proposedRoles();
    if (!sameRoles(next, base.roles)) change.roles = next;
    return change;
  }

  function describe(answer, confirm) {
    const shown = impactLines(answer, confirm);
    if (base && answer.changed && !answer.impact.disabled.length && base.roles.some((role) => !proposedRoles().includes(role))) {
      shown.push(element('p', { className: 'soft', textContent: 'Terminals they already run keep running when a role is taken away.' }));
    }
    return shown;
  }

  /** The person and the roles there are, as they were at one revision. */
  async function current(superseded) {
    for (let tries = 0; tries < 5; tries++) {
      const [listing, now] = await Promise.all([
        get('/admin/people'),
        base ? get(`/admin/people/${encodeURIComponent(base.id)}`) : null,
      ]);
      if (superseded()) return null;
      if (!now || now.revision === listing.revision) return { listing, now };
    }
    throw new Error('The configuration kept changing while it was read. Try again.');
  }

  /** What was typed stays. The form starts from what's there now. */
  async function refresh(superseded, notice) {
    const read = await current(superseded);
    if (!read) return false;
    const { listing, now } = read;
    roles = listing.roles;
    roleList = listing.roles;
    const kept = new Map(roleBoxes.filter(touched).map((box) => [box.value, box.checked]));
    const gone = [...kept].filter(([id, checked]) => checked && !roleList.some((role) => role.id === id)).map(([id]) => id);
    if (!base) {
      baseRevision = listing.revision;
      showRoles([], kept);
    } else {
      const was = base;
      base = now.person;
      baseRevision = now.revision;
      const nameTouched = name.value !== nameStart;
      nameStart = shownAs(base.displayName);
      if (!nameTouched) name.value = nameStart;
      const enabledTouched = enabled.checked !== enabledStart;
      enabledStart = base.enabled;
      if (!enabledTouched) enabled.checked = base.enabled;
      showRoles(base.roles, kept);
      const same = was.displayName === base.displayName && was.enabled === base.enabled && sameRoles(was.roles, base.roles);
      if (!same) {
        notice.textContent = `Someone else changed ${base.displayName} meanwhile. ${currently(base, now.lastChange)} Your changes are kept below: review them, and save again.`;
      }
    }
    if (gone.length) {
      notice.textContent += ` ${gone.length === 1 ? `The role ${gone[0]} is` : `The roles ${list(gone)} are`} gone, so it's left out.`;
    }
    return true;
  }

  showRoles(person?.roles ?? [], new Map());
  control = editorForm({
    saveText: person ? 'Save' : 'Add',
    content: [
      person
        ? element('p', { className: 'soft', textContent: `Certificate identity: ${person.certIdentity}. It can't be changed.` })
        : element('label', {}, 'Certificate identity, as in their certificate. It can\'t be changed later', identity),
      element('label', {}, 'Display name', name),
      element('label', { className: 'check' }, enabled, 'Enabled: may sign in'),
      fixedEnabled
        ? element('p', { className: 'soft', textContent: 'The settings name them as the admin (terminalia.identity.admin), so they can only be disabled there.' })
        : null,
      person?.recoveryAdmin && !person.enabled
        ? element('p', { className: 'soft', textContent: 'Disabled, but they may sign in anyway, as the admin the settings name.' })
        : null,
      roleSet,
    ].filter(Boolean),
    previewPath: () => {
      if (!base && !identity.value.trim()) return null;
      return base ? `/admin/people/${encodeURIComponent(base.id)}/preview` : '/admin/people/preview';
    },
    proposed,
    send: (change) => (base ? call('PUT', `/admin/people/${encodeURIComponent(base.id)}`, change) : call('POST', '/admin/people', change)),
    describe,
    taken: {
      code: 'identity_taken',
      text: 'Someone has this certificate identity already, also if they are disabled. Find them in the list.',
      revision: (current) => {
        baseRevision = current;
      },
    },
    refresh,
    done,
  });
  for (const input of [identity, name, enabled]) {
    input.addEventListener('input', control.changed);
  }
  if (person) {
    // So that Save says what it would do from the start
    control.changed();
  }
  return control.form;
}

/** Shows the list again, from the server, keeping the editors that are open. */
async function reload() {
  try {
    const listed = await get('/admin/people');
    if (cleared) return;
    showList(listed);
  } catch (error) {
    showError(error);
  }
}

/**
 * Someone in the list. Their Edit starts from the revision they were shown at, also if the list was read again since:
 * what it shows of them goes with that one, so a save of it can only be refused, never undo a change it didn't see.
 * One with an editor open is kept as it is, unsaved input and all.
 */
function personItem(person) {
  const kept = editing.get(person.id);
  if (kept) return kept;
  const shownAt = listRevision;
  const button = element('button', { type: 'button', className: 'show-tool', textContent: 'Access' });
  button.setAttribute('aria-expanded', 'false');
  const edit = element('button', { type: 'button', className: 'show-tool', textContent: 'Edit', hidden: readOnly });
  const item = element(
    'li',
    {},
    element(
      'div',
      { className: 'row' },
      element(
        'div',
        {},
        element('strong', { textContent: person.displayName }),
        element('p', { className: 'soft', textContent: person.certIdentity }),
        element('p', { className: 'soft', textContent: [person.roles.join(', ') || 'no roles', marks(person)].filter(Boolean).join(' · ') }),
      ),
      element('div', { className: 'actions' }, edit, button),
    ),
  );
  button.addEventListener('click', () => toggle(item, person, button));
  edit.addEventListener('click', () => {
    if (cleared || editing.has(person.id)) return;
    edit.disabled = true;
    editing.set(person.id, item);
    const form = editor(person, shownAt, (saved) => {
      editing.delete(person.id);
      form.remove();
      edit.disabled = false;
      // Cancelled, they're shown as last read, as the others are: the editors open elsewhere stay
      if (saved) reload();
      else showPeople();
    });
    item.append(form);
    form.querySelector('input:not([disabled])')?.focus();
  });
  return item;
}

function showPeople() {
  const find = byId('find').value.trim().toLowerCase();
  const matching = people.filter((p) => !find || p.displayName.toLowerCase().includes(find) || p.certIdentity.toLowerCase().includes(find));
  byId('people').replaceChildren(...matching.map(personItem));
}

function showList(listed) {
  people = listed.items;
  roles = listed.roles;
  readOnly = listed.readOnly;
  listRevision = listed.revision;
  const recovery = listed.recoveryAdmin;
  byId('recovery').hidden = !recovery || recovery.stored;
  if (recovery && !recovery.stored) {
    byId('recovery').textContent = `The settings name ${recovery.certIdentity} as an admin, but there's no user with that identity, so nobody can sign in with it yet. Add them, or import a file that has that user.`;
  }
  byId('read-only').hidden = !readOnly;
  byId('editable').hidden = readOnly;
  byId('add-person').hidden = readOnly;
  byId('people-page').hidden = byId('roles-page').hidden === false || byId('rules-page').hidden === false;
  showPeople();
}

byId('add-person').addEventListener('click', () => {
  if (cleared || byId('new-person').firstChild) return;
  byId('add-person').disabled = true;
  const form = editor(null, listRevision, (saved) => {
    form.remove();
    byId('add-person').disabled = false;
    if (saved) reload();
  });
  byId('new-person').append(form);
  form.querySelector('input')?.focus();
});

// Roles

/** As the last list of roles had them, with the revision it was of. */
let roleDetails = [];
let rolesRevision = '';
/** Items of the role list with an editor open, by role: kept when the list is shown again, with what was typed. */
const roleEditing = new Map();

/** A role's own launch rule for a zone, system or tool, as stored. */
function roleSettingText(setting) {
  const retired = setting.retired ? '. Retired: kept, but its launch rule does nothing now' : '';
  const problem = setting.problem ? `. As stored, ${setting.problem}` : '';
  return `${capital(place(setting.scope))}: launch: ${setting.launch.toLowerCase()}${problem}${retired}`;
}

function settingsList(settings) {
  return settings.length
    ? element('ul', { className: 'settings' }, ...settings.map((s) => element('li', { className: s.retired ? 'soft' : '', textContent: roleSettingText(s) })))
    : element('p', { className: 'soft', textContent: 'No launch rules of its own' });
}

const roleMarks = (role) => [KIND[role.kind], role.admin && role.reviewer ? 'reviewer if not admin' : null, role.manageTerminals ? 'manages all terminals' : null].filter(Boolean).join(' · ');
const memberText = (member) => `${member.displayName} (${member.certIdentity})${member.signsIn ? '' : ', disabled'}`;

/** What a role is now, said briefly: beside what was typed, when another change came first. */
const roleNow = (role) => `Now: ${role.description ? `"${role.description}", ` : 'no description, '}${role.admin ? 'admin' : 'not admin'}, ${role.reviewer ? 'reviewer' : 'not reviewer'}, ${role.manageTerminals ? 'manages all terminals' : "doesn't manage all terminals"}.`;

/**
 * A form to add a role, or change one: its description, and whether it makes admins or reviewers or manages all
 * terminals. As for people, only what was changed here is sent.
 *
 * @param role null to add one
 * @param revision what the form starts from: the one the role was shown at
 */
function roleEditor(role, revision, done) {
  let base = role;
  let baseRevision = revision;
  const id = element('input', { type: 'text', required: true, autocomplete: 'off', spellcheck: false });
  const description = element('input', { type: 'text', autocomplete: 'off', value: role?.description ?? '' });
  let descriptionStart = description.value;
  const admin = element('input', { type: 'checkbox', checked: Boolean(role?.admin) });
  admin.dataset.flag = 'admin';
  let adminStart = admin.checked;
  const reviewer = element('input', { type: 'checkbox', checked: Boolean(role?.reviewer) });
  reviewer.dataset.flag = 'reviewer';
  let reviewerStart = reviewer.checked;
  const kind = element('p', { className: 'soft' });
  const showKind = () => {
    const now = admin.checked ? 'ADMIN' : reviewer.checked ? 'REVIEWER' : 'USER';
    kind.textContent = `So its members are of kind ${KIND[now]}, at least: they see ${SEES[now]}.`
      + (admin.checked ? ` Without admin, they would be ${reviewer.checked ? 'reviewers' : 'users'}.` : '');
  };
  showKind();
  const manage = element('input', { type: 'checkbox', checked: Boolean(role?.manageTerminals) });
  manage.dataset.flag = 'manageTerminals';
  let manageStart = manage.checked;

  function proposed() {
    const change = { revision: baseRevision };
    if (!base) {
      change.id = id.value.trim();
      if (description.value.trim()) change.description = description.value;
      change.admin = admin.checked;
      change.reviewer = reviewer.checked;
      change.manageTerminals = manage.checked;
      return change;
    }
    if (description.value !== descriptionStart && description.value !== (base.description ?? '')) change.description = description.value;
    if (admin.checked !== adminStart && admin.checked !== base.admin) change.admin = admin.checked;
    if (reviewer.checked !== reviewerStart && reviewer.checked !== Boolean(base.reviewer)) change.reviewer = reviewer.checked;
    if (manage.checked !== manageStart && manage.checked !== base.manageTerminals) change.manageTerminals = manage.checked;
    return change;
  }

  async function refresh(superseded, notice) {
    const listed = await get('/admin/roles');
    if (superseded()) return false;
    baseRevision = listed.revision;
    if (!base) return true;
    const now = listed.items.find((r) => r.id === base.id);
    if (!now) {
      notice.textContent = `Someone else removed the role ${base.id} meanwhile, so it can't be changed.`;
      return false;
    }
    const was = base;
    base = now;
    const descriptionTouched = description.value !== descriptionStart;
    descriptionStart = shownAs(now.description ?? '');
    if (!descriptionTouched) description.value = descriptionStart;
    const adminTouched = admin.checked !== adminStart;
    adminStart = now.admin;
    if (!adminTouched) admin.checked = now.admin;
    const reviewerTouched = reviewer.checked !== reviewerStart;
    reviewerStart = Boolean(now.reviewer);
    if (!reviewerTouched) reviewer.checked = reviewerStart;
    showKind();
    const manageTouched = manage.checked !== manageStart;
    manageStart = now.manageTerminals;
    if (!manageTouched) manage.checked = now.manageTerminals;
    if (was.description !== now.description || was.admin !== now.admin || Boolean(was.reviewer) !== Boolean(now.reviewer) || was.manageTerminals !== now.manageTerminals) {
      notice.textContent = `Someone else changed ${now.id} meanwhile. ${roleNow(now)} Your changes are kept below: review them, and save again.`;
    }
    return true;
  }

  const control = editorForm({
    saveText: role ? 'Save' : 'Add',
    content: [
      role
        ? element('p', { className: 'soft', textContent: `Role ${role.id}. Its id can't be changed.` })
        : element('label', {}, "Id: lowercase letters, digits and dashes. It can't be changed later", id),
      element('label', {}, 'Description', description),
      element('label', { className: 'check' }, admin, "Admin: its members may change everything here, also their own rights, delete recordings, and see everyone's recordings of the tools they may launch"),
      element('label', { className: 'check' }, reviewer, "Reviewer: its members see everyone's recordings of the tools they may launch, not only their own. An admin role does anyway: this says what's left without admin"),
      kind,
      element('label', { className: 'check' }, manage, 'Manages all terminals: its members may see and end everyone\'s'),
      element('p', { className: 'soft' }, 'What it may launch changes on ', element('a', { href: '#rules', textContent: 'Rules' }), '.'),
    ],
    previewPath: () => {
      if (!base && !id.value.trim()) return null;
      return base ? `/admin/roles/${encodeURIComponent(base.id)}/preview` : '/admin/roles/preview';
    },
    proposed,
    send: (change) => (base ? call('PUT', `/admin/roles/${encodeURIComponent(base.id)}`, change) : call('POST', '/admin/roles', change)),
    describe: impactLines,
    taken: {
      code: 'role_taken',
      text: 'There is a role with this id already. Find it in the list.',
      revision: (current) => {
        baseRevision = current;
      },
    },
    refresh,
    done,
  });
  for (const input of [id, description, admin, reviewer, manage]) {
    input.addEventListener('input', control.changed);
  }
  admin.addEventListener('input', showKind);
  reviewer.addEventListener('input', showKind);
  if (role) control.changed();
  return control.form;
}

/** What one of a role's members loses without it, compared with what their other roles still give. */
function lossItem(loss, you) {
  const { member } = loss;
  const who = `${memberText(member)}${member.id === you ? ', you' : ''}`;
  const others = loss.otherRoles.length ? `Other roles: ${list(loss.otherRoles)}` : 'No other roles';
  const lines = [];
  if (loss.admin) lines.push(element('p', { className: 'error', textContent: 'No longer an admin.' }));
  if (loss.manageTerminals) lines.push(element('p', { textContent: 'No longer manages all terminals.' }));
  for (const change of loss.launches) {
    lines.push(element('p', { className: change.allowed ? '' : 'soft', textContent: launchChangeText(change) }));
  }
  if (loss.kindAfter !== loss.kindBefore) {
    lines.push(element('p', { textContent: `No longer a ${KIND[loss.kindBefore]}, but a ${KIND[loss.kindAfter]}: sees ${SEES[loss.kindAfter]}.` }));
  }
  if (!lines.length) lines.push(element('p', { className: 'soft', textContent: 'Loses nothing: their other roles give all of it.' }));
  return element('li', {}, element('strong', { textContent: who }), element('p', { className: 'soft', textContent: others }), ...lines);
}

/**
 * Asks to confirm that a role goes, with all its memberships and settings, also those kept for what's retired, and
 * says what each member loses. The server asks for this confirmation as well.
 */
function removalForm(role, revision, done) {
  let baseRevision = revision;
  const path = `/admin/roles/${encodeURIComponent(role.id)}/deletion`;
  const control = editorForm({
    saveText: 'Remove',
    content: [element('p', { textContent: `Remove the role ${role.id}? Below is what goes, and what changes for each of its members.` })],
    previewPath: () => `${path}/preview`,
    proposed: () => ({ revision: baseRevision }),
    send: (change) => call('POST', path, change),
    describe: (answer, confirm) => {
      const removal = answer.impact.removal;
      if (!removal) return impactLines(answer, confirm);
      const retired = removal.settings.filter((s) => s.retired).length;
      const memberships = `${removal.members.length} membership${removal.members.length === 1 ? '' : 's'}`;
      const settings = `${removal.settings.length} setting${removal.settings.length === 1 ? '' : 's'}${retired ? `, ${retired} of them for what's retired` : ''}`;
      return [
        confirm('removal', `Remove ${removal.role}, with its ${memberships} and ${settings}. Adding ${removal.role} again gives none of them back.`),
        ...impactLines(answer, confirm),
        element('h3', { textContent: 'Memberships that go' }),
        removal.members.length
          ? element('ul', { className: 'settings' }, ...removal.members.map((m) => element('li', { textContent: memberText(m) })))
          : element('p', { className: 'soft', textContent: 'Nobody has it.' }),
        element('h3', { textContent: 'Settings that go' }),
        settingsList(removal.settings),
        element('h3', { textContent: 'What changes for each member' }),
        removal.losses.length
          ? element('ul', { className: 'list losses' }, ...removal.losses.map((loss) => lossItem(loss, me?.id)))
          : element('p', { className: 'soft', textContent: 'Nobody loses anything.' }),
      ];
    },
    refresh: async (superseded, notice) => {
      const listed = await get('/admin/roles');
      if (superseded()) return false;
      baseRevision = listed.revision;
      if (!listed.items.some((r) => r.id === role.id)) {
        notice.textContent = `Someone else removed the role ${role.id} meanwhile.`;
        return false;
      }
      return true;
    },
    done,
  });
  control.changed();
  return control.form;
}

/**
 * A role in the list. Edit and Remove start from the revision it was shown at, as for people. One with a form open is
 * kept as it is.
 */
function roleItem(role) {
  const kept = roleEditing.get(role.id);
  if (kept) return kept;
  const shownAt = rolesRevision;
  const edit = element('button', { type: 'button', className: 'show-tool', textContent: 'Edit', hidden: readOnly });
  const remove = element('button', { type: 'button', className: 'show-tool', textContent: 'Remove', hidden: readOnly });
  const members = role.members.length ? `Members: ${role.members.map(memberText).join(', ')}` : 'No members';
  const item = element(
    'li',
    {},
    element(
      'div',
      { className: 'row' },
      element(
        'div',
        {},
        element('strong', { textContent: role.id }),
        role.description ? element('p', { textContent: role.description }) : null,
        element('p', { className: 'soft', textContent: [roleMarks(role), members].filter(Boolean).join(' · ') }),
      ),
      element('div', { className: 'actions' }, edit, remove),
    ),
    element('div', { className: 'role-settings' }, settingsList(role.settings)),
  );
  const open = (make) => {
    if (cleared || roleEditing.has(role.id)) return;
    edit.disabled = true;
    remove.disabled = true;
    roleEditing.set(role.id, item);
    const form = make(role, shownAt, (saved) => {
      roleEditing.delete(role.id);
      form.remove();
      edit.disabled = false;
      remove.disabled = false;
      if (saved) reloadRoles();
      else showRoles();
    });
    item.append(form);
    form.querySelector('input:not([disabled]), button')?.focus();
  };
  edit.addEventListener('click', () => open(roleEditor));
  remove.addEventListener('click', () => open(removalForm));
  return item;
}

function showRoles() {
  const shown = roleDetails.map(roleItem);
  // A role removed meanwhile, whose form is still open, stays until it's closed
  for (const [id, item] of roleEditing) {
    if (!roleDetails.some((r) => r.id === id)) shown.push(item);
  }
  byId('roles').replaceChildren(...shown);
}

function showRoleList(listed) {
  roleDetails = listed.items;
  rolesRevision = listed.revision;
  readOnly = listed.readOnly;
  byId('roles-read-only').hidden = !readOnly;
  byId('roles-editable').hidden = readOnly;
  byId('add-role').hidden = readOnly;
  showRoles();
}

async function reloadRoles() {
  try {
    const listed = await get('/admin/roles');
    if (cleared) return;
    showError(null);
    showRoleList(listed);
  } catch (error) {
    showError(error);
  }
}

byId('add-role').addEventListener('click', () => {
  if (cleared || byId('new-role').firstChild) return;
  byId('add-role').disabled = true;
  const form = roleEditor(null, rolesRevision, (saved) => {
    form.remove();
    byId('add-role').disabled = false;
    if (saved) reloadRoles();
  });
  byId('new-role').append(form);
  form.querySelector('input')?.focus();
});

// Rules

/** As GET /admin/rules last had it: the tree, and whether the configuration only changes by import. */
let ruleTree = null;
/** The scope shown, by its path, with its rules as last read. */
let ruleShown = null;
/** Numbers each request for a scope's rules: only the latest is shown. */
let rulesAsked = 0;
/** Open editors by the path of their scope: kept, with what was typed, while others are shown. */
const ruleForms = new Map();

const DECISION = { ALLOW: 'Allow', DENY: 'Deny' };
const TIERS = { ROLE: 'roles', USER: 'users' };
const ONE = { ROLE: 'role', USER: 'user' };
const lower = (text) => text.toLowerCase();

/** Someone a rule is for: by name and identity, or by the ID stored if they're not there. */
const personText = (person, target) => (person ? `${person.displayName} (${person.certIdentity})` : `someone who isn't there (${target})`);

/** Whom a rule is for. */
function targetText(rule) {
  if (rule.tier === 'ALL') return 'All';
  if (rule.tier === 'USER') return personText(rule.person, rule.target);
  return rule.target;
}

/** What's said of one of a scope's own rules, beside its decision. */
function ownMarks(rule) {
  const marks = [];
  if (rule.problem) marks.push(element('p', { className: 'error', textContent: `Damaged: ${rule.problem}.` }));
  if (rule.tier === 'USER' && rule.person && !rule.person.signsIn) {
    marks.push(element('p', { className: 'soft', textContent: "For someone disabled, who can't sign in: it counts once they can." }));
  } else if (rule.ineffective) {
    marks.push(element('p', { className: 'soft', textContent: "No effect today: without it, everyone's launches stay as they are. Kept, not removed." }));
  }
  return marks;
}

const ownRuleItem = (rule) => element('li', {}, `${targetText(rule)}: ${DECISION[rule.decision]}`, ...ownMarks(rule));

/** What else can still allow, when a tier is replaced with nothing. */
const OTHERS = { ROLE: "the users' rules and the rule for all", USER: "the roles' rules and the rule for all" };

const emptyReplacement = (tier) => `An empty replacement: no ${ONE[tier]} rule reaches it, so nothing is allowed through ${TIERS[tier]} here. ${capital(OTHERS[tier])} still can allow.`;

function ownTierView(tier, own) {
  const name = capital(TIERS[tier]);
  const lines = [
    element('p', { textContent: own.mode === 'REPLACE' ? `${name}: replaces what's inherited` : `${name}: merged with what's inherited` }),
  ];
  if (own.problem) lines.push(element('p', { className: 'error', textContent: `Damaged: ${own.problem}.` }));
  if (own.ineffective) lines.push(element('p', { className: 'soft', textContent: "No effect today: merging instead changes no one's launch." }));
  if (own.rules.length) lines.push(element('ul', { className: 'settings' }, ...own.rules.map(ownRuleItem)));
  else if (own.mode === 'REPLACE') lines.push(element('p', { className: 'soft', textContent: emptyReplacement(tier) }));
  else lines.push(element('p', { className: 'soft', textContent: 'None of its own.' }));
  return lines;
}

function reachingItem(rule) {
  return element(
    'li',
    {},
    `${targetText(rule)}: ${DECISION[rule.decision]}, from ${place(rule.scope)}`,
    rule.problem ? element('p', { className: 'error', textContent: `Damaged there: ${rule.problem}.` }) : null,
  );
}

const reachingList = (rules, none) =>
  rules.length ? element('ul', { className: 'settings' }, ...rules.map(reachingItem)) : element('p', { className: 'soft', textContent: none });

/** A person and their verdict on the tool shown. */
function personLaunchItem({ person, launch }) {
  return element(
    'li',
    {},
    element('strong', { textContent: person.displayName }),
    element('span', { className: 'soft', textContent: `  ${person.certIdentity}` }),
    ...launchLines(launch),
  );
}

/** As People groups someone's tools: who may launch it, then whom their rules or their roles' deny, then the rest folded. */
function peopleOf(details) {
  const open = details.people.filter((p) => !p.launch.denial);
  const denied = details.people.filter((p) => p.launch.denial === 'EXPLICIT' || p.launch.denial === 'INHERITED');
  const notForThem = details.people.filter((p) => p.launch.denial === 'ALL' || p.launch.denial === 'DEFAULT');
  return [
    element('h3', { textContent: `Who may launch it (${open.filter((p) => p.launch.allowed).length} of ${details.signingIn} who may sign in)` }),
    open.length
      ? element('ul', { className: 'list may' }, ...open.map(personLaunchItem))
      : element('p', { className: 'soft', textContent: 'Nobody' }),
    denied.length ? element('h4', { textContent: "Denied by their own rules or their roles'" }) : null,
    denied.length ? element('ul', { className: 'list denied' }, ...denied.map(personLaunchItem)) : null,
    notForThem.length
      ? element(
          'details',
          { className: 'not-for-them' },
          element('summary', { textContent: `Not for them (${notForThem.length})` }),
          element('ul', { className: 'list' }, ...notForThem.map(personLaunchItem)),
        )
      : null,
  ];
}

function toolsBelow(details) {
  if (!details.tools.length) return [element('h3', { textContent: 'Tools below' }), element('p', { className: 'soft', textContent: 'None that can be launched now' })];
  return [
    element('h3', { textContent: 'Tools below' }),
    element(
      'ul',
      { className: 'list tools-below' },
      ...details.tools.map((t) =>
        element(
          'li',
          {},
          rulesLink(t.tool, t.tool.name),
          element('span', {
            className: 'soft',
            textContent: t.usable ? `  ${t.allowed} of ${details.signingIn} may launch it` : "  Can't be used as it's stored, whatever the rules say",
          }),
        ),
      ),
    ),
  ];
}

/** Why the scope's rules can't be changed here, if they can't. */
function notEditable(details) {
  if (details.editable) return null;
  if (details.readOnly) return 'Read-only: its rules change only by import.';
  return "Retired, or in something retired: its rules are kept as the import left them, and change only by import, or once it's back.";
}

/** A zone's, system's or tool's rules, as last read, with its editor if one is open. */
function scopeView(details) {
  const path = rulePath(details.scope);
  const { own } = details;
  const edit = element('button', { type: 'button', className: 'show-tool', textContent: 'Edit', hidden: !details.editable });
  const why = notEditable(details);
  const view = element(
    'div',
    { className: 'scope-rules' },
    element('div', { className: 'title' }, element('h2', { textContent: capital(place(details.scope)) }), edit),
    why ? element('p', { className: 'soft', textContent: why }) : null,
    details.damagedAbove.length
      ? element('p', {
          className: 'error',
          textContent: `Damaged rules further out, of ${list(details.damagedAbove.map(place))}, shape what it inherits. See there.`,
        })
      : null,
    element('h3', { textContent: 'Its own rules' }),
    own.all
      ? element('div', { className: 'own-all' }, element('p', { textContent: `For all: ${DECISION[own.all.decision]}` }), ...ownMarks(own.all))
      : element('p', { textContent: 'For all: inherited' }),
    ...ownTierView('ROLE', own.roles),
    ...ownTierView('USER', own.users),
    element('h3', { textContent: 'What it inherits' }),
    details.scope.kind === 'ZONE'
      ? element('p', { className: 'soft', textContent: 'Nothing: a zone is as far out as rules go.' })
      : reachingList(details.inherited, 'Nothing: no rule reaches it from further out.'),
    element('h3', { textContent: 'What reaches it' }),
    reachingList(details.effective, 'No rule: nobody may launch what is here, unless a rule closer to the tool allows it.'),
    ...(details.scope.kind === 'TOOL'
      ? details.people.length
        ? peopleOf(details)
        : [element('p', { className: 'soft', textContent: "It can't be launched now, so nobody may, whatever the rules say." })]
      : toolsBelow(details)),
    element('p', { className: 'soft', textContent: `Revision ${details.revision}` }),
  );
  const kept = ruleForms.get(path);
  if (kept) {
    edit.disabled = true;
    view.querySelector('.title').after(kept);
  }
  edit.addEventListener('click', async () => {
    if (cleared || ruleForms.has(path)) return;
    edit.disabled = true;
    let choices;
    try {
      choices = await get('/admin/people');
    } catch (error) {
      edit.disabled = false;
      showError(error);
      return;
    }
    if (cleared || ruleForms.has(path)) return;
    // The view it opened in may have been replaced since, by going to another scope and back, or by a refresh: what's
    // shown is drawn again, with its own Edit button
    const form = rulesEditor(details, choices, (saved) => {
      ruleForms.delete(path);
      form.remove();
      if (saved) reloadRules();
      else if (!cleared && ruleShown?.path === path) byId('rule-scope').replaceChildren(scopeView(ruleShown.details));
    });
    ruleForms.set(path, form);
    view.querySelector('.title').after(form);
    form.querySelector('select, button')?.focus();
  });
  return view;
}

/** What a scope's own block has, said by item, to tell what changed in it. */
function blockItems(own) {
  const items = new Map();
  const said = (rule) => (rule.problem ? 'damaged' : lower(rule.decision));
  items.set('all', own.all ? said(own.all) : 'inherited');
  for (const tier of ['ROLE', 'USER']) {
    const mine = own[TIERS[tier]];
    items.set(TIERS[tier], mine.problem ? 'damaged' : mine.mode === 'REPLACE' ? 'replace' : 'merge');
    for (const rule of mine.rules) {
      const who = tier === 'USER' ? rule.person?.certIdentity ?? "someone who isn't there" : rule.target;
      items.set(`${TIERS[tier]} ${who}`, said(rule));
    }
  }
  return items;
}

function blockChanges(was, now) {
  const before = blockItems(was);
  const after = blockItems(now);
  const changes = [];
  for (const name of new Set([...before.keys(), ...after.keys()])) {
    if (before.get(name) !== after.get(name)) changes.push(`${name} ${before.get(name) ?? 'none'} → ${after.get(name) ?? 'none'}`);
  }
  return changes;
}

/** A damaged rule a save replaces or removes, said with what's wrong and what it becomes. */
function damagedText(d) {
  const what = d.tier === 'ALL' ? 'the rule for all' : d.mode ? `the mode of ${TIERS[d.tier]}` : `${TIERS[d.tier]} ${d.tier === 'USER' ? personText(d.person, d.target) : d.target}`;
  return `${what} (${d.problem}) ${d.becomes ? `becomes ${lower(d.becomes)}` : 'is removed'}`;
}

const names = (people) => list(people.map((p) => p.displayName));

function allAllowText(t) {
  const kept = t.denied.map((k) => `${k.person.displayName}, by ${k.tier === 'USER' ? 'their own Deny' : `a Deny of ${list(k.roles)}`}`);
  return [
    `On ${t.tool.name}, the Allow for all lets ${t.newly.length ? names(t.newly) : 'nobody new'} launch it.`,
    t.already.length ? `${names(t.already)} could already.` : null,
    kept.length ? `Still kept out: ${kept.join('; ')}.` : 'Nobody is kept out by a rule of theirs or their roles\'.',
  ].filter(Boolean).join(' ');
}

/**
 * A form for a scope's whole block: the rule for all, and each tier's mode and rules. What's typed is a draft of the
 * whole block, saved against the revision it started from. After another change it stays, and what changed in the
 * block meanwhile is said; it needs a new preview before it can be saved.
 *
 * @param details the scope's rules, as shown
 * @param choices GET /admin/people: the roles and people rules can be for
 */
function rulesEditor(details, choices, done) {
  let base = details;
  let baseRevision = details.revision;
  const path = rulePath(details.scope);
  let control = null;
  const all = element('select', {}, ...[['', 'Inherit'], ['ALLOW', 'Allow'], ['DENY', 'Deny']].map(([value, text]) => element('option', { value, textContent: text })));
  all.value = details.own.all?.decision ?? '';
  all.addEventListener('input', () => control.changed());

  /** One tier's draft, and its part of the form. */
  function tierPart(tier) {
    const own = () => base.own[TIERS[tier]];
    const draft = {
      mode: own().mode,
      rules: own().rules.map((r) => ({ target: r.target, decision: r.decision, person: r.person, problem: r.problem })),
      /** What was done to the tier that the form says: copied, inherited, or merged again. */
      said: null,
    };
    const set = element('fieldset', { className: `tier ${TIERS[tier]}` });
    const mode = element('select', {}, element('option', { value: 'MERGE', textContent: "Merge with what's inherited" }), element('option', { value: 'REPLACE', textContent: "Replace what's inherited" }));
    mode.addEventListener('input', () => {
      draft.said = draft.mode === 'REPLACE' && mode.value === 'MERGE' ? 'merged' : null;
      draft.mode = mode.value;
      redraw();
    });
    const label = (rule) => (tier === 'USER' ? personText(rule.person, rule.target) : rule.target);
    const inherited = () => base.inherited.filter((r) => r.tier === tier);
    /** The roles or people there are, as rules can be for them. */
    const candidates = () =>
      tier === 'ROLE'
        ? choices.roles.map((r) => ({ target: r.id, text: r.id }))
        : choices.items.map((p) => ({ target: p.id, text: personText(p), person: { id: p.id, certIdentity: p.certIdentity, displayName: p.displayName, signsIn: p.signsIn } }));
    const there = (target) => candidates().some((c) => c.target === target);

    /** {@code quiet} after another change: what the form says of that stays, and the editor asks again by itself. */
    function redraw(quiet = false) {
      mode.value = draft.mode;
      const rows = draft.rules.map((rule, i) => {
        const decision = element('select', {}, element('option', { value: 'ALLOW', textContent: 'Allow' }), element('option', { value: 'DENY', textContent: 'Deny' }));
        decision.value = rule.decision;
        decision.addEventListener('input', () => {
          rule.decision = decision.value;
          control.changed();
        });
        const remove = element('button', { type: 'button', textContent: 'Remove' });
        remove.addEventListener('click', () => {
          draft.rules.splice(i, 1);
          draft.said = null;
          redraw();
        });
        const problem = rule.problem ? ` · damaged: ${rule.problem}` : '';
        const gone = !there(rule.target) ? ` · ${tier === 'USER' ? "they're" : "it's"} not there: remove it to save` : '';
        return element('div', { className: 'rule-row' }, element('span', { textContent: `${label(rule)}${problem}${gone}` }), decision, remove);
      });
      const unused = candidates().filter((c) => !draft.rules.some((r) => r.target === c.target));
      const pick = element('select', {}, element('option', { value: '', textContent: tier === 'ROLE' ? 'Add a rule for a role' : 'Add a rule for someone' }), ...unused.map((c) => element('option', { value: c.target, textContent: c.text })));
      pick.addEventListener('input', () => {
        const chosen = unused.find((c) => c.target === pick.value);
        if (!chosen) return;
        draft.rules.push({ target: chosen.target, decision: 'ALLOW', person: chosen.person });
        draft.said = null;
        redraw();
      });
      const copy = element('button', { type: 'button', textContent: "Replace, keeping what's inherited", hidden: draft.mode === 'REPLACE' });
      copy.addEventListener('click', () => {
        const mine = new Set(draft.rules.map((r) => r.target));
        const copied = inherited().filter((r) => !mine.has(r.target));
        const missing = copied.filter((r) => !there(r.target));
        draft.rules.push(...copied.filter((r) => there(r.target)).map((r) => ({ target: r.target, decision: r.decision, person: r.person })));
        draft.mode = 'REPLACE';
        draft.said = { copied: true, missing: missing.map(label) };
        redraw();
      });
      const inherit = element('button', { type: 'button', textContent: 'Inherit this tier', hidden: draft.mode === 'MERGE' && !draft.rules.length });
      inherit.addEventListener('click', () => {
        draft.mode = 'MERGE';
        draft.rules = [];
        draft.said = 'inherited';
        redraw();
      });
      const notes = [];
      if (draft.said?.copied) {
        notes.push(`What it inherits for ${TIERS[tier]} is now its own, with its own rules first where both have one. Later changes further out no longer reach it for ${TIERS[tier]}.`);
        if (draft.said.missing.length) notes.push(`Left out, as they're not there: ${list(draft.said.missing)}.`);
      }
      if (draft.said === 'inherited') notes.push(`It inherits ${TIERS[tier]}: its own ${ONE[tier]} rules and its mode go.`);
      if (draft.said === 'merged') notes.push(`Merged again: its own rules stay, on top of what it inherits.`);
      if (draft.mode === 'REPLACE' && !draft.rules.length) notes.push(emptyReplacement(tier));
      if (draft.mode === 'MERGE') {
        // What removing one of its own rules lets through from further out
        for (const rule of own().rules) {
          if (draft.rules.some((r) => r.target === rule.target)) continue;
          const from = inherited().find((r) => r.target === rule.target);
          notes.push(
            from
              ? `Without its rule here, ${label(rule)} gets what's inherited: ${DECISION[from.decision]}, from ${place(from.scope)}.`
              : `Without its rule here, ${label(rule)} has no ${ONE[tier]} rule here, as none is inherited.`,
          );
        }
      }
      set.replaceChildren(
        element('legend', { textContent: capital(TIERS[tier]) }),
        mode,
        ...(rows.length ? rows : [element('p', { className: 'soft', textContent: 'No rules of its own' })]),
        pick,
        element('div', { className: 'tier-actions' }, copy, inherit),
        ...notes.map((note) => element('p', { className: 'soft note', textContent: note })),
      );
      if (!quiet) control?.changed();
    }

    return {
      set,
      redraw,
      proposed: () => ({ mode: draft.mode, rules: draft.rules.map(({ target, decision }) => ({ target, decision })) }),
    };
  }

  const roles = tierPart('ROLE');
  const users = tierPart('USER');
  const allDamaged = details.own.all?.problem;

  function proposed() {
    const change = { revision: baseRevision };
    if (all.value) change.all = all.value;
    change.roles = roles.proposed();
    change.users = users.proposed();
    return change;
  }

  function describe(answer, confirm) {
    const shown = [];
    const notice = answer.impact.rules;
    if (notice?.damaged.length) {
      shown.push(confirm('damaged', `Saving writes its whole block, so it replaces or removes each of its damaged rules: ${notice.damaged.map(damagedText).join('; ')}.`));
    }
    shown.push(...impactLines(answer, confirm));
    for (const tool of notice?.allAllow ?? []) shown.push(element('p', { className: 'all-allow', textContent: allAllowText(tool) }));
    return shown;
  }

  async function refresh(superseded, notice) {
    const [now, listing, tree] = await Promise.all([get(`/admin/rules${path}`), get('/admin/people'), get('/admin/rules')]);
    if (superseded()) return false;
    const changes = blockChanges(base.own, now.own);
    base = now;
    baseRevision = now.revision;
    choices = listing;
    roles.redraw(true);
    users.redraw(true);
    // What's around the draft is read again too: the tree's marks, and the scope's rules, inheritance, verdicts and
    // revision. The form moves into the new view as it is
    ruleTree = tree;
    if (ruleShown?.path === path) {
      ruleShown = { path, details: now };
      byId('rule-scope').replaceChildren(scopeView(now));
    }
    showTree();
    const kept = 'Your draft is kept below';
    if (!now.editable) {
      notice.textContent = `Its rules can't be changed here any more. ${notEditable(now)} ${kept}, but can't be saved.`;
      return false;
    }
    notice.textContent = changes.length
      ? `Someone else changed the rules of ${place(now.scope)} meanwhile: ${changes.join(', ')}. ${kept}: review the new preview, and save again.`
      : `Something else changed meanwhile, not these rules. ${kept}: review the new preview, and save again.`;
    return true;
  }

  control = editorForm({
    saveText: 'Save',
    content: [
      element('label', {}, 'For all', all),
      allDamaged ? element('p', { className: 'error', textContent: `For all, damaged: ${allDamaged}.` }) : null,
      roles.set,
      users.set,
    ].filter(Boolean),
    previewPath: () => `/admin/rules${path}/preview`,
    proposed,
    send: (change) => call('PUT', `/admin/rules${path}`, change),
    describe,
    refresh,
    done,
  });
  control.form.classList.add('rules-editor');
  roles.redraw();
  users.redraw();
  return control.form;
}

function treeNode(node) {
  if (node.scope.retired && !byId('show-retired').checked) return null;
  const path = rulePath(node.scope);
  const link = element('a', { href: `#rules${path}`, textContent: node.scope.name });
  if (ruleShown?.path === path) link.setAttribute('aria-current', 'true');
  const marks = [lower(node.scope.kind), node.ownRules ? 'own rules' : null, node.damaged ? 'damaged' : null, node.scope.retired ? 'retired' : null];
  const children = node.children.map(treeNode).filter(Boolean);
  return element(
    'li',
    {},
    link,
    element('span', { className: node.damaged ? 'error' : 'soft', textContent: `  ${marks.filter(Boolean).join(' · ')}` }),
    children.length ? element('ul', { className: 'tree' }, ...children) : null,
  );
}

function showTree() {
  if (!ruleTree) return;
  byId('rules-read-only').hidden = !ruleTree.readOnly;
  byId('rules-editable').hidden = ruleTree.readOnly;
  const zones = ruleTree.zones.map(treeNode).filter(Boolean);
  byId('rules-tree').replaceChildren(...(zones.length ? zones : [element('li', { className: 'soft', textContent: 'No zones' })]));
}

/** The path after #rules in the address, if any. */
const hashPath = () => (window.location.hash.startsWith('#rules/') ? window.location.hash.slice('#rules'.length) : null);

/** Shows a scope's rules, read now. Only the latest request counts. */
async function showScope(path) {
  const number = ++rulesAsked;
  if (!path) {
    ruleShown = null;
    showTree();
    byId('rule-scope').replaceChildren(element('p', { className: 'soft', textContent: 'Pick a zone, system or tool to see its rules.' }));
    return;
  }
  try {
    const details = await get(`/admin/rules${path}`);
    if (cleared || number !== rulesAsked) return;
    showError(null);
    ruleShown = { path, details };
    showTree();
    byId('rule-scope').replaceChildren(scopeView(details));
  } catch (error) {
    if (error?.status === 403) {
      showError(error);
      return;
    }
    if (cleared || number !== rulesAsked) return;
    // What was shown before goes, so that nothing on the page is taken for the scope the address names. An editor
    // open there is kept, and comes back with it
    ruleShown = null;
    showTree();
    byId('rule-scope').replaceChildren(element('p', { className: 'soft', textContent: "These rules couldn't be read. Pick a zone, system or tool again." }));
    showError(error);
  }
}

/** The tree read again, and the scope the address names. */
async function reloadRules() {
  try {
    const tree = await get('/admin/rules');
    if (cleared) return;
    showError(null);
    ruleTree = tree;
    showTree();
    await showScope(hashPath());
  } catch (error) {
    showError(error);
  }
}

byId('show-retired').addEventListener('input', showTree);

/** People, Roles or Rules. Each is read again when it's shown, keeping what's open in it. */
function showTab(name) {
  if (cleared) return;
  for (const tab of document.querySelectorAll('nav.tabs button')) tab.setAttribute('aria-selected', String(tab.dataset.tab === name));
  byId('people-page').hidden = name !== 'people';
  byId('roles-page').hidden = name !== 'roles';
  byId('rules-page').hidden = name !== 'rules';
  // The address names a scope's rules only while they're shown
  if (name !== 'rules' && window.location.hash) window.history.replaceState(null, '', window.location.pathname + window.location.search);
  if (name === 'roles') reloadRoles();
  else if (name === 'rules') reloadRules();
  else reload();
}

for (const tab of document.querySelectorAll('nav.tabs button')) {
  tab.addEventListener('click', () => showTab(tab.dataset.tab));
}

/** A link to rules: from another tab, the tree is read as well. */
window.addEventListener('hashchange', () => {
  if (cleared || !window.location.hash.startsWith('#rules')) return;
  if (byId('rules-page').hidden) showTab('rules');
  else showScope(hashPath());
});

try {
  me = await get('/me');
  byId('user').textContent = me.displayName;
  showList(await get('/admin/people'));
  byId('find').addEventListener('input', showPeople);
  if (window.location.hash.startsWith('#rules')) showTab('rules');
} catch (error) {
  showError(error);
}
