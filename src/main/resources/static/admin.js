// The Admin pages: People, for now. Read-only. The API refuses anyone who isn't an admin, on every request.
import { element, get } from '/api.js';

const byId = (id) => document.getElementById(id);
let people = [];
/** Once the API has said the user may no longer see this. Nothing is shown again then, whatever arrives later. */
let cleared = false;
/** Numbers each request for someone's access: only the latest of each person's is shown. */
let asked = 0;

/** Also takes away all that was shown, once the API says the user may no longer see it. */
function showError(error) {
  if (cleared) return;
  byId('error').textContent = error ? error.message : '';
  byId('error').hidden = !error;
  if (error?.status === 403) {
    cleared = true;
    people = [];
    byId('people').replaceChildren();
    byId('recovery').replaceChildren();
    byId('recovery').hidden = true;
    byId('people-page').hidden = true;
  }
}

function place(scope) {
  const retired = scope.retired ? ' (retired)' : '';
  if (scope.kind === 'ZONE') return `zone ${scope.name}${retired}`;
  if (scope.kind === 'SYSTEM') return `system ${scope.name}${retired}`;
  return `tool ${scope.name}${retired}`;
}

/** Where a tool's setting is, said from the tool. */
const from = (scope, tool) => (scope.kind === 'TOOL' && scope.id === tool.id ? 'its own permission' : `inherited from ${place(scope)}`);

function limitText({ parameter, hidden, values, min, max }) {
  if (hidden) return `${parameter}: limited, not shown`;
  const parts = [];
  if (values) parts.push(values.length === 1 ? `${parameter} = ${values[0]}` : `${parameter} one of ${values.join(', ')}`);
  if (min != null && max != null) parts.push(`${min} ≤ ${parameter} ≤ ${max}`);
  else if (min != null) parts.push(`${parameter} ≥ ${min}`);
  else if (max != null) parts.push(`${parameter} ≤ ${max}`);
  return parts.join(', ');
}

const OWN_PERMISSION = { EXPLICIT_LAUNCH: 'this tool needs an Allow of its own', PODMAN: 'a Podman tool needs an Allow of its own' };

function sourceText(source, launch) {
  const { role, scope } = source;
  switch (source.outcome) {
    case 'ALLOWED': {
      const limits = source.limits ? `, limited to ${source.limits.map(limitText).join('; ')}` : '';
      const narrowsNothing = source.limits && launch.unlimited ? '. Another role allows it without limits, so these narrow nothing' : '';
      return `Allowed through ${role}, ${from(scope, launch.tool)}${limits}${narrowsNothing}`;
    }
    case 'DENIED':
      return `${role} denies launching it on ${scope.kind === 'TOOL' ? 'the tool itself' : place(scope)}, overriding what it allows for ${place(source.overrides)}`;
    case 'NEEDS_OWN':
      return `${role} allows ${place(scope)}, but that isn't enough: ${OWN_PERMISSION[launch.ownPermission] ?? 'this tool needs an Allow of its own'}`;
    case 'BROKEN_LIMITS':
      return `${role} would allow it, but its limits don't suit the tool, so it allows nothing: ${source.problem}`;
    default:
      return `${role}: ${source.outcome}`;
  }
}

function launchItem(launch) {
  const where = [launch.zone.name, launch.system?.name].filter(Boolean).join(' / ');
  return element(
    'li',
    {},
    element('strong', { textContent: launch.tool.name }),
    element('span', { className: 'soft', textContent: `  ${where}` }),
    element('p', { className: launch.allowed ? '' : 'soft', textContent: launch.allowed ? 'May launch it' : 'May not launch it' }),
    ...launch.problems.map((problem) => element('p', { className: 'error', textContent: `Nobody can: ${problem}` })),
    ...launch.sources.map((source) => element('p', { className: 'soft', textContent: sourceText(source, launch) })),
  );
}

const LEVEL = { NONE: 'none', REPLAY: 'replay', DOWNLOAD: 'replay and download' };
const capital = (text) => text[0].toUpperCase() + text.slice(1);

/** What this one gives, as each role may give another level. */
function recordingSourceText(source) {
  if (source.role == null) return `Replay, by the default of ${place(source.scope)}: everyone may replay their own.`;
  if (source.level === 'NONE') return `None through ${source.role}, on ${place(source.scope)}, overriding what it gives for ${place(source.overrides)}.`;
  return `${capital(LEVEL[source.level])} through ${source.role}, on ${place(source.scope)}.`;
}

function levelLine(whose, level, sources) {
  return element(
    'p',
    { className: level === 'NONE' ? 'soft' : '' },
    `${whose}: ${LEVEL[level]}.`,
    ...sources.map((source) => ` ${recordingSourceText(source)}`),
  );
}

function settingText({ role, own, others }) {
  const parts = [];
  if (own) parts.push(`own ${LEVEL[own]}`);
  if (others) parts.push(`others' ${LEVEL[others]}`);
  return `${role}: ${parts.join(', ')}`;
}

function recordingItem(rights) {
  const tool = rights.scope.kind === 'TOOL';
  const where = rights.zone ? [rights.zone.name, rights.system?.name].filter(Boolean).join(' / ') : null;
  return element(
    'li',
    {},
    element('strong', { textContent: place(rights.scope) }),
    tool
      ? element('p', {
          className: 'soft',
          textContent: `Their roles' settings for this tool count wherever a recording of it was launched: ${rights.settings.map(settingText).join('; ')}.`
            + (where ? ` What it inherits goes by where each was launched; below, for those launched where it is now, ${where}. Moving it doesn't move access to its earlier recordings` : ''),
        })
      : null,
    where || !tool ? levelLine('Their own', rights.own, rights.ownSources) : null,
    where || !tool ? levelLine("Others'", rights.others, rights.othersSources) : null,
  );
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
    element('p', { className: 'soft', textContent: 'Being an admin gives no rights to tools or recordings.' }),
    element('p', {
      textContent: person.manageTerminals ? `Manages all terminals, through ${person.manageRoles.join(', ')}` : "Doesn't manage others' terminals",
    }),
    element('h3', { textContent: 'Tools' }),
    access.launches.length
      ? element('ul', { className: 'list' }, ...access.launches.map(launchItem))
      : element('p', { className: 'soft', textContent: 'No role of theirs allows a tool' }),
    element('h3', { textContent: 'Recordings' }),
    element('p', {
      className: 'soft',
      textContent: 'A recording goes by where its tool was when it was launched, and by any setting for the tool itself.',
    }),
    access.recordings.length
      ? element('ul', { className: 'list' }, ...access.recordings.map(recordingItem))
      : element('p', { className: 'soft', textContent: "They may replay no one's recordings, not even their own" }),
    element('p', { className: 'soft', textContent: `Revision ${access.revision}` }),
  );
}

function marks(person) {
  return [
    person.enabled ? null : 'disabled',
    person.recoveryAdmin ? 'recovery admin' : person.admin ? 'admin' : null,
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

function personItem(person) {
  const button = element('button', { type: 'button', className: 'show-tool', textContent: 'Access' });
  button.setAttribute('aria-expanded', 'false');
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
      button,
    ),
  );
  button.addEventListener('click', () => toggle(item, person, button));
  return item;
}

function showPeople() {
  const find = byId('find').value.trim().toLowerCase();
  const matching = people.filter((p) => !find || p.displayName.toLowerCase().includes(find) || p.certIdentity.toLowerCase().includes(find));
  byId('people').replaceChildren(...matching.map(personItem));
}

try {
  const me = await get('/me');
  byId('user').textContent = me.displayName;
  const list = await get('/admin/people');
  people = list.items;
  const recovery = list.recoveryAdmin;
  byId('recovery').hidden = !recovery || recovery.stored;
  if (recovery && !recovery.stored) {
    byId('recovery').textContent = `The settings name ${recovery.certIdentity} as an admin, but there's no user with that identity, so nobody can sign in with it yet. Import a file that has that user.`;
  }
  byId('people-page').hidden = false;
  showPeople();
  byId('find').addEventListener('input', showPeople);
} catch (error) {
  showError(error);
}
