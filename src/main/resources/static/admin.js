// The Admin pages: People and Roles. The API refuses anyone who isn't an admin, on every request, and checks every save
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

function launchItem(launch) {
  const base = launch.variant?.base.name;
  const variant = launch.variant
    ? `A variant of ${base}${launch.variant.limits.length ? `, limited to ${launch.variant.limits.map(limitText).join('; ')}` : ''}. Its own rules decide; whether they may launch ${base} doesn't count.`
    : null;
  const denial = denialText(launch);
  return element(
    'li',
    {},
    element('strong', { textContent: launch.tool.name }),
    element('span', { className: 'soft', textContent: `  ${where(launch)}` }),
    element('p', { className: launch.allowed ? '' : 'soft', textContent: launch.allowed ? 'May launch it' : 'May not launch it' }),
    denial ? element('p', { textContent: denial }) : null,
    variant ? element('p', { className: 'soft', textContent: variant }) : null,
    ...launch.problems.map((problem) => element('p', { className: 'error', textContent: `Nobody can: ${problem}` })),
    launch.denial === 'DEFAULT' ? null : element('p', { className: 'soft', textContent: tierText(launch) }),
    ...launch.sources.map((source) => element('p', { className: 'soft', textContent: `${sourceText(source, launch.tool)}.` })),
    ...(launch.overridden ?? []).map((o) => element('p', { className: 'soft', textContent: `Overridden: ${sourceText(o, launch.tool)}.` })),
  );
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
  byId('people-page').hidden = byId('roles-page').hidden === false;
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
      element('p', { className: 'soft', textContent: 'What it may launch changes only by import, for now.' }),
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

/** People or Roles. Each is read again when it's shown, keeping what's open in it. */
function showTab(name) {
  if (cleared) return;
  for (const tab of document.querySelectorAll('nav.tabs button')) tab.setAttribute('aria-selected', String(tab.dataset.tab === name));
  byId('people-page').hidden = name !== 'people';
  byId('roles-page').hidden = name !== 'roles';
  if (name === 'roles') reloadRoles();
  else reload();
}

for (const tab of document.querySelectorAll('nav.tabs button')) {
  tab.addEventListener('click', () => showTab(tab.dataset.tab));
}

try {
  me = await get('/me');
  byId('user').textContent = me.displayName;
  showList(await get('/admin/people'));
  byId('find').addEventListener('input', showPeople);
} catch (error) {
  showError(error);
}
