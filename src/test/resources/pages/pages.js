// What the pages do when things happen in an unusual order. See harness.js.
const WINDOW = 256 * 1024;
const MAY_BE_LOST = 'Connected. Some of your input may not have reached the tool: check before you continue';

/** A zone or system, as in the API. Its ID is made from the name here. */
const place = (name) => name && { id: name.toLowerCase().replaceAll(' ', '-'), name };
const running = (more) => ({ id: 't1', toolId: 'echo', toolName: 'Echo', zone: place('General'), state: 'RUNNING', createdAt: '2026-01-01T00:00:00Z', ...more });
const endButton = () => document.querySelector('#running .actions button');
const openLink = () => document.querySelector('#running a');

/** The start page with one running terminal. */
async function start(page) {
  (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
  (await page.request('GET', '/tools')).answer(200, { items: [] });
  await answer(page, await list(page), [running()]);
  await page.until('the list', openLink);
}

/** A refresh: its two requests. */
const list = async (page) => [await page.request('GET', '/terminals?'), await page.request('GET', '/recordings')];

async function answer(page, [terminals, recordings], items) {
  terminals.answer(200, { items });
  recordings.answer(200, { items: [] });
  await page.sleep(50);
}

const refresh = () => document.dispatchEvent(new Event('visibilitychange'));

const shows = (page, ending) => {
  page.equal(endButton().disabled, ending);
  page.equal(openLink() === null, ending);
  page.equal(page.text('running').includes('ending'), ending);
};

/** By default, changes at 1, 10 and 30 seconds, the second in two parts, and the end at 40. */
const RECORDED = [[1, 'o', 'a'], [10, 'o', 'b'], [10.05, 'o', 'c'], [30, 'o', 'd'], [40, 'o', '']];

const asciicast = (events, header) =>
  [{ version: 2, width: 80, height: 24, ...header }, ...events].map((line) => JSON.stringify(line)).join('\n');

const RECORDING = { id: 'r1', toolId: 'echo', toolName: 'Echo', zone: place('General'), startedAt: '2026-01-02T03:04:05.678Z', durationMillis: 40000, actions: ['REPLAY', 'DOWNLOAD'] };

/** Opens a recording, and goes from its end, which it shows first, to its start. */
async function replay(page, events, recording) {
  await openReplay(page, events, recording);
  rewind();
}

function rewind(on = document) {
  const position = on.getElementById('position');
  position.value = 0;
  position.dispatchEvent(new Event('input'));
}

async function openReplay(page, events = RECORDED, recording = { state: 'COMPLETE' }) {
  (await page.request('GET', '/recordings/1')).answer(200, { ...RECORDING, ...recording });
  (await page.request('GET', '/recordings/1/content')).answer(200, asciicast(events));
  await page.until('the recording', () => !document.getElementById('forward').disabled);
}

/** Waits until xterm.js shows that as the first line. */
const line = (page, expected) =>
  page.until(`"${expected}" on the screen`, () => {
    const { active } = page.terminal.buffer;
    return active.getLine(active.baseY).translateToString(true) === expected;
  });

/** Plays the recording by the given milliseconds, in frames of 50, as if they had passed. */
function clock() {
  let now = 0;
  let frame;
  performance.now = () => now;
  window.requestAnimationFrame = (next) => {
    frame = next;
    return 0;
  };
  return (millis) => {
    for (const end = now + millis; now < end; ) {
      now += 50;
      frame(now);
    }
  };
}

/** The default recording, with a clock of its own, and pauses of half a second when fast. */
async function timed(page, events) {
  const pass = clock();
  await replay(page, events);
  document.getElementById('pause').value = '0.5';
  const at = (screen, status) => {
    page.equal(page.screen, screen);
    page.equal(page.text('status'), `${status} / 00:40`);
  };
  return { pass, at };
}

const click = (id) => document.getElementById(id).click();
const hidden = (id) => document.getElementById(id).hidden;
const downloadButton = (type) => [...document.querySelectorAll('.menu button')].find((b) => b.textContent.endsWith(`(.${type})`));
const clickDownload = (type) => downloadButton(type).click();

/** Chooses a file, as the user would, and waits until it was read. */
async function open(page, content, name = 'mine.cast', on = document) {
  const input = on.getElementById('file');
  const chosen = new DataTransfer();
  chosen.items.add(new File([content], name));
  input.files = chosen.files;
  input.dispatchEvent(new Event('change'));
  await page.until('the file was read', () => input.value === '');
}

/** The files the page saves from now on, instead of saving them. */
function saved() {
  const files = [];
  const blobs = new Map();
  const create = URL.createObjectURL;
  URL.createObjectURL = (blob) => {
    const url = create.call(URL, blob);
    blobs.set(url, blob);
    return url;
  };
  HTMLAnchorElement.prototype.click = function () {
    files.push({ name: this.download, blob: blobs.get(this.href), url: this.href });
  };
  return files;
}

async function mayDownload(page) {
  await page.until('the menu', () => !hidden('download'));
}

/** What has to be there before the page starts, by check. */

/** Someone, as GET /admin/people has them. */
const person = (name, identity, more) => ({
  id: name.toLowerCase(), certIdentity: identity, displayName: name, enabled: true, signsIn: true, roles: [], admin: false,
  recoveryAdmin: false, adminRoles: [], kind: 'USER', kindRoles: [], manageTerminals: false, manageRoles: [], ...more,
});
const ALICE = person('Alice', 'alice@example.com', { roles: ['staff'], admin: true, recoveryAdmin: true, manageTerminals: true, manageRoles: ['staff'] });
const BOB = person('Bob', 'Bob@Example.com', { roles: ['support'] });
const ROLES = [
  { id: 'staff', admin: false, reviewer: false, manageTerminals: true },
  { id: 'support', admin: false, reviewer: true, manageTerminals: false },
  { id: 'admins', admin: true, reviewer: false, manageTerminals: false },
];
const PEOPLE = {
  revision: '13-87ec6580', readOnly: false, roles: ROLES, recoveryAdmin: { certIdentity: 'alice@example.com', stored: true },
  items: [ALICE, BOB],
};
const GENERAL = { kind: 'ZONE', id: 'general', zone: 'general', name: 'General', retired: false };
const accessOf = (who, more) => ({ revision: '13-87ec6580', person: who, launches: [], ...more });

async function openAdmin(page, people = PEOPLE) {
  (await page.request('GET', '/me')).answer(200, { id: 'alice', displayName: 'Alice', roles: [], admin: true });
  (await page.request('GET', '/admin/people')).answer(200, people);
  await page.until('the people', () => document.querySelectorAll('#people > li').length);
}

const personItem = (name) => [...document.querySelectorAll('#people > li')].find((li) => li.querySelector('strong').textContent === name);
const buttonOf = (name, text) => [...personItem(name).querySelectorAll('button')].find((b) => b.textContent === text);
const accessButton = (name) => buttonOf(name, 'Access');
const expanded = (name) => accessButton(name).getAttribute('aria-expanded');
const details = (name) => personItem(name).querySelectorAll('.person');

/** What a change does, as a preview has it. */
const impactOf = (more) => ({
  needs: [], newAdmins: [], lostAdmins: [], ownAdminLost: false, disabled: [], runningTerminals: 0, exposure: 0,
  exposureCapped: false, exposedPeople: [], ...more,
});
const previewOf = (impact, more) => ({ revision: '13-87ec6580', changed: true, impact: impactOf(impact), ...more });
const conflict = (code, more) => ({ title: 'Conflict', status: 409, code, detail: 'Refused', ...more });

const editorOf = (name) => personItem(name).querySelector('form.editor');
const saveButton = (form) => form.querySelector('button[type=submit]');
const boxFor = (form, kind) => form.querySelector(`input[data-confirm="${kind}"]`);

function type(input, value) {
  input.value = value;
  input.dispatchEvent(new Event('input'));
}

function tick(box, checked = true) {
  box.checked = checked;
  box.dispatchEvent(new Event(box.dataset.confirm ? 'change' : 'input'));
}

const roleBox = (form, role) => form.querySelector(`fieldset input[value="${role}"]`);

/** Opens Bob's editor, and answers its first preview, of no change. */
async function editBob(page) {
  await openAdmin(page);
  buttonOf('Bob', 'Edit').click();
  const first = await page.request('POST', '/admin/people/bob/preview');
  page.equal(first.text, '{"revision":"13-87ec6580"}');
  first.answer(200, previewOf({}, { changed: false }));
  const form = editorOf('Bob');
  await page.until('nothing to save', () => form.textContent.includes('Nothing to save'));
  page.equal(saveButton(form).disabled, true);
  return form;
}

/** A role, as GET /admin/roles has it. */
const roleOf = (id, more) => ({
  id, admin: false, reviewer: false, kind: more?.admin ? 'ADMIN' : more?.reviewer ? 'REVIEWER' : 'USER', manageTerminals: false,
  members: [], settings: [], ...more,
});
const memberOf = ({ id, certIdentity, displayName }) => ({ id, certIdentity, displayName, signsIn: true });
const VERIFY = { kind: 'TOOL', id: 'verify', zone: 'general', name: 'Verify', retired: false };
const OLD = { kind: 'TOOL', id: 'old', zone: 'general', name: 'Old', retired: true };
const REPORTING = { parameter: 'database', hidden: false, values: ['reporting'] };
const ROLE_LIST = {
  revision: '13-87ec6580', readOnly: false,
  items: [
    roleOf('staff', {
      description: 'Everyone here', manageTerminals: true, members: [memberOf(ALICE)],
      settings: [
        { scope: GENERAL, retired: false, launch: 'ALLOW' },
        { scope: VERIFY, retired: false, launch: 'DENY', problem: "its launch rule isn't valid, so it denies" },
        { scope: OLD, retired: true, launch: 'DENY' },
      ],
    }),
    roleOf('support', { reviewer: true, members: [memberOf(BOB)] }),
    roleOf('admins', { admin: true }),
  ],
};
/** What removing support takes away, as a preview has it. */
const PURGE = { kind: 'TOOL', id: 'purge', zone: 'general', name: 'Purge', retired: false };
/** Without support, Bob falls through to the rule for everyone, which denies Verify; and staff's Allow lets him in. */
const BOB_LAUNCHES = [
  { tool: VERIFY, zone: { id: 'general', name: 'General' }, allowed: false, because: 'RULES', sources: [{ tier: 'ALL', decision: 'DENY', scope: GENERAL, inherited: true }] },
  { tool: PURGE, zone: { id: 'general', name: 'General' }, allowed: true, because: 'RULES', sources: [{ tier: 'ROLE', role: 'staff', decision: 'ALLOW', scope: PURGE, inherited: false }] },
];
const REMOVAL = {
  needs: ['REMOVAL'],
  launches: [{ certIdentity: 'Bob@Example.com', changes: BOB_LAUNCHES }],
  removal: {
    role: 'support', members: [memberOf(BOB), memberOf(ALICE)],
    settings: [{ scope: GENERAL, retired: false, launch: 'ALLOW' }, { scope: OLD, retired: true, launch: 'DENY' }],
    losses: [
      {
        member: memberOf(BOB), otherRoles: ['staff'], admin: false, manageTerminals: false, kindBefore: 'REVIEWER', kindAfter: 'USER',
        launches: BOB_LAUNCHES,
      },
      { member: memberOf(ALICE), otherRoles: ['staff'], admin: false, manageTerminals: false, kindBefore: 'USER', kindAfter: 'USER', launches: [] },
    ],
  },
};

async function openRoles(page, listed = ROLE_LIST) {
  await openAdmin(page);
  document.querySelector('nav.tabs [data-tab=roles]').click();
  (await page.request('GET', '/admin/roles', true)).answer(200, listed);
  await page.until('the roles', () => document.querySelectorAll('#roles > li').length);
}

const roleItem = (id) => [...document.querySelectorAll('#roles > li')].find((li) => li.querySelector('strong').textContent === id);
const roleButton = (id, text) => [...roleItem(id).querySelectorAll('.row button')].find((b) => b.textContent === text);
const roleForm = (id) => roleItem(id).querySelector('form.editor');

/** Opens a role's editor, and answers its first preview, of no change. */
async function editRole(page, id) {
  await openRoles(page);
  roleButton(id, 'Edit').click();
  const first = await page.request('POST', `/admin/roles/${id}/preview`);
  page.equal(first.text, '{"revision":"13-87ec6580"}');
  first.answer(200, previewOf({}, { changed: false }));
  const form = roleForm(id);
  await page.until('nothing to save', () => form.textContent.includes('Nothing to save'));
  return form;
}

// Rules

const OPS = { kind: 'SYSTEM', id: 'general/ops', zone: 'general', system: 'ops', name: 'Ops', retired: false };
const CHECK = { kind: 'TOOL', id: 'check', zone: 'general', system: 'ops', name: 'Check', retired: false };
const OLD_ZONE = { kind: 'ZONE', id: 'old', zone: 'old', name: 'Old zone', retired: true };
const node = (scope, more, ...children) => ({ scope, ownRules: false, damaged: false, children, ...more });
const RULE_TREE = {
  revision: '13-87ec6580', readOnly: false,
  zones: [node(GENERAL, { ownRules: true }, node(OPS, { damaged: true }, node(CHECK, { ownRules: true })), node(OLD, { ownRules: true })), node(OLD_ZONE)],
};
const rulePerson = (p, signsIn = true) => ({ id: p.id, certIdentity: p.certIdentity, displayName: p.displayName, signsIn });
const tierOf = (mode, rules = [], more) => ({ mode, ineffective: false, rules, ...more });
const ownRule = (tier, target, decision, more) => ({ tier, ...(target ? { target } : {}), decision, ineffective: false, ...more });
const reaching = (tier, target, decision, scope, more) => ({ tier, ...(target ? { target } : {}), decision, scope, ...more });
/** A scope's rules, as GET /admin/rules/… has them. */
const rulesOf = (scope, own, more) => ({
  revision: '13-87ec6580', readOnly: false, scope, editable: true,
  own: { roles: tierOf('MERGE'), users: tierOf('MERGE'), damaged: false, ...own },
  inherited: [], effective: [], damagedAbove: [], people: [], tools: [], signingIn: 2, ...more,
});
const UNREADABLE = "it isn't valid, so it denies";
const treeLink = (name) => [...document.querySelectorAll('#rules-tree a')].find((a) => a.textContent === name);
const scopeText = () => document.getElementById('rule-scope').textContent;
const rulesEdit = () => [...document.querySelectorAll('#rule-scope .title button')].find((b) => b.textContent === 'Edit');
const tierSet = (form, tier) => form.querySelector(`fieldset.tier.${tier}`);
const rowOf = (form, tier, label) => [...tierSet(form, tier).querySelectorAll('.rule-row')].find((r) => r.querySelector('span').textContent.startsWith(label));
const buttonIn = (within, text) => [...within.querySelectorAll('button')].find((b) => b.textContent === text);
const notesOf = (form, tier) => [...tierSet(form, tier).querySelectorAll('.note')].map((p) => p.textContent);

function choose(select, value) {
  select.value = value;
  select.dispatchEvent(new Event('input'));
}

async function openRules(page, tree = RULE_TREE) {
  await openAdmin(page);
  document.querySelector('nav.tabs [data-tab=rules]').click();
  (await page.request('GET', '/admin/rules', true)).answer(200, tree);
  await page.until('the tree', () => document.querySelectorAll('#rules-tree a').length);
}

/** Picks a scope in the tree, and answers for its rules. */
async function pickScope(page, name, path, details) {
  const before = document.querySelector('#rule-scope .scope-rules');
  treeLink(name).click();
  const asked = await page.request('GET', '/admin/rules/');
  page.equal(asked.path, `/admin/rules${path}`);
  asked.answer(200, details);
  await page.until('its rules', () => {
    const shown = document.querySelector('#rule-scope .scope-rules');
    return shown && shown !== before;
  });
}

/** Opens the editor of a scope's rules, and answers its first preview, of no change. */
async function editRules(page, name, path, details) {
  await openRules(page);
  await pickScope(page, name, path, details);
  rulesEdit().click();
  (await page.request('GET', '/admin/people', true)).answer(200, PEOPLE);
  const form = await page.until('the editor', () => document.querySelector('#rule-scope form.editor'));
  (await page.request('POST', `/admin/rules${path}/preview`)).answer(200, previewOf({}, { changed: false }));
  await page.until('nothing to save', () => form.textContent.includes('Nothing to save'));
  return form;
}

/** The next preview's request, once what was changed has settled, answered with {@code answer}. */
async function previewed(page, path, answer = previewOf({})) {
  const asked = await page.request('POST', `/admin/rules${path}/preview`);
  asked.answer(200, answer);
  return asked.text;
}

export const prepare = {
  'player: plays the file chosen on the start page'() {
    window.opener = { openedFiles: new Map([['', { file: new File([asciicast(RECORDED)], 'chosen.cast') }]]) };
  },
};

export const checks = {
  async 'list: an answer from before End does not undo it'(page) {
    await start(page);
    refresh();
    const old = await list(page);
    endButton().click();
    (await page.request('DELETE', '/terminals/t1')).answer(202, running());
    const current = await list(page);
    await answer(page, current, [running({ terminationReason: 'USER_REQUEST' })]);
    shows(page, true);
    await answer(page, old, [running()]);
    shows(page, true);
    // It still looks again, until it's gone
    await answer(page, await list(page), []);
    page.equal(document.getElementById('running-section').hidden, true);
    await page.sleep(800);
    page.equal(page.waiting('GET', '/terminals?'), false);
  },

  async 'list: nor does one that comes while End is on its way'(page) {
    await start(page);
    refresh();
    const old = await list(page);
    endButton().click();
    await answer(page, old, [running()]);
    shows(page, true);
  },

  async 'list: goes on looking after a failure'(page) {
    await start(page);
    endButton().click();
    (await page.request('DELETE', '/terminals/t1')).answer(202, running());
    for (const request of await list(page)) request.answer(503, { detail: 'Try later' });
    await page.until('the error', () => page.text('error') === 'Try later');
    shows(page, true);
    await answer(page, await list(page), []);
    page.equal(document.getElementById('error').hidden, true);
    page.equal(document.getElementById('running-section').hidden, true);
  },

  async 'list: End can be repeated if it failed'(page) {
    await start(page);
    endButton().click();
    // At once, before anything is answered
    shows(page, true);
    (await page.request('DELETE', '/terminals/t1')).answer(500, { detail: 'No' });
    await page.until('the error', () => page.text('error') === 'No');
    shows(page, false);
    await answer(page, await list(page), [running()]);
    page.equal(page.text('error'), 'No');
    shows(page, false);
  },

  async 'terminal: End stops a paste, and says so'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.type('p'.repeat(2 * WINDOW));
    page.equal(socket.sent, WINDOW);
    document.getElementById('end').click();
    socket.room(32768);
    page.equal(socket.sent, WINDOW);
    (await page.request('DELETE', '/terminals/1')).answer(202, {});
    await page.until('Ending', () => page.text('status') === 'Ending');
    socket.room(32768);
    page.type('x');
    page.equal(socket.sent, WINDOW);
    socket.message({ type: 'exit', state: 'TERMINATED', terminationReason: 'USER_REQUEST' });
    page.equal(page.text('status'), "Ended at your request. Some of your input didn't reach the tool");
  },

  async 'terminal: a paste goes on if End failed'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.type('p'.repeat(2 * WINDOW));
    document.getElementById('end').click();
    socket.room(32768);
    (await page.request('DELETE', '/terminals/1')).answer(500, { detail: 'No' });
    await page.until('the error', () => page.text('status') === 'No');
    page.equal(socket.sent, WINDOW + 32768);
    page.equal(document.getElementById('end').disabled, false);
    socket.room(WINDOW);
    page.equal(socket.sent, 2 * WINDOW);
  },

  async 'terminal: why it ended stays, even if the answer to End comes later'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    document.getElementById('end').click();
    const request = await page.request('DELETE', '/terminals/1');
    socket.message({ type: 'exit', state: 'TERMINATED', terminationReason: 'ADMIN_REQUEST' });
    request.answer(202, {});
    await page.sleep(100);
    page.equal(page.text('status'), 'Ended by an administrator');
  },

  async 'terminal: shows that it is ending when it is opened'(page) {
    const socket = await page.connection();
    (await page.request('GET', '/terminals/1')).answer(200, running({ terminationReason: 'IDLE_TIMEOUT' }));
    await page.until('Ending', () => page.text('status') === 'Ending');
    socket.open(WINDOW);
    page.type('x');
    page.equal(socket.sent, 0);
    page.equal(page.text('status'), 'Ending');
    page.equal(document.getElementById('end').disabled, true);
  },

  async 'terminal: shows that it is not recorded'(page) {
    const socket = await page.connection();
    page.equal(document.getElementById('unrecorded').hidden, true);
    (await page.request('GET', '/terminals/1')).answer(200, running({ recorded: false }));
    await page.until('Not recorded', () => !document.getElementById('unrecorded').hidden);
    page.equal(page.text('unrecorded'), 'Not recorded');
    // Also once it's over
    socket.open(WINDOW);
    socket.message({ type: 'exit', state: 'EXITED', exitCode: 0 });
    page.equal(document.getElementById('unrecorded').hidden, false);
  },

  async 'terminal: a recording that the user may not replay is one'(page) {
    await page.connection();
    // No recordingId
    (await page.request('GET', '/terminals/1')).answer(200, running({ recorded: true }));
    await page.until('the title', () => page.text('title') === 'Echo');
    page.equal(document.getElementById('unrecorded').hidden, true);
  },

  async 'terminal: does not call it unrecorded while that is not known'(page) {
    await page.connection();
    (await page.request('GET', '/terminals/1')).answer(200, running({ state: 'STARTING' }));
    await page.until('the title', () => page.text('title') === 'Echo');
    page.equal(document.getElementById('unrecorded').hidden, true);
  },

  async 'terminal: sends only what there is room for'(page) {
    const socket = await page.connection();
    socket.open();
    page.type('p'.repeat(WINDOW));
    page.equal(socket.sent, 0);
    socket.room(1000);
    page.equal(socket.sent, 1000);
    socket.room(500);
    page.equal(socket.sent, 1500);
  },

  async 'terminal: warns only if input may be lost'(page) {
    let socket = await page.connection();
    const reconnect = async (room) => {
      const previous = socket;
      previous.drop(1006);
      socket = await page.connection(previous);
      socket.open(room);
    };
    socket.open();
    await reconnect(1000);
    page.equal(page.text('status'), 'Connected');
    await reconnect(WINDOW);
    page.equal(page.text('status'), 'Connected');
    page.type('x');
    socket.room(1);
    await reconnect(WINDOW);
    page.equal(page.text('status'), 'Connected');
    page.type('y');
    await reconnect(WINDOW);
    page.equal(page.text('status'), MAY_BE_LOST);
    page.type('z');
    page.equal(page.text('status'), 'Connected');
  },

  async 'terminal: says if another tab made it discard input'(page) {
    const socket = await page.connection();
    socket.open(1000);
    page.type('p'.repeat(5000));
    socket.drop(4409);
    page.equal(page.text('status'), 'Opened in another tab. Some of your input was discarded');
    // The session itself goes on there
    page.equal(page.text('over'), 'Disconnected');
  },

  async 'terminal: shows clearly that it has ended'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.equal(document.getElementById('over').hidden, true);
    page.equal(document.body.classList.contains('over'), false);
    socket.message({ type: 'exit', state: 'EXITED', exitCode: 0 });
    page.equal(document.getElementById('over').hidden, false);
    page.equal(document.body.classList.contains('over'), true);
    page.equal(page.text('over'), 'Session ended');
    page.equal(page.text('status'), 'Finished with exit code 0');
  },

  async 'terminal: shows why it ended while it was not connected'(page) {
    const socket = await page.connection();
    socket.drop(4404);
    // The page asks for its name first
    await page.request('GET', '/terminals/1');
    (await page.request('GET', '/terminals/1')).answer(200, { state: 'TERMINATED', terminationReason: 'IDLE_TIMEOUT' });
    await page.until('the end', () => page.text('over') === 'Session ended');
    page.equal(page.text('status'), 'Ended because nothing happened for too long');
  },

  async "terminal: does not say that another user's has ended while it runs"(page) {
    const socket = await page.connection();
    socket.drop(4404);
    await page.request('GET', '/terminals/1');
    // Administrators can look it up, but not open it
    (await page.request('GET', '/terminals/1')).answer(200, running());
    await page.until('the end', () => page.text('over') === 'Disconnected');
    page.equal(page.text('status'), "Still running, but it can't be opened here");
  },

  async 'replay: opens at the end, and plays from the start'(page) {
    const pass = clock();
    await openReplay(page);
    page.equal(`${page.screen} ${page.text('status')}`, 'abcd 00:40 / 00:40');
    page.equal(document.getElementById('play').title, 'Play from the start');
    click('back');
    page.equal(page.screen, 'abc');
    click('forward');
    click('forward');
    page.equal(page.text('status'), '00:40 / 00:40');
    click('play');
    page.equal(`${page.screen} ${page.text('status')}`, ' 00:00 / 00:40');
    pass(1000);
    page.equal(page.screen, 'a');
  },

  async 'replay: steps from change to change'(page) {
    await replay(page);
    const steps = [
      ['forward', 'a', '00:01 / 00:40'],
      ['forward', 'abc', '00:10 / 00:40'],
      ['forward', 'abcd', '00:30 / 00:40'],
      ['forward', 'abcd', '00:40 / 00:40'],
      ['back', 'abc', '00:10 / 00:40'],
      ['back', 'a', '00:01 / 00:40'],
      ['back', '', '00:00 / 00:40'],
      ['back', '', '00:00 / 00:40'],
    ];
    for (const [button, screen, status] of steps) {
      click(button);
      page.equal(page.screen, screen);
      page.equal(page.text('status'), status);
    }
  },

  async 'replay: goes on playing after a step'(page) {
    await replay(page);
    const play = document.getElementById('play');
    click('play');
    click('forward');
    click('forward');
    page.equal(page.screen, 'abc');
    page.equal(play.title, 'Pause');
    // Not to the change it has only just reached
    click('back');
    page.equal(page.screen, 'a');
    page.equal(play.title, 'Pause');
    click('play');
    page.equal(play.title, 'Play');
  },

  async 'replay: 100 ms is one change, however it is rounded'(page) {
    await replay(page, [[0, 'o', 'a'], [1, 'o', 'b'], [1.1, 'o', 'c'], [10, 'o', 'd'], [10.1, 'o', 'e'], [10.201, 'o', 'f']]);
    page.equal(page.screen, 'a');
    for (const screen of ['abc', 'abcde', 'abcdef']) {
      click('forward');
      page.equal(page.screen, screen);
    }
    for (const screen of ['abcde', 'abc', 'a', 'a']) {
      click('back');
      page.equal(page.screen, screen);
    }
  },

  async 'replay: steps past times that go backwards'(page) {
    await replay(page, [[10, 'o', 'a'], [9, 'o', 'b'], [20, 'o', 'c']]);
    click('forward');
    page.equal(page.screen, 'ab');
    click('forward');
    page.equal(page.screen, 'abc');
  },

  async 'replay: steps from inside a change'(page) {
    await replay(page);
    const position = document.getElementById('position');
    const drag = () => {
      position.value = 10.02;
      position.dispatchEvent(new Event('input'));
      page.equal(page.screen, 'ab');
    };
    drag();
    click('forward');
    page.equal(page.screen, 'abc');
    drag();
    click('back');
    page.equal(page.screen, 'a');
  },

  async 'replay: steps without any output'(page) {
    await replay(page, []);
    click('forward');
    page.equal(page.text('status'), '00:40 / 00:40');
    click('back');
    page.equal(page.text('status'), '00:00 / 00:40');
  },

  async 'replay: back at 16x skips the last 16 seconds'(page) {
    await replay(page);
    document.getElementById('speed').value = '16';
    click('forward');
    click('forward');
    click('forward');
    click('play');
    click('back');
    page.equal(page.screen, 'abc');
    click('back');
    page.equal(page.screen, '');
  },

  async 'replay: back reaches a change from exactly a second ago'(page) {
    await replay(page, [[1.2, 'o', 'a'], [17.2, 'o', 'b'], [30, 'o', 'c']]);
    document.getElementById('speed').value = '16';
    click('forward');
    click('forward');
    click('play');
    click('back');
    page.equal(page.screen, 'a');
  },

  async 'replay: fast forward shortens pauses, at any speed'(page) {
    const { pass, at } = await timed(page);
    click('fast-forward');
    pass(450);
    at('', '00:00');
    pass(50);
    at('a', '00:01');
    // The second part of the change follows in its own time
    pass(500);
    at('ab', '00:10');
    pass(100);
    at('abc', '00:10');
    document.getElementById('speed').value = '4';
    pass(400);
    at('abc', '00:11');
    pass(100);
    at('abcd', '00:30');
    // Nothing happens until the end either
    pass(500);
    at('abcd', '00:40');
    page.equal(document.getElementById('play').title, 'Play from the start');
  },

  async 'replay: fast shortens pauses to 0.1 seconds by default'(page) {
    const pass = clock();
    await replay(page);
    page.equal(document.getElementById('pause').value, '0.1');
    click('fast-forward');
    pass(50);
    page.equal(page.screen, '');
    pass(50);
    page.equal(page.screen, 'a');
    // Three more pauses, and the change in two parts
    pass(400);
    page.equal(`${page.screen} ${page.text('status')}`, 'abcd 00:40 / 00:40');
  },

  async 'replay: the user sets the longest pause'(page) {
    const { pass, at } = await timed(page);
    const pause = document.getElementById('pause');
    pause.value = '2';
    click('forward');
    click('fast-forward');
    pass(1950);
    at('a', '00:02');
    // A step starts a new pause
    click('forward');
    pass(1900);
    at('abc', '00:11');
    pass(100);
    at('abcd', '00:30');
    click('back');
    pause.value = '';
    pass(50);
    at('abc', '00:10');
    pass(50);
    at('abcd', '00:30');
  },

  async 'replay: plays backward from the end'(page) {
    const { pass, at } = await timed(page);
    click('backward');
    at('abcd', '00:40');
    pass(9900);
    at('abcd', '00:30');
    pass(200);
    at('abc', '00:29');
    pass(19800);
    at('abc', '00:10');
    pass(200);
    at('a', '00:09');
    pass(10000);
    at('', '00:00');
    page.equal(document.getElementById('play').title, 'Play');
  },

  async 'replay: fast backward shortens pauses'(page) {
    const { pass, at } = await timed(page);
    click('fast-backward');
    pass(450);
    at('abcd', '00:39');
    pass(100);
    at('abc', '00:29');
    pass(650);
    at('a', '00:09');
    pass(550);
    at('', '00:00');
    pass(500);
    at('', '00:00');
    page.equal(document.getElementById('play').title, 'Play');
  },

  async 'replay: steps while playing backward'(page) {
    const { pass, at } = await timed(page);
    click('backward');
    click('back');
    at('abc', '00:29');
    pass(1000);
    at('abc', '00:28');
    click('forward');
    at('abcd', '00:40');
    click('back');
    click('back');
    at('a', '00:09');
    pass(100);
    at('a', '00:09');
    click('forward');
    at('abc', '00:29');
    click('back');
    click('back');
    at('', '00:00');
  },

  async 'replay: backward shows each change at 16x'(page) {
    const { pass } = await timed(page, [[1, 'o', 'a'], [1.15, 'o', 'b'], [1.3, 'o', 'c']]);
    document.getElementById('speed').value = '16';
    const seen = new Set();
    click('backward');
    for (let i = 0; i < 100; i++) {
      pass(50);
      seen.add(page.screen);
    }
    page.equal([...seen].join(), 'abc,ab,a,');
    page.equal(document.querySelector('.active'), null);
  },

  async 'replay: back before the first change goes to the start'(page) {
    const { pass, at } = await timed(page, [[10, 'o', 'a']]);
    click('backward');
    click('back');
    at('', '00:09');
    pass(5000);
    at('', '00:04');
    click('back');
    at('', '00:00');
  },

  async 'replay: back without any output goes to the start'(page) {
    const { pass, at } = await timed(page, []);
    click('backward');
    pass(5000);
    click('back');
    at('', '00:00');
  },

  async 'replay: switches between ways of playing where it is'(page) {
    const { pass, at } = await timed(page);
    const active = () => [...document.querySelectorAll('.active')].map((b) => `${b.id} ${b.title}`).join();
    click('fast-forward');
    page.equal(active(), 'fast-forward Pause');
    pass(1200);
    at('abc', '00:10');
    // At normal speed, the pause isn't shortened any more
    click('play');
    page.equal(active(), 'play Pause');
    page.equal(document.getElementById('fast-forward').title, 'Fast forward: shortens pauses');
    pass(3000);
    at('abc', '00:13');
    click('fast-forward');
    pass(550);
    at('abcd', '00:30');
    click('backward');
    page.equal(active(), 'backward Pause');
    pass(2000);
    at('abc', '00:28');
    click('fast-backward');
    pass(700);
    at('a', '00:09');
    click('play');
    pass(1000);
    at('abc', '00:10');
    click('play');
    page.equal(active(), '');
    pass(5000);
    at('abc', '00:10');
  },

  async 'replay: steps keep the way of playing'(page) {
    const { pass, at } = await timed(page);
    const plays = (id) => page.equal(document.querySelector('.active')?.id, id);
    click('fast-forward');
    click('forward');
    click('forward');
    at('abc', '00:10');
    plays('fast-forward');
    click('back');
    at('a', '00:01');
    plays('fast-forward');
    pass(700);
    at('abc', '00:10');
    click('fast-backward');
    click('forward');
    at('abcd', '00:40');
    plays('fast-backward');
    click('back');
    at('abc', '00:29');
    plays('fast-backward');
    pass(700);
    at('a', '00:09');
  },

  async 'xterm: draws each change that is played backward'(page) {
    const part = 'x'.repeat(1000) + '\r\n';
    const large = Array.from({ length: 2000 }, (_, i) => [i / 100000, 'o', part]);
    const changes = Array.from({ length: 5 }, (_, i) => [1 + i, 'o', `\x1b[2J\x1b[H${i}`]);
    await replay(page, [...large, ...changes]);
    document.getElementById('pause').value = '0.02';
    const seen = new Set();
    page.terminal.onWriteParsed(() => {
      const { active } = page.terminal.buffer;
      seen.add(active.getLine(active.baseY).translateToString(true));
    });
    click('fast-backward');
    await page.until('the start', () => !document.querySelector('.active'));
    for (const i of [0, 1, 2, 3]) page.equal(seen.has(String(i)), true);
  },

  async 'xterm: back out of an incomplete control sequence'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'o', '\x1b[31'], [3, 'o', 'mD']]);
    click('forward');
    click('forward');
    await page.sleep(100);
    click('back');
    // The same text was there before
    await page.sleep(100);
    await line(page, 'ABC');
  },

  async 'xterm: back out of an incomplete title'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'o', '\x1b]0;foo'], [3, 'o', '\x07D']]);
    click('forward');
    click('forward');
    await page.sleep(100);
    click('back');
    // The same text was there before
    await page.sleep(100);
    await line(page, 'ABC');
    click('forward');
    click('forward');
    await line(page, 'ABCD');
  },

  async 'xterm: resizes between the output before and after'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'r', '100x30'], [2.01, 'o', 'D']]);
    click('forward');
    click('forward');
    await line(page, 'ABCD');
    page.equal(page.terminal.cols, 100);
    click('back');
    await line(page, 'ABC');
    page.equal(page.terminal.cols, 80);
  },

  async 'xterm: many quick steps do not pile up'(page) {
    const part = 'x'.repeat(1000) + '\r';
    const large = Array.from({ length: 1000 }, (_, i) => [1 + i / 100000, 'o', part]);
    await replay(page, [...large, [2, 'o', '\x1b[2J\x1b[HB'], [3, 'o', 'C']]);
    for (let i = 0; i < 30; i++) {
      click('forward');
      click('forward');
      click('forward');
      click('back');
    }
    await line(page, 'B');
    // Once in full, and the batch that was being drawn
    if (page.written > 2.5e6) throw new Error(`Wrote ${page.written}`);
  },

  async 'list: downloads recordings, if permitted'(page) {
    const files = saved();
    const [me, recordings] = [{ id: 'u1', displayName: 'Alice' }, { ...RECORDING, userId: 'u1' }];
    const show = async (items) => {
      (await page.request('GET', '/terminals?')).answer(200, { items: [] });
      (await page.request('GET', '/recordings')).answer(200, { items });
      await page.sleep(50);
    };
    (await page.request('GET', '/me')).answer(200, me);
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    await show([{ ...recordings, state: 'COMPLETE' }, { ...recordings, id: 'r2', state: 'FAILED' }]);
    const menus = () => document.querySelectorAll('#recordings details');
    page.equal(menus().length, 1);
    const [menu] = menus();
    menu.querySelector('summary').click();
    page.equal(menu.open, true);

    // A refresh doesn't close it, and is shown afterwards
    refresh();
    await show([]);
    page.equal(menu.isConnected && menu.open, true);
    clickDownload('cast');
    (await page.request('GET', '/recordings/r1/download')).answer(200, 'content');
    page.equal((await page.until('the file', () => files[0])).name, 'echo_2026-01-02T03-04-05.cast');
    await page.until('the new list', () => page.text('recordings') === 'No recordings yet.');

    refresh();
    await show([{ ...recordings, state: 'COMPLETE' }]);
    clickDownload('html');
    (await page.request('GET', '/recordings/r1/download')).answer(200, asciicast(RECORDED));
    const page2 = await page.until('the page', () => files[1]);
    page.equal((await page2.blob.text()).includes('id="recording"'), true);
  },

  async 'list: builds a form for every kind of argument, and previews the command'(page) {
    const parameter = (name, type, more) => ({ name, type, required: false, sensitive: false, ...more });
    const tool = {
      id: 'args', name: 'Arguments', recorded: false, zone: place('General'),
      command: [{ text: '/bin/x', executable: true }, { text: '--password=****', masked: true }, { text: '--mirror=eu' }, { text: "it's" }, { text: 'a****' }, { text: '--fix', parameter: 'fix' }, { text: '--release', parameter: 'release' }, { parameter: 'pkg' }],
      parameters: [
        parameter('pkg', 'ENUM', { required: true, allowedValues: ['nginx', 'curl'], label: 'Package' }),
        parameter('fix', 'BOOLEAN', { defaultValue: false }),
        parameter('forced', 'BOOLEAN', { defaultValue: false, allowedValues: ['true'] }),
        parameter('release', 'STRING', { optional: true, included: false, defaultValue: 'stable', suggestions: ['stable', 'testing'] }),
        parameter('lines', 'INTEGER', { optional: true, included: true, defaultValue: '0', minimum: '0', maximum: '9' }),
        parameter('ratio', 'NUMBER', { defaultValue: '1.5', minimum: '0', maximum: '2' }),
        parameter('large', 'INTEGER', { defaultValue: '9007199254740993', minimum: '0', maximum: '9223372036854775807' }),
        parameter('color', 'BOOLEAN', { optional: true, included: false }),
        // What a form and an object have themselves
        ...['elements', 'checkValidity', 'constructor'].map((name) => parameter(name, 'STRING', { defaultValue: name })),
        parameter('token', 'STRING', { optional: true, included: true, sensitive: true, minLength: 8 }),
      ],
    };
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool, { id: 'old', name: 'Old', recorded: false, zone: place('General'), parameters: [] }] });
    await answer(page, await list(page), []);
    const form = document.getElementById('form-args');
    const input = (name) => form.querySelector(`[data-parameter=${name}]`);
    const include = (name) => input(name).closest('.optional')?.querySelector('.check input') ?? null;
    const change = (target, value) => {
      if (typeof value === 'boolean') target.click();
      else target.value = value;
      target.dispatchEvent(new Event('input', { bubbles: true }));
    };
    // Folded, until the user opens it or something in it needs attention
    const fold = form.querySelector('.fold');
    page.equal(fold.open, false);
    const tip = fold.querySelector('.tip');
    page.equal(tip.textContent, 'Package: nginx, forced, lines: 0, ratio: 1.5, large: 9007199254740993, elements: elements, checkValidity: checkValidity, constructor: constructor, token: empty');
    page.equal(tip.getBoundingClientRect().width > 50, true);
    form.requestSubmit();
    page.equal(fold.open, true);
    page.equal(page.waiting('POST', '/terminals'), false);
    // In the command's order, then what isn't in it. Only flags have a single checkbox
    page.equal([...form.querySelectorAll('[data-parameter]')].map((e) => e.dataset.parameter).join(), 'fix,release,pkg,forced,lines,ratio,large,color,elements,checkValidity,constructor,token');
    page.equal([...form.querySelectorAll('.const')].map((e) => e.textContent).join(' '), "/bin/xcommand --passwordconst --mirrorconst 'it'\\''s'const 'a****'const");
    page.equal(include('fix'), null);
    const [secret, mirror, ...others] = form.querySelectorAll('input:read-only:not([type=checkbox]):not(:disabled)');
    page.equal(`${secret.value} ${mirror.value} ${secret.readOnly && mirror.readOnly} ${others.length}`, '**** eu true 0');
    page.equal(input('fix').labels[0].textContent, '--fix');
    page.equal(include('release').getAttribute('aria-label'), 'Include --release');
    page.equal(`${input('forced').checked} ${input('forced').disabled}`, 'true true');
    page.equal([...form.querySelectorAll('input, select, summary')].filter((e) => e.tabIndex !== 0).map((e) => e.outerHTML).join(), '');
    page.equal(`${input('release').disabled} ${input('lines').disabled}`, 'true false');
    page.equal(document.querySelector('#form-old details'), null);

    // Its value goes when it's left out, and its default comes back
    page.equal(input('release').value + input('color').value, '');
    change(input('lines'), '99');
    page.equal(input('lines').checkValidity(), false);
    change(include('lines'), true);
    page.equal(`${input('lines').disabled} ${input('lines').value}`, 'true ');
    change(include('lines'), true);
    page.equal(`${input('lines').disabled} ${input('lines').value}`, 'false 0');
    change(include('lines'), true);
    page.equal(form.checkValidity(), false);
    change(input('token'), 'open-sesame');
    page.equal(form.checkValidity(), true);

    page.equal(tip.textContent, 'Package: nginx, forced, ratio: 1.5, large: 9007199254740993, elements: elements, checkValidity: checkValidity, constructor: constructor, token: ****');
    const details = form.querySelector('.preview');
    page.equal(details.open, false);
    page.equal(page.waiting('POST', '/tools/args/preview'), false);
    details.querySelector('summary').click();
    const first = await page.request('POST', '/tools/args/preview');
    page.equal(first.text.includes('"large":9007199254740993,'), true);
    delete first.body.params.large;
    page.equal(JSON.stringify(first.body.params), JSON.stringify({ pkg: 'nginx', fix: false, forced: true, release: null, lines: null, ratio: 1.5, color: null, elements: 'elements', checkValidity: 'checkValidity', constructor: 'constructor', token: '****' }));
    page.equal(details.querySelector('code').getAttribute('aria-busy'), 'true');
    // Empty isn't the default. Digits that a Number would lose are the gateway's to refuse
    change(input('elements'), '');
    change(input('ratio'), '.99999999999999999');
    change(input('large'), '9223372036854775807');
    change(include('release'), true);
    const suggestions = input('release').parentElement.querySelector('select');
    page.equal(`${input('release').value} ${suggestions.value} ${suggestions.disabled}`, 'stable stable false');
    change(suggestions, 'testing');
    page.equal(input('release').value, 'testing');
    change(input('release'), 'my own');
    page.equal(suggestions.selectedIndex, -1);
    page.equal(tip.textContent.includes('release: my own'.replace('release', '--release')), true);
    change(input('release'), '');
    change(include('color'), true);
    change(input('color'), 'false');
    const second = await page.request('POST', '/tools/args/preview');
    page.equal(second.body.params.release, '');
    page.equal(second.body.params.elements, '');
    page.equal(second.text.includes('"ratio":0.99999999999999999,"large":9223372036854775807,'), true);
    page.equal(second.body.params.color, false);
    second.answer(200, { command: [['/bin/x'], ['--token'], ['****', true], ['****'], [''], ['a b']].map(([text, masked = false]) => ({ text, masked })), partial: true });
    const shown = details.querySelector('code');
    await page.until('the preview', () => shown.textContent === "/bin/x --token **** '****' '' 'a b'");
    page.equal(shown.getAttribute('aria-busy'), 'false');
    page.equal(details.querySelector('small').hidden, false);
    // Late, and about other values
    first.answer(200, { command: [{ text: 'old', masked: false }], partial: false });
    await page.sleep(50);
    page.equal(shown.textContent.includes('old'), false);
    change(input('fix'), true);
    page.equal(shown.getAttribute('aria-busy'), 'true');
    (await page.request('POST', '/tools/args/preview')).answer(400, { detail: 'No', errors: [{ field: 'params.pkg', message: 'is bad' }] });
    await page.until('the problem', () => shown.textContent === 'Package: is bad');

    form.style.width = '10rem';
    const right = form.getBoundingClientRect().right;
    page.equal([...form.querySelectorAll('*')].filter((e) => e.getBoundingClientRect().right > right + 1).map((e) => e.outerHTML).join(), '');
    window.open = () => null;
    form.requestSubmit();
    const launched = await page.request('POST', '/terminals');
    const { params } = launched.body;
    page.equal(params.token, 'open-sesame');
    fold.open = false;
    launched.answer(400, { detail: 'No', errors: [{ field: 'params.pkg', message: 'is bad' }] });
    await page.until('the problem in the form', () => fold.open && fold.textContent.includes('is bad'));
    fold.open = false;
    form.requestSubmit();
    (await page.request('POST', '/terminals')).answer(403, { detail: 'Not these' });
    await page.until('the refused form', () => fold.open);
    page.equal(params.fix, true);
    page.equal(params.lines, null);
  },

  async 'list: has a tab for each zone, and its systems in it'(page) {
    const count = { type: 'INTEGER', name: 'count', required: false, sensitive: false, optional: true, included: false, defaultValue: '1' };
    const tool = (id, zone, system) => ({ id, name: `Tool ${id}`, recorded: false, zone: place(zone), system: place(system), parameters: [count, { ...count, name: 'token', type: 'STRING', defaultValue: undefined, sensitive: true }], command: [{ text: '/bin/x', executable: true }] });
    const items = [
      tool('b', 'MySQL', 'Recovery'), tool('z', 'ClickHouse', 'Reporter'), tool('a', 'ClickHouse', 'Recovery'), tool('old', 'General'),
      tool('c', 'ClickHouse', 'Reporter'), tool('evil', '<img src=x onerror=alert(1)>', '<b>bold</b>'), tool('long', 'W'.repeat(64), 'M'.repeat(64)),
    ];
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items });
    await answer(page, await list(page), []);
    const all = (selector, from = document) => [...from.querySelectorAll(selector)];
    const tabs = all('[role=tab]');
    const shown = () => all('[role=tabpanel]').filter((panel) => panel.checkVisibility());
    page.equal(tabs.map((tab) => tab.textContent).join(), `<img src=x onerror=alert(1)>,ClickHouse,General,MySQL,${'W'.repeat(64)}`);
    page.equal(document.querySelector('#tools img, #tools b'), null);
    page.equal(`${shown().length} ${shown()[0].getAttribute('aria-labelledby') === tabs[0].id} ${document.getElementById('tools-title').hidden}`, '1 true true');

    // Only the arrows go from tab to tab, and around
    const press = (key) => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }));
    tabs[0].focus();
    press('ArrowLeft');
    page.equal(document.activeElement, tabs[4]);
    press('Home');
    press('ArrowRight');
    page.equal(document.activeElement, tabs[1]);
    page.equal(tabs.map((tab) => `${tab.getAttribute('aria-selected')} ${tab.tabIndex}`).join(), 'false -1,true 0,false -1,false -1,false -1');
    page.equal(shown()[0].id, tabs[1].getAttribute('aria-controls'));

    const systems = all('.system', shown()[0]);
    page.equal(systems.map((system) => `${system.querySelector('h3').textContent} ${system.querySelector('small').textContent}`).join(), 'Recovery 1 command,Reporter 2 commands');
    page.equal(all('form', systems[1]).map((form) => form.id).join(), 'form-z,form-c');
    page.equal(systems.map((system) => system.open).join(), 'false,false');
    systems.forEach((system) => system.querySelector('summary').click());
    page.equal(systems.map((system) => system.open).join(), 'true,true');

    // What's entered stays, wherever the user goes
    const form = document.getElementById('form-c');
    const input = form.querySelector('[data-parameter=count]');
    const token = form.querySelector('[data-parameter=token]');
    form.querySelector('.args > summary').click();
    all('.optional .check input', form).forEach((include) => include.click());
    input.value = '7';
    token.value = 'open-sesame';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    form.querySelector('.preview summary').click();
    const preview = await page.request('POST', '/tools/c/preview');
    page.equal(preview.body.params.count, 7);
    preview.answer(200, { command: [{ text: '/bin/x', masked: false }], partial: false });
    window.open = () => null;
    form.requestSubmit();
    const launched = await page.request('POST', '/terminals');
    page.equal(`${launched.body.toolId} ${launched.body.params.count}`, 'c 7');
    systems[1].querySelector('summary').click();
    tabs[3].click();
    page.equal(all('.system', shown()[0]).map((system) => system.open).join(), 'true');
    launched.answer(502, { detail: 'It failed' });
    await page.until('the problem', () => page.text('error') === 'ClickHouse → Reporter → Tool c: It failed');
    tabs[1].click();
    page.equal(systems.map((system) => system.open).join(), 'true,false');
    systems[1].querySelector('summary').click();
    page.equal(`${input.value} ${token.value} ${input.disabled} ${form.querySelector('.args').open}`, '7 open-sesame false true');
    page.equal(`${localStorage.length} ${sessionStorage.length}`, '0 0');

    page.equal(document.getElementById('open').checkVisibility(), true);
    const main = document.querySelector('main');
    main.style.width = '15rem';
    for (const tab of tabs) {
      tab.click();
      const right = main.getBoundingClientRect().right;
      page.equal(all('#tools *').filter((e) => e.checkVisibility() && e.getBoundingClientRect().right > right + 1).map((e) => e.outerHTML).join(), '');
    }
  },

  async 'list: shows only what a role allows, and says so if that has changed'(page) {
    const tool = (id, zone, system, parameters = []) => ({ id, name: id, recorded: true, zone: place(zone), system: place(system), parameters });
    const database = { name: 'database', type: 'ENUM', required: true, sensitive: false, allowedValues: ['reporting'] };
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Bob' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool('status', 'A'), tool('verify', 'A', 'A3', [database]), tool('report', 'B', 'B5')] });
    await answer(page, await list(page), []);
    const texts = (selector) => [...document.querySelectorAll(selector)].map((e) => e.textContent).join();
    page.equal(texts('[role=tab]'), 'A,B');
    page.equal(texts('.system h3'), 'A3,B5');
    page.equal([...document.querySelectorAll('#tools form')].map((form) => form.id).join(), 'form-verify,form-status,form-report');
    const form = document.getElementById('form-verify');
    page.equal([...form.querySelectorAll('option')].map((option) => option.value).filter(Boolean).join(), 'reporting');
    document.querySelector('.system > summary').click();
    form.querySelector('[data-parameter=database]').value = 'reporting';
    window.open = () => null;
    form.requestSubmit();
    const launched = await page.request('POST', '/terminals');
    page.equal(`${launched.body.toolId} ${launched.body.params.database}`, 'verify reporting');
    launched.answer(403, { detail: 'You may not run this tool' });
    await page.until('the problem', () => document.body.textContent.includes('You may not run this tool'));
  },

  async 'list: a zone has tools of its own, after its systems'(page) {
    const tool = (id, zone, system) => ({ id, name: id, recorded: true, zone: place(zone), system: place(system), parameters: [] });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [
      tool('c', 'A', 'One'), tool('b', 'A'), tool('a', 'A'), tool('d', 'B', 'General'), tool('e', 'General'), tool('f', 'General', 'Two'),
    ] });
    const [terminals, recordings] = await list(page);
    terminals.answer(200, { items: [running({ toolId: 'a', zone: place('A') })] });
    recordings.answer(200, { items: [{ ...RECORDING, userId: 'u1', state: 'COMPLETE', toolId: 'e', zone: place('General'), system: undefined }] });
    const show = await page.until('the recording', () => document.querySelector('#recordings .show-tool'));
    const [a, b, general] = document.querySelectorAll('[role=tabpanel]');
    const inside = (panel) => [...panel.children].map((e) => `${e.querySelector(':scope > summary > h3')?.textContent ?? ''}:${[...e.querySelectorAll('form')].map((f) => f.id.slice(5)).join('+')}:${e.open ?? ''}`).join();
    page.equal(inside(a), 'One:c:false,:b+a:');
    // One that's really called that is like any other
    page.equal(inside(b), 'General:d:true');
    page.equal(inside(general), 'Two:f:false,:e:');
    page.equal(document.querySelector('#running strong').textContent, 'A → Echo');
    show.click();
    page.equal(document.activeElement, document.getElementById('form-e').closest('li'));
    page.equal(general.checkVisibility(), true);
    window.open = () => null;
    document.getElementById('form-b').requestSubmit();
    (await page.request('POST', '/terminals')).answer(502, { detail: 'It failed' });
    await page.until('the problem', () => page.text('error') === 'A → b: It failed');
    document.getElementById('form-e').requestSubmit();
    const launched = await page.request('POST', '/terminals');
    document.querySelector('[role=tab]').click();
    launched.answer(502, { detail: 'It failed' });
    await page.until('the problem without a path', () => page.text('error') === 'e: It failed');
  },

  async 'list: stays flat without zones'(page) {
    // Whatever that zone is called
    const tool = (id) => ({ id, name: id, recorded: false, zone: { id: 'general', name: 'Everyday' }, parameters: [] });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool('b'), tool('a')] });
    await answer(page, await list(page), []);
    page.equal([...document.querySelectorAll('#tools > ul > li form')].map((form) => form.id).join(), 'form-b,form-a');
    page.equal(document.querySelector('#tools details, [role=tab]'), null);
    page.equal(document.getElementById('tools-title').hidden, false);
  },

  async 'list: another zone called General is like any other'(page) {
    const tool = (id, zone, name) => ({ id, name: id, recorded: false, zone: { id: zone, name }, parameters: [] });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool('b', 'x', 'General'), tool('a', 'general', 'Everyday')] });
    await answer(page, await list(page), []);
    page.equal([...document.querySelectorAll('[role=tab]')].map((tab) => tab.textContent).join(), 'Everyday,General');
  },

  async 'list: shows where recorded tools are'(page) {
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    const [terminals, recordings] = await list(page);
    terminals.answer(200, { items: [] });
    const recording = (zone, system) => ({ ...RECORDING, userId: 'u1', state: 'COMPLETE', actions: ['REPLAY', 'DOWNLOAD', 'DELETE'], zone: place(zone), system: place(system) });
    recordings.answer(200, { items: [
      recording('ClickHouse', 'Recovery'), recording('General'), recording('ClickHouse'), recording('<b>W</b>'.repeat(8), 'M'.repeat(64)),
    ] });
    const items = await page.until('the recordings', () => {
      const found = [...document.querySelectorAll('#recordings > li')];
      return found.length === 4 && found;
    });
    const names = items.map((item) => item.querySelector('strong').textContent);
    page.equal(names.slice(0, 3).join('|'), 'ClickHouse → Recovery → Echo|Echo|ClickHouse → Echo');
    page.equal(document.querySelector('#recordings b'), null);
    const text = items[0].querySelector('strong').parentElement;
    for (const width of [700, 480, 375, 320, 240]) {
      window.frameElement.style.width = `${width}px`;
      await page.until('the width', () => window.innerWidth === width);
      items[0].querySelector('details').open = true;
      const { left, right } = document.querySelector('main').getBoundingClientRect();
      const outside = [...document.querySelectorAll('#recordings *')].filter((e) => e.checkVisibility())
        .filter((e) => e.getBoundingClientRect().right > right + 1 || e.getBoundingClientRect().left < left - 1);
      page.equal(outside.map((e) => e.outerHTML).join(), '');
      // All but the arrow's, however many buttons there are
      if (width < 500) page.equal(text.getBoundingClientRect().width > width - 100, true);
    }
  },

  async 'list: goes from a recording to its tool'(page) {
    const parameters = Array.from({ length: 30 }, (_, i) => ({ name: `p${i}`, type: 'STRING', required: false, sensitive: false }));
    const tool = (id, zone, system) => ({ id, name: id, recorded: true, zone: place(zone), system: place(system), parameters });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool('a', 'A', 'One'), tool('b', 'B', 'One'), tool('echo', 'B', 'Two')] });
    const [terminals, recordings] = await list(page);
    terminals.answer(200, { items: [] });
    recordings.answer(200, { items: [{ ...RECORDING, userId: 'u1', state: 'COMPLETE' }, { ...RECORDING, toolId: 'gone', userId: 'u1', state: 'COMPLETE' }] });
    const [show, gone] = await page.until('the recordings', () => {
      const found = document.querySelectorAll('.show-tool');
      return found.length === 2 && found;
    });
    page.equal(`${show.disabled} ${gone.disabled}`, 'false true');
    const item = document.getElementById('form-echo').closest('li');
    page.equal(item.checkVisibility(), false);
    item.querySelector('.args').open = true;
    const [first] = item.querySelectorAll('[data-parameter]');
    first.value = 'mine';
    show.click();
    page.equal(item.checkVisibility(), true);
    // Its name and button, although it's longer than the window
    page.equal(item.getBoundingClientRect().height > window.innerHeight, true);
    const start = item.querySelector('.main').getBoundingClientRect();
    page.equal(start.top >= 0 && start.bottom <= window.innerHeight, true);
    page.equal(`${item.querySelector('.args').open} ${first.value}`, 'true mine');
    page.equal(document.activeElement, item);
    page.equal(document.querySelector('[role=tab][aria-selected=true]').textContent, 'B');
    page.equal([...document.querySelectorAll('.system[open] h3')].map((e) => e.textContent).join(), 'One,Two');
    show.focus();
    page.equal(item.hasAttribute('tabindex'), false);
  },

  async 'list: shows where running tools are, and goes to them'(page) {
    const tool = (id, zone, system) => ({ id, name: id, recorded: true, zone: place(zone), system: place(system), parameters: [] });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [tool('a', 'A', 'One'), tool('echo', 'ClickHouse', 'Recovery'), tool('b', 'ClickHouse', 'Reporter'), tool('flat', 'General')] });
    await answer(page, await list(page), [running({ zone: place('ClickHouse'), system: place('Recovery') }), running({ id: 't2', toolId: 'flat' }), running({ id: 't3', toolId: 'gone', zone: place('Retired') })]);
    const items = await page.until('the terminals', () => {
      const found = [...document.querySelectorAll('#running > li')];
      return found.length === 3 && found;
    });
    page.equal(items.map((item) => item.querySelector('strong').textContent).join('|'), 'ClickHouse → Recovery → Echo|Echo|Retired → Echo');
    const arrows = items.map((item) => item.querySelector('.show-tool'));
    page.equal(arrows.map((arrow) => arrow.disabled).join(), 'false,false,true');
    page.equal(items.map((item) => [...item.querySelector('.actions').children].map((e) => e.textContent).join('+')).join(), 'Open+End,Open+End,Open+End');
    arrows[0].click();
    const shown = document.getElementById('form-echo').closest('li');
    page.equal(document.activeElement, shown);
    page.equal(shown.checkVisibility(), true);
    page.equal(document.querySelector('[role=tab][aria-selected=true]').textContent, 'ClickHouse');
    for (const width of [320, 240]) {
      window.frameElement.style.width = `${width}px`;
      await page.until('the width', () => window.innerWidth === width);
      const { left, right } = document.querySelector('main').getBoundingClientRect();
      page.equal([...document.querySelectorAll('#running *')].filter((e) => e.getBoundingClientRect().right > right + 1 || e.getBoundingClientRect().left < left - 1).map((e) => e.outerHTML).join(), '');
      page.equal(items[0].querySelector('strong').parentElement.getBoundingClientRect().width > width - 100, true);
    }
  },

  async 'list: says that there are no tools'(page) {
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    await answer(page, await list(page), []);
    page.equal(page.text('tools'), 'You have no permission to run any tool yet.');
    page.equal(document.querySelector('[role=tab]'), null);
  },

  async 'list: says that a download failed after its menu is gone'(page) {
    const show = async (items) => {
      (await page.request('GET', '/terminals?')).answer(200, { items: [] });
      (await page.request('GET', '/recordings')).answer(200, { items });
      await page.sleep(50);
    };
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    await show([{ ...RECORDING, userId: 'u1', state: 'COMPLETE' }]);
    const menu = document.querySelector('#recordings details');
    menu.querySelector('summary').click();
    clickDownload('cast');
    const request = await page.request('GET', '/recordings/r1/download');
    document.body.click();
    page.equal(menu.open, false);
    refresh();
    await show([]);
    page.equal(menu.isConnected, false);
    request.answer(404, { detail: 'Not found' });
    await page.until('the error', () => !hidden('error'));
    page.equal(page.text('error'), "Echo: Can't download: Not found");
  },

  async 'list: offers no downloads without permission'(page) {
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Bob' });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    (await page.request('GET', '/terminals?')).answer(200, { items: [] });
    (await page.request('GET', '/recordings')).answer(200, { items: [{ ...RECORDING, userId: 'u1', state: 'COMPLETE', actions: ['REPLAY'] }] });
    await page.until('the list', () => document.querySelector('#recordings a'));
    page.equal(document.querySelector('.download'), null);
  },

  async 'list: lets admins delete recordings'(page) {
    const recording = (id, more) => ({ ...RECORDING, id, userId: 'u2', userName: 'Bob', state: 'COMPLETE', recordingRequired: false, actions: ['DELETE'], ...more });
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Sam' });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    const items = [
      recording('r1', { recordingRequired: true, zone: place('ClickHouse') }), recording('r2', { state: 'UNREADABLE', durationMillis: undefined }),
      recording('r3', { state: 'RECORDING' }), recording('r4', { actions: ['REPLAY'] }),
      recording('r5', { actions: [], deletion: { deletedAt: '2026-01-03T00:00:00Z', deletedBy: '<b>Ann</b>', fileDeleted: false } }),
    ];
    const answerList = async () => {
      (await page.request('GET', '/terminals?')).answer(200, { items: [] });
      (await page.request('GET', '/recordings?')).answer(200, { items });
    };
    await answerList();
    const row = (n) => document.querySelectorAll('#recordings > li')[n - 1];
    const buttons = (n) => [...row(n).querySelectorAll('.actions > *')].map((b) => b.textContent).join();
    await page.until('the list', () => row(5));
    page.equal([1, 2, 3, 4, 5].map(buttons).join(' '), 'Delete Delete  Replay ');
    page.equal(row(1).textContent.includes(', Bob'), true);
    page.equal(row(5).textContent.includes('Deleted by <b>Ann</b> on '), true);
    page.equal(row(5).textContent.includes("couldn't be removed yet"), true);

    const dialog = () => document.querySelector('dialog');
    const press = (text) => [...dialog().querySelectorAll('button')].find((b) => b.textContent === text).click();
    row(1).querySelector('.actions button').click();
    for (const shown of ['ClickHouse → Echo', 'Run by Bob', new Date(RECORDING.startedAt).toLocaleString(), '00:40']) {
      page.equal(dialog().textContent.includes(shown), true);
    }
    // It isn't sent without the reason
    press('Delete');
    await page.sleep(50);
    page.equal(page.waiting('POST', '/recordings'), false);
    press('Cancel');
    await page.until('it closes', () => !dialog());

    row(1).querySelector('.actions button').click();
    dialog().querySelector('input').value = ' ';
    press('Delete');
    let request = await page.request('POST', '/recordings/r1/deletion');
    request.answer(400, { detail: 'Invalid', errors: [{ field: 'reason', message: 'is needed' }] });
    await page.until('the error', () => dialog().textContent.includes('The reason is needed'));
    dialog().querySelector('input').value = 'Has a password';
    press('Delete');
    request = await page.request('POST', '/recordings/r1/deletion');
    page.equal(request.text, '{"reason":"Has a password"}');
    // A refresh doesn't close it, and what it shows can be older
    refresh();
    await answerList();
    await page.sleep(50);
    page.equal(dialog().open, true);
    items[0] = recording('r1', { actions: [], deletion: { deletedAt: '2026-01-03T00:00:00Z', deletedBy: 'Sam', fileDeleted: true } });
    request.answer(200, items[0]);
    await answerList();
    await page.until('it closes', () => !dialog() && row(1).textContent.includes('Deleted by Sam'));
    page.equal(buttons(1), '');

    // Otherwise only this one changes, so that the others stay where they are
    row(2).querySelector('.actions button').click();
    press('Delete');
    (await page.request('POST', '/recordings/r2/deletion')).answer(200, { ...items[0], id: 'r2' });
    await page.until('it changes', () => row(2).textContent.includes('Deleted by Sam'));
    page.equal(page.waiting('GET', '/recordings'), false);
    items[0] = recording('r1', { recordingRequired: false });
    refresh();
    await answerList();
    await page.until('the list', () => buttons(1) === 'Delete');
    row(1).querySelector('.actions button').click();
    press('Delete');
    request = await page.request('POST', '/recordings/r1/deletion');
    press('Cancel');
    await page.until('it closes', () => !dialog());
    request.answer(409, { detail: 'Already deleted' });
    await page.until('the error', () => page.text('error') === 'Already deleted');
  },

  async 'replay: offers downloads only with permission'(page) {
    await replay(page, undefined, { state: 'COMPLETE', actions: ['REPLAY'] });
    await page.sleep(50);
    page.equal(hidden('download'), true);
  },

  async 'replay: downloads the recording only'(page) {
    const files = saved();
    await replay(page);
    await mayDownload(page);
    clickDownload('cast');
    (await page.request('GET', '/recordings/r1/download')).answer(200, asciicast(RECORDED));
    const file = await page.until('the file', () => files[0]);
    page.equal(file.name, 'echo_2026-01-02T03-04-05.cast');
    page.equal(await file.blob.text(), asciicast(RECORDED));
  },

  async 'replay: says why it could not download'(page) {
    const files = saved();
    await replay(page);
    await mayDownload(page);
    document.querySelector('summary').click();
    clickDownload('html');
    (await page.request('GET', '/recordings/r1/download')).answer(403, { detail: 'No permission' });
    await page.until('the error', () => page.text('download').includes("Can't download: No permission"));
    page.equal(files.length, 0);
    page.equal(hidden('error'), true);
    page.equal(downloadButton('html').disabled, false);
  },

  async 'replay: says that a download failed after its menu was closed'(page) {
    await replay(page);
    await mayDownload(page);
    document.querySelector('summary').click();
    clickDownload('cast');
    const request = await page.request('GET', '/recordings/r1/download');
    document.body.click();
    request.answer(403, { detail: 'No permission' });
    await page.until('the error', () => !hidden('error'));
    page.equal(page.text('error'), "Echo: Can't download: No permission");
    // Gone with the next try
    clickDownload('cast');
    page.equal(hidden('error'), true);
  },

  async 'replay: a downloaded page plays by itself'(page) {
    const files = saved();
    await replay(page, RECORDED, { state: 'INCOMPLETE', problem: 'GATEWAY_STOPPED', toolName: '</title><script>parent.hacked = 1</script>' });
    await mayDownload(page);
    clickDownload('html');
    // Neither may become part of the page
    const evil = '</script><script>parent.hacked = 1</script>\u2028 \u00e4\u{1f600}';
    (await page.request('GET', '/recordings/r1/download')).answer(200, asciicast([[1, 'o', evil], [30, 'o', 'b']], { title: evil }));
    const file = await page.until('the file', () => files[0]);
    page.equal(file.name, 'echo_2026-01-02T03-04-05.html');

    const frame = document.createElement('iframe');
    frame.src = file.url;
    document.body.append(frame);
    const shown = (id) => frame.contentDocument.getElementById(id);
    await page.until('the recording', () => shown('forward') && !shown('forward').disabled);
    page.equal(shown('title').textContent, evil);
    page.equal(shown('problem').textContent, 'Incomplete: the gateway stopped unexpectedly, so the end is missing');
    page.equal(shown('error').textContent, '');
    page.equal(shown('download'), null);
    page.equal(shown('status').textContent, '00:40 / 00:40');
    rewind(frame.contentDocument);
    shown('forward').click();
    page.equal(shown('status').textContent, '00:01 / 00:40');
    shown('fast-forward').click();
    page.equal(shown('fast-forward').title, 'Pause');
    page.equal(window.hacked, undefined);
    // It has asked for nothing, and couldn't
    page.equal(frame.contentWindow.performance.getEntriesByType('resource').filter((r) => !r.name.startsWith('data:')).length, 0);
    const reached = await frame.contentWindow.fetch(`${window.location.origin}/style.css`).then(() => true, () => false);
    page.equal(reached, false);
  },

  async 'replay: a downloaded page plays whatever the line ends of its parts'(page) {
    const files = saved();
    page.windows = true;
    await replay(page);
    await mayDownload(page);
    clickDownload('html');
    (await page.request('GET', '/recordings/r1/download')).answer(200, asciicast(RECORDED));
    const file = await page.until('the file', () => files[0]);
    const frame = document.createElement('iframe');
    frame.src = file.url;
    document.body.append(frame);
    await page.until('the recording', () => frame.contentDocument.getElementById('forward')?.disabled === false);
  },

  async 'replay: opens a file instead of the recording'(page) {
    await replay(page);
    await mayDownload(page);
    click('forward');
    click('play');
    await open(page, asciicast([[2, 'o', 'x'], [3, 'r', '100x30'], [4, 'r', '9999999x1'], [4, 'i', 'typed'], [5, 'o', '']]));
    page.equal(page.text('title'), 'mine.cast');
    page.equal(page.text('status'), '00:05 / 00:05');
    page.equal(document.querySelector('.active'), null);
    page.equal(page.screen, 'x');
    page.equal(hidden('problem'), true);
    // It's another one
    page.equal(document.getElementById('download'), null);
    rewind();
    page.equal(page.screen, '');
    for (const status of ['00:02', '00:03', '00:05']) {
      click('forward');
      page.equal(page.text('status'), `${status} / 00:05`);
    }
    page.equal(page.screen, 'x');
  },

  async 'replay: keeps the recording if a file is no good'(page) {
    await replay(page);
    await mayDownload(page);
    click('forward');
    const header = asciicast([]);
    for (const [content, why] of [
      ['', "it isn't a recording in asciicast v2 format"],
      ['hello', "it isn't a recording in asciicast v2 format"],
      [asciicast([], { version: 3 }), "it isn't a recording in asciicast v2 format"],
      [asciicast([], { width: 1e9 }), "it isn't a recording in asciicast v2 format"],
      [`${header}\nnull\n[1,"o","a"]`, "line 2 isn't valid"],
      [`${header}\n[1e999,"o","a"]`, "line 2 isn't valid"],
      [`${header}\n[1,"o",{}]`, "line 2 isn't valid"],
      [`${header}\n[null,"o","a"]`, "line 2 isn't valid"],
      [`${header}\n[true,"o","a"]`, "line 2 isn't valid"],
      [`${header}\n["1","o","a"]`, "line 2 isn't valid"],
      [`${header}\n[-1,"o","a"]`, "line 2 isn't valid"],
      [`${header}\n[1,null,"a"]`, "line 2 isn't valid"],
      // Nothing but a part of an event, or something else
      [`${header}\n[1,"o`, "line 2 isn't valid"],
      [`${header}\n[1,"o","a"]\nhello`, "line 3 isn't valid"],
    ]) {
      await open(page, content);
      page.equal(page.text('error'), `Can't open mine.cast: ${why}`);
      page.equal(page.text('status'), '00:01 / 00:40');
      page.equal(page.screen, 'a');
      page.equal(hidden('download'), false);
    }
  },

  async 'replay: says if a file may not be whole'(page) {
    await replay(page);
    await open(page, `${asciicast([[1, 'o', 'a']])}\n[2,"o","b`);
    page.equal(page.text('status'), '00:01 / 00:01');
    page.equal(page.text('problem').startsWith('This file has no mark at its end'), true);
  },

  async 'xterm: a file starts on an empty screen'(page) {
    await replay(page, [[1, 'o', 'ABC\x1b]0;foo'], [40, 'o', '']]);
    click('forward');
    await line(page, 'ABC');
    await open(page, asciicast([[0, 'o', 'X'], [5, 'o', '']], { width: 60, height: 10 }));
    await line(page, 'X');
    page.equal(page.terminal.cols, 60);
  },

  async 'list: opens a file in a new tab'(page) {
    await start(page);
    const opened = [];
    const tabs = [];
    window.open = (url) => {
      opened.push(url);
      tabs.push({ closed: false });
      return tabs.at(-1);
    };
    await open(page, 'content');
    await open(page, 'other');
    page.equal(opened.length, 2);
    page.equal(opened[0].startsWith('/replay.html#') && opened[0] !== opened[1], true);
    page.equal(await window.openedFiles.get(opened[0].slice('/replay.html'.length)).file.text(), 'content');
    // Kept only as long as its tab is open
    tabs[0].closed = true;
    refresh();
    page.equal([...window.openedFiles.keys()].join(), opened[1].slice('/replay.html'.length));
    page.equal(hidden('error'), true);
    window.open = () => null;
    await open(page, 'content');
    page.equal(page.text('error').startsWith('The browser blocked the new tab'), true);
    page.equal(window.openedFiles.size, 1);
  },

  async 'player: plays the file chosen on the start page'(page) {
    await page.until('the file', () => page.text('status') === '00:40 / 00:40');
    page.equal(page.text('title'), 'chosen.cast');
    page.equal(page.screen, 'abcd');
    rewind();
    click('forward');
    page.equal(page.screen, 'a');
    page.equal(page.waiting('GET', '/'), false);
  },

  async 'player: plays a file without a recording first'(page) {
    await page.until('the player', () => page.text('status') === 'Open a .cast file to play it');
    page.equal(document.getElementById('forward').disabled, true);
    await open(page, 'hello');
    page.equal(page.text('error').startsWith("Can't open mine.cast"), true);
    page.equal(document.getElementById('forward').disabled, true);
    await open(page, asciicast(RECORDED));
    page.equal(hidden('error'), true);
    page.equal(page.text('status'), '00:40 / 00:40');
    rewind();
    click('forward');
    page.equal(page.screen, 'a');
    // It has asked the gateway for nothing
    page.equal(page.waiting('GET', '/'), false);
  },

  async 'list: links to Admin for admins'(page) {
    (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice', roles: [], admin: true });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    const link = await page.until('the link', () => document.querySelector('header a[href="/admin"]'));
    page.equal(link.textContent, 'Admin');
  },

  async 'list: has no Admin link for others'(page) {
    (await page.request('GET', '/me')).answer(200, { id: 'u2', displayName: 'Bob', roles: [], admin: false });
    (await page.request('GET', '/tools')).answer(200, { items: [] });
    await list(page);
    page.equal(document.querySelector('a[href="/admin"]'), null);
  },

  async 'admin: lists people, finds them by name or identity, and marks the recovery admin'(page) {
    await openAdmin(page, { ...PEOPLE, recoveryAdmin: { certIdentity: 'carol@example.com', stored: false } });
    page.equal(page.text('people').includes('recovery admin'), true);
    page.equal(page.text('recovery').includes("carol@example.com as an admin, but there's no user with that identity"), true);
    const find = document.getElementById('find');
    find.value = 'bob@EXAMPLE';
    find.dispatchEvent(new Event('input'));
    page.equal(document.querySelectorAll('#people > li').length, 1);
    page.equal(personItem('Bob') !== undefined, true);
    find.value = 'ALI';
    find.dispatchEvent(new Event('input'));
    page.equal(personItem('Alice') !== undefined && document.querySelectorAll('#people > li').length === 1, true);
  },

  async 'admin: says what each role gives'(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    const billing = { kind: 'TOOL', id: 'verify-billing', zone: 'general', name: 'Verify (billing)', retired: false };
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [
        {
          tool: billing, zone: { id: 'general', name: 'General' }, allowed: true, decidedBy: 'ROLE', problems: [],
          sources: [{ tier: 'ROLE', role: 'support', decision: 'ALLOW', scope: GENERAL, inherited: true }],
          overridden: [{ tier: 'ROLE', role: 'viewers', decision: 'DENY', scope: billing, inherited: false }],
          variant: { base: VERIFY, limits: [REPORTING, { parameter: 'token', hidden: true }] },
        },
        {
          tool: PURGE, zone: { id: 'general', name: 'General' }, allowed: false, decidedBy: 'USER', denial: 'INHERITED', problems: [],
          sources: [{ tier: 'USER', decision: 'DENY', scope: GENERAL, inherited: true }], overridden: [],
        },
      ],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    const text = personItem('Bob').textContent;
    page.equal(text.includes("User: sees their own recordings of the tools they may launch."), true);
    page.equal(text.includes("Their roles' rules decide: an Allow of one role wins over a Deny of another."), true);
    page.equal(text.includes('support allows launching it on zone General, inherited.'), true);
    page.equal(text.includes('Overridden: viewers denies launching it on the tool itself.'), true);
    page.equal(text.includes("A variant of Verify, limited to database = reporting; token: limited, not shown. Its own rules decide; whether they may launch Verify doesn't count."), true);
    page.equal(text.includes("Their own rule decides, whatever their roles' rules say."), true);
    page.equal(text.includes('Their own rule denies launching it on zone General, inherited.'), true);
  },

  async 'admin: tells each kind of denial apart'(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    const tool = (id, name, system) => ({ kind: 'TOOL', id, zone: 'general', system, name, retired: false });
    const B5 = { kind: 'SYSTEM', id: 'b5', zone: 'general', system: 'b5', name: 'Recovery', retired: false };
    const at = { zone: { id: 'general', name: 'General' } };
    const restore = tool('restore', 'Restore', 'b5');
    const report = tool('report', 'Report', 'b5');
    const sweep = tool('sweep', 'Sweep');
    const other = tool('other', 'Other');
    const broken = tool('broken', 'Broken');
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [
        // Allowed by its rules, but damaged: a problem, and no denial made up for it
        { tool: broken, ...at, allowed: false, decidedBy: 'ROLE', problems: ["its definition can't be read"],
          sources: [{ tier: 'ROLE', role: 'support', decision: 'ALLOW', scope: GENERAL, inherited: true }], overridden: [] },
        // Two Denies, one on the tool: explicit, and each with its scope
        { tool: restore, ...at, allowed: false, decidedBy: 'ROLE', denial: 'EXPLICIT', problems: [],
          sources: [
            { tier: 'ROLE', role: 'support', decision: 'DENY', scope: restore, inherited: false },
            { tier: 'ROLE', role: 'viewers', decision: 'DENY', scope: B5, inherited: true },
          ],
          overridden: [{ tier: 'ALL', decision: 'ALLOW', scope: GENERAL, inherited: true }] },
        { tool: report, ...at, allowed: false, decidedBy: 'ROLE', denial: 'INHERITED', problems: [],
          sources: [{ tier: 'ROLE', role: 'viewers', decision: 'DENY', scope: B5, inherited: true }], overridden: [] },
        { tool: sweep, ...at, allowed: false, decidedBy: 'ALL', denial: 'ALL', problems: [],
          sources: [{ tier: 'ALL', decision: 'DENY', scope: sweep, inherited: false }], overridden: [] },
        { tool: other, ...at, allowed: false, denial: 'DEFAULT', problems: [], sources: [], overridden: [] },
      ],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    const item = (name) => [...personItem('Bob').querySelectorAll('li')].find((li) => li.querySelector('strong')?.textContent === name);
    const text = (name) => item(name).textContent;
    page.equal(text('Broken').includes("Nobody can: its definition can't be read"), true);
    page.equal(text('Broken').includes('Denied'), false);
    page.equal(text('Broken').includes('support allows launching it on zone General, inherited.'), true);
    page.equal(text('Restore').includes('Denied by a rule on the tool itself.'), true);
    page.equal(text('Restore').includes('support denies launching it on the tool itself.'), true);
    page.equal(text('Restore').includes('viewers denies launching it on system Recovery, inherited.'), true);
    page.equal(text('Restore').includes('Overridden: The rule for all allows launching it on zone General, inherited.'), true);
    page.equal(text('Report').includes('Denied by a rule inherited from system Recovery.'), true);
    page.equal(text('Sweep').includes('Denied by the rule for all, on the tool itself.'), true);
    page.equal(text('Other').includes('No rule allows it: denied by default.'), true);
    // Their own and their roles' denials are listed; the rule for all and default deny are folded away
    const folded = personItem('Bob').querySelector('details.not-for-them');
    page.equal(folded.open, false);
    page.equal(folded.querySelector('summary').textContent, 'Not for them (2)');
    page.equal(folded.contains(item('Sweep')) && folded.contains(item('Other')), true);
    page.equal(folded.contains(item('Restore')) || folded.contains(item('Report')) || folded.contains(item('Broken')), false);
    page.equal(personItem('Bob').querySelector('ul.denied').contains(item('Restore')), true);
    page.equal(personItem('Bob').querySelector('ul.denied').contains(item('Broken')), false);
  },

  async "admin: explains Bob's access as the acceptance cases have it"(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    const zone = (id) => ({ kind: 'ZONE', id, zone: id, name: id.toUpperCase(), retired: false });
    const system = (id) => ({ kind: 'SYSTEM', id, zone: id[0], system: id, name: id.toUpperCase(), retired: false });
    const tool = (id, name, sys) => ({ kind: 'TOOL', id, zone: id[0], system: sys, name, retired: false });
    const at = (sys) => ({ zone: { id: sys[0], name: sys[0].toUpperCase() }, ...(sys.length > 1 ? { system: { id: sys, name: sys.toUpperCase() } } : {}) });
    const support = (decision, scope, inherited = true) => ({ tier: 'ROLE', role: 'support', decision, scope, inherited });
    const verify = tool('a-verify', 'Verify backup', 'a3');
    const variant = tool('a-verify-support', 'Verify backup (support)', 'a3');
    const restore = tool('b-restore', 'Restore backup', 'b5');
    const explicit = tool('a-explicit', 'Explicit only');
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      person: { ...BOB, kind: 'REVIEWER', kindRoles: ['support'] },
      launches: [
        { tool: tool('a-status', 'Status'), ...at('a'), allowed: true, decidedBy: 'ROLE', problems: [], sources: [support('ALLOW', zone('a'))], overridden: [] },
        { tool: tool('a-other', 'Other', 'a3'), ...at('a3'), allowed: false, decidedBy: 'ROLE', denial: 'INHERITED', problems: [], sources: [support('DENY', system('a3'))], overridden: [] },
        { tool: verify, ...at('a3'), allowed: false, decidedBy: 'ROLE', denial: 'EXPLICIT', problems: [], sources: [support('DENY', verify, false)], overridden: [] },
        { tool: variant, ...at('a3'), allowed: true, decidedBy: 'ROLE', problems: [], sources: [support('ALLOW', variant, false)], overridden: [],
          variant: { base: verify, limits: [REPORTING] } },
        { tool: explicit, ...at('a'), allowed: false, decidedBy: 'ALL', denial: 'ALL', problems: [],
          sources: [{ tier: 'ALL', decision: 'DENY', scope: explicit, inherited: false }], overridden: [] },
        { tool: tool('b-direct', 'Direct'), ...at('b'), allowed: false, decidedBy: 'ROLE', denial: 'INHERITED', problems: [], sources: [support('DENY', zone('b'))], overridden: [] },
        { tool: tool('b-report', 'Report', 'b5'), ...at('b5'), allowed: true, decidedBy: 'ROLE', problems: [], sources: [support('ALLOW', system('b5'))], overridden: [] },
        { tool: restore, ...at('b5'), allowed: false, decidedBy: 'ROLE', denial: 'EXPLICIT', problems: [], sources: [support('DENY', restore, false)], overridden: [] },
        { tool: tool('c-tool', 'C tool', 'c1'), ...at('c1'), allowed: false, denial: 'DEFAULT', problems: [], sources: [], overridden: [] },
      ],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    const bob = personItem('Bob');
    const item = (name) => [...bob.querySelectorAll('li')].find((li) => li.querySelector('strong')?.textContent === name);
    const text = (name) => item(name).textContent;
    const names = (list) => [...list.children].map((li) => li.querySelector('strong').textContent);
    const folded = bob.querySelector('details.not-for-them');
    const denied = bob.querySelector('ul.denied');
    // What he may launch first; then what support denies him; the rest folded away
    page.equal(names(item('Status').parentElement).join(', '), 'Status, Verify backup (support), Report');
    page.equal(names(denied).join(', '), 'Other, Verify backup, Direct, Restore backup');
    page.equal(names(folded.querySelector('ul')).join(', '), 'Explicit only, C tool');
    page.equal(folded.open, false);
    page.equal(folded.querySelector('summary').textContent, 'Not for them (2)');

    page.equal(text('Status').includes('support allows launching it on zone A, inherited.'), true);
    page.equal(text('Verify backup (support)').includes('A variant of Verify backup, limited to database = reporting.'), true);
    page.equal(text('Verify backup (support)').includes("whether they may launch Verify backup doesn't count."), true);
    page.equal(text('Verify backup').includes('Denied by a rule on the tool itself.'), true);
    page.equal(text('Other').includes('Denied by a rule inherited from system A3.'), true);
    page.equal(text('Direct').includes('Denied by a rule inherited from zone B.'), true);
    page.equal(text('Report').includes('support allows launching it on system B5, inherited.'), true);
    page.equal(text('Restore backup').includes('Denied by a rule on the tool itself.'), true);
    page.equal(text('Restore backup').includes('support denies launching it on the tool itself.'), true);
    page.equal(text('Explicit only').includes('Denied by the rule for all, on the tool itself.'), true);
    page.equal(text('C tool').includes('No rule allows it: denied by default.'), true);
    for (const name of ['Status', 'Verify backup (support)', 'Report']) page.equal(text(name).includes('Denied'), false);
  },

  async 'admin: says what their own rule overrides, either way'(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    const mine = { kind: 'TOOL', id: 'mine', zone: 'general', name: 'Mine', retired: false };
    const at = { zone: { id: 'general', name: 'General' } };
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [
        { tool: VERIFY, ...at, allowed: true, decidedBy: 'USER', problems: [],
          sources: [{ tier: 'USER', decision: 'ALLOW', scope: VERIFY, inherited: false }],
          overridden: [{ tier: 'ROLE', role: 'support', decision: 'DENY', scope: VERIFY, inherited: false }] },
        { tool: mine, ...at, allowed: false, decidedBy: 'USER', denial: 'EXPLICIT', problems: [],
          sources: [{ tier: 'USER', decision: 'DENY', scope: mine, inherited: false }],
          overridden: [
            { tier: 'ROLE', role: 'ops', decision: 'ALLOW', scope: GENERAL, inherited: true },
            { tier: 'ROLE', role: 'staff', decision: 'ALLOW', scope: mine, inherited: false },
            { tier: 'ALL', decision: 'ALLOW', scope: GENERAL, inherited: true },
          ] },
        // Roles that agree with their own rule aren't contrasted with it
        { tool: { ...mine, id: 'same', name: 'Same' }, ...at, allowed: true, decidedBy: 'USER', problems: [],
          sources: [{ tier: 'USER', decision: 'ALLOW', scope: GENERAL, inherited: true }],
          overridden: [{ tier: 'ROLE', role: 'support', decision: 'ALLOW', scope: GENERAL, inherited: true }] },
        { tool: { ...mine, id: 'split', name: 'Split' }, ...at, allowed: false, decidedBy: 'USER', denial: 'INHERITED', problems: [],
          sources: [{ tier: 'USER', decision: 'DENY', scope: GENERAL, inherited: true }],
          overridden: [
            { tier: 'ROLE', role: 'ops', decision: 'ALLOW', scope: GENERAL, inherited: true },
            { tier: 'ROLE', role: 'staff', decision: 'DENY', scope: GENERAL, inherited: true },
          ] },
        // A role's Allow overrides the Deny for all
        { tool: PURGE, ...at, allowed: true, decidedBy: 'ROLE', problems: [],
          sources: [{ tier: 'ROLE', role: 'staff', decision: 'ALLOW', scope: PURGE, inherited: false }],
          overridden: [{ tier: 'ALL', decision: 'DENY', scope: GENERAL, inherited: true }] },
      ],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    const text = personItem('Bob').textContent;
    page.equal(text.includes('Their own rule allows it, though support denies it.'), true);
    page.equal(text.includes('Their own rule denies it, though ops allows it and staff allows it.'), true);
    page.equal(text.includes('Overridden: The rule for all allows launching it on zone General, inherited.'), true);
    page.equal(text.includes("Their own rule decides, whatever their roles' rules say; support agrees, though only their own rule counts."), true);
    page.equal(text.includes('Their own rule denies it, though ops allows it; staff agrees, though only their own rule counts.'), true);
    page.equal(text.includes('though support allows it'), false);
    page.equal(text.includes('though staff denies it'), false);
    page.equal(text.includes("Their roles' rules decide."), true);
    page.equal(text.includes('Overridden: The rule for all denies launching it on zone General, inherited.'), true);
    page.equal(text.includes('an Allow of one role wins over a Deny of another'), false);
  },

  async "admin: explains a variant by its own rules, whether its base is allowed or not"(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    const at = { zone: { id: 'general', name: 'General' } };
    const variantOf = (id, name, limits) => ({ tool: { kind: 'TOOL', id, zone: 'general', name, retired: false }, variant: { base: VERIFY, limits } });
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [
        { tool: VERIFY, ...at, allowed: false, decidedBy: 'ROLE', denial: 'EXPLICIT', problems: [],
          sources: [{ tier: 'ROLE', role: 'support', decision: 'DENY', scope: VERIFY, inherited: false }], overridden: [] },
        { ...variantOf('verify-support', 'Verify (support)', [REPORTING]), ...at, allowed: true, decidedBy: 'ROLE', problems: [],
          sources: [{ tier: 'ROLE', role: 'support', decision: 'ALLOW', scope: { kind: 'TOOL', id: 'verify-support', zone: 'general', name: 'Verify (support)', retired: false }, inherited: false }],
          overridden: [] },
        // Denied by the rule for all: folded, and its sensitive limit stays hidden
        { ...variantOf('verify-ops', 'Verify (ops)', [{ parameter: 'token', hidden: true }]), ...at, allowed: false, decidedBy: 'ALL', denial: 'ALL',
          problems: [], sources: [{ tier: 'ALL', decision: 'DENY', scope: GENERAL, inherited: true }], overridden: [] },
      ],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    const text = personItem('Bob').textContent;
    page.equal(text.includes("A variant of Verify, limited to database = reporting. Its own rules decide; whether they may launch Verify doesn't count."), true);
    page.equal(text.includes("A variant of Verify, limited to token: limited, not shown. Its own rules decide; whether they may launch Verify doesn't count."), true);
    page.equal(text.includes('Denied by the rule for all, on zone General, inherited.'), true);
  },

  async 'admin: with no tool for them, says so'(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [{ tool: PURGE, zone: { id: 'general', name: 'General' }, allowed: false, denial: 'DEFAULT', problems: [], sources: [], overridden: [] }],
    }));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    page.equal(personItem('Bob').textContent.includes('No rule of theirs allows a tool'), true);
    page.equal(personItem('Bob').querySelector('details.not-for-them summary').textContent, 'Not for them (1)');
  },

  async 'admin: Access clicked again while it loads closes it, and its answer is ignored'(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    accessButton('Bob').click();
    page.equal(expanded('Bob'), 'false');
    page.equal(details('Bob').length, 0);
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB));
    await page.sleep(50);
    page.equal(details('Bob').length, 0);
    page.equal(expanded('Bob'), 'false');
    // Open again: once
    accessButton('Bob').click();
    page.equal(expanded('Bob'), 'true');
    page.equal(details('Bob')[0].textContent, 'Loading');
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB));
    await page.until('the details', () => personItem('Bob').querySelector('.person h3'));
    page.equal(details('Bob').length, 1);
    accessButton('Bob').click();
    page.equal(details('Bob').length, 0);
    page.equal(expanded('Bob'), 'false');
  },

  async 'admin: opening one person leaves another as it is'(page) {
    await openAdmin(page);
    accessButton('Alice').click();
    const alice = await page.request('GET', '/admin/people/alice');
    accessButton('Bob').click();
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB));
    alice.answer(200, accessOf(ALICE));
    await page.until('both', () => personItem('Alice').querySelector('.person h3') && personItem('Bob').querySelector('.person h3'));
    page.equal(expanded('Alice'), 'true');
    page.equal(expanded('Bob'), 'true');
    page.equal(details('Alice').length + details('Bob').length, 2);
  },

  async 'admin: an answer for someone the search has taken away changes nothing'(page) {
    await openAdmin(page);
    accessButton('Alice').click();
    const alice = await page.request('GET', '/admin/people/alice');
    const find = document.getElementById('find');
    find.value = 'bob';
    find.dispatchEvent(new Event('input'));
    accessButton('Bob').click();
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB));
    await page.until('his details', () => personItem('Bob').querySelector('.person h3'));
    alice.answer(500, { title: 'Internal Server Error', status: 500, code: 'internal_error', detail: 'Alice failed' });
    await page.sleep(50);
    page.equal(document.getElementById('error').hidden, true);
    page.equal(details('Bob').length, 1);
    page.equal(expanded('Bob'), 'true');
  },

  async 'admin: a 403 clears the page, also of an older request, and nothing comes back'(page) {
    await openAdmin(page);
    accessButton('Alice').click();
    const alice = await page.request('GET', '/admin/people/alice');
    accessButton('Bob').click();
    (await page.request('GET', '/admin/people/bob')).answer(403, { title: 'Forbidden', status: 403, code: 'denied', detail: 'Only admins may do this' });
    await page.until('the refusal', () => !document.getElementById('error').hidden);
    page.equal(page.text('error'), 'Only admins may do this');
    page.equal(document.getElementById('people-page').hidden, true);
    page.equal(document.querySelectorAll('#people > li').length, 0);
    alice.answer(200, accessOf(ALICE));
    await page.sleep(50);
    page.equal(document.getElementById('people-page').hidden, true);
    page.equal(document.querySelectorAll('#people li').length, 0);
    page.equal(document.body.textContent.includes('alice@example.com'), false);
    page.equal(page.text('error'), 'Only admins may do this');
  },

  async 'admin: read-only shows no way to change anything'(page) {
    await openAdmin(page, { ...PEOPLE, readOnly: true });
    page.equal(document.getElementById('read-only').hidden, false);
    page.equal(page.text('read-only'), 'Read-only · Change configuration by import');
    page.equal(document.getElementById('add-person').hidden, true);
    page.equal(buttonOf('Bob', 'Edit').hidden, true);
    page.equal(document.getElementById('editable').hidden, true);
  },

  async 'admin: adds someone, and confirms that they become an admin'(page) {
    await openAdmin(page);
    page.equal(document.getElementById('read-only').hidden, true);
    document.getElementById('add-person').click();
    const form = document.querySelector('#new-person form.editor');
    type(form.querySelector('input[type=text]'), 'dave@example.com');
    const plain = await page.request('POST', '/admin/people/preview');
    page.equal(plain.text, '{"revision":"13-87ec6580","certIdentity":"dave@example.com","enabled":true,"roles":[]}');
    plain.answer(200, previewOf({}));
    await page.until('it can be added', () => !saveButton(form).disabled);
    tick(roleBox(form, 'admins'));
    page.equal(saveButton(form).disabled, true);
    const admin = await page.request('POST', '/admin/people/preview');
    page.equal(admin.body.roles.join(), 'admins');
    admin.answer(200, previewOf({ needs: ['ADMIN'], newAdmins: ['dave@example.com'] }));
    await page.until('the question', () => boxFor(form, 'admin'));
    page.equal(form.textContent.includes('dave@example.com will be an admin'), true);
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'admin'));
    page.equal(saveButton(form).disabled, false);
    saveButton(form).click();
    const added = await page.request('POST', '/admin/people', true);
    page.equal(JSON.stringify(added.body.confirmed), '{"admin":true,"disable":false,"recordings":0}');
    page.equal(added.body.certIdentity, 'dave@example.com');
    added.answer(200, { revision: '14-0f0f', changed: true, id: 'dave' });
    (await page.request('GET', '/admin/people')).answer(200, { ...PEOPLE, revision: '14-0f0f', items: [ALICE, BOB, person('Dave', 'dave@example.com')] });
    await page.until('Dave', () => personItem('Dave'));
    page.equal(document.querySelector('#new-person form'), null);
  },

  async 'admin: only the latest preview counts, and a change takes back what was confirmed'(page) {
    const form = await editBob(page);
    type(form.querySelector('input[type=text]'), 'Robert');
    const late = await page.request('POST', '/admin/people/bob/preview');
    tick(roleBox(form, 'admins'));
    const latest = await page.request('POST', '/admin/people/bob/preview');
    page.equal(latest.text, '{"revision":"13-87ec6580","displayName":"Robert","roles":["support","admins"]}');
    latest.answer(200, previewOf({ needs: ['ADMIN'], newAdmins: ['Bob@Example.com'] }));
    await page.until('the question', () => boxFor(form, 'admin'));
    late.answer(200, previewOf({}));
    await page.sleep(50);
    page.equal(boxFor(form, 'admin') !== null, true);
    tick(boxFor(form, 'admin'));
    page.equal(saveButton(form).disabled, false);
    // Another change: asked again, and confirmed again
    tick(roleBox(form, 'staff'));
    page.equal(boxFor(form, 'admin'), null);
    page.equal(saveButton(form).disabled, true);
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({ needs: ['ADMIN'], newAdmins: ['Bob@Example.com'] }));
    await page.until('the question again', () => boxFor(form, 'admin'));
    page.equal(boxFor(form, 'admin').checked, false);
    page.equal(saveButton(form).disabled, true);
  },

  async 'admin: asked to confirm more, it shows what it does now and saves nothing by itself'(page) {
    const form = await editBob(page);
    tick(roleBox(form, 'staff'));
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({ needs: ['RECORDINGS'], exposure: 3, exposedPeople: ['bob@example.com'] }));
    await page.until('the question', () => boxFor(form, 'recordings'));
    page.equal(form.textContent.includes("3 of others' recordings become visible, to bob@example.com, also"), true);
    tick(boxFor(form, 'recordings'));
    saveButton(form).click();
    const saved = await page.request('PUT', '/admin/people/bob');
    page.equal(JSON.stringify(saved.body), '{"revision":"13-87ec6580","roles":["staff","support"],"confirmed":{"admin":false,"disable":false,"recordings":3}}');
    // One recording counts once, however many see it: everyone who does is named
    const ten = [...Array(10).keys()].map((n) => `reviewer-${n}@example.com`);
    saved.answer(409, conflict('confirmation_needed', { currentRevision: '13-87ec6580', preview: previewOf({ needs: ['RECORDINGS'], exposure: 5, exposedPeople: ten }) }));
    await page.until('the new count', () => form.textContent.includes("5 of others' recordings"));
    page.equal(form.textContent.includes(`become visible, to ${ten.join(', ')}, also`), true);
    page.equal(form.textContent.includes('What this does has changed since you confirmed it'), true);
    page.equal(boxFor(form, 'recordings').checked, false);
    page.equal(saveButton(form).disabled, true);
    await page.sleep(400);
    page.equal(page.waiting('PUT', '/admin/people/bob'), false);
    page.equal(roleBox(form, 'staff').checked, true);
  },

  async 'admin: after another change of someone else, what was typed stays, and has to be saved again'(page) {
    const form = await editBob(page);
    type(form.querySelector('input[type=text]'), 'Robert');
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/people/bob')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, { revision: '14-0f0f' }));
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '14-0f0f' });
    const again = await page.request('POST', '/admin/people/bob/preview');
    page.equal(again.text, '{"revision":"14-0f0f","displayName":"Robert"}');
    again.answer(200, previewOf({}, { revision: '14-0f0f' }));
    await page.until('it can be saved again', () => !saveButton(form).disabled);
    page.equal(form.querySelector('p.error').textContent, 'Something else changed. Review the impact and save again.');
    page.equal(form.querySelector('input[type=text]').value, 'Robert');
    page.equal(page.waiting('PUT', '/admin/people/bob'), false);
  },

  async 'admin: after a change of the same person, it shows what they are now beside what was typed'(page) {
    const form = await editBob(page);
    type(form.querySelector('input[type=text]'), 'Robert');
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/people/bob')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    // An import made a role, and gave it to him
    const bobby = { ...BOB, displayName: 'Bobby', roles: ['support', 'newer'] };
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(bobby, {
      revision: '14-0f0f', lastChange: { revision: '14-0f0f', source: 'IMPORT', changedAt: '2026-12-27T10:00:00Z' },
    }));
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '14-0f0f', roles: [...ROLES, { id: 'newer', admin: false, manageTerminals: false }] });
    const again = await page.request('POST', '/admin/people/bob/preview');
    // Only the name was changed here: his roles, now with the new one, stay as they are
    page.equal(again.text, '{"revision":"14-0f0f","displayName":"Robert"}');
    again.answer(200, previewOf({}, { revision: '14-0f0f' }));
    await page.until('it can be saved again', () => !saveButton(form).disabled);
    const notice = form.querySelector('p.error').textContent;
    page.equal(notice.includes('Someone else changed Bobby meanwhile. Now: Bobby, enabled, roles support, newer, by CLI import'), true);
    page.equal(form.querySelector('input[type=text]').value, 'Robert');
    page.equal(roleBox(form, 'newer').checked, true);
    page.equal(roleBox(form, 'support').checked, true);
    page.equal(page.waiting('PUT', '/admin/people/bob'), false);
    saveButton(form).click();
    page.equal((await page.request('PUT', '/admin/people/bob')).text, '{"revision":"14-0f0f","displayName":"Robert","confirmed":{"admin":false,"disable":false,"recordings":0}}');
  },

  async 'admin: taking away their own rights is warned of, not asked'(page) {
    await openAdmin(page, { ...PEOPLE, items: [{ ...ALICE, recoveryAdmin: false, roles: ['staff', 'admins'], adminRoles: ['admins'] }, BOB] });
    buttonOf('Alice', 'Edit').click();
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { changed: false }));
    const form = editorOf('Alice');
    tick(roleBox(form, 'admins'), false);
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({ lostAdmins: ['alice@example.com'], ownAdminLost: true }));
    await page.until('the warning', () => form.textContent.includes('You are taking away your own admin rights'));
    page.equal(form.querySelectorAll('input[data-confirm]').length, 0);
    page.equal(saveButton(form).disabled, false);
  },

  async 'admin: someone added the same identity first'(page) {
    await openAdmin(page);
    document.getElementById('add-person').click();
    const form = document.querySelector('#new-person form.editor');
    type(form.querySelector('input[type=text]'), 'dave@example.com');
    (await page.request('POST', '/admin/people/preview')).answer(200, previewOf({}));
    await page.until('it can be added', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('POST', '/admin/people', true)).answer(409, conflict('identity_taken', { currentRevision: '14-0f0f' }));
    await page.until('the refusal', () => !form.querySelector('p.error').hidden);
    page.equal(form.querySelector('p.error').textContent.includes('Someone has this certificate identity already'), true);
    page.equal(saveButton(form).disabled, true);
    page.equal(form.querySelector('input[type=text]').value, 'dave@example.com');
    await page.sleep(400);
    page.equal(page.waiting('POST', '/admin/people', true), false);
    // Another identity is asked about at the current revision
    type(form.querySelector('input[type=text]'), 'dave2@example.com');
    page.equal((await page.request('POST', '/admin/people/preview')).body.revision, '14-0f0f');
  },

  async 'admin: disabling someone is confirmed, with the terminals that end'(page) {
    const form = await editBob(page);
    tick(form.querySelector('.editor input[type=checkbox]:not([value])'), false);
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({ needs: ['DISABLE'], disabled: ['Bob@Example.com'], runningTerminals: 2 }));
    await page.until('the question', () => boxFor(form, 'disable'));
    page.equal(form.textContent.includes("Bob@Example.com won't be able to sign in. Their 2 running terminals will end."), true);
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'disable'));
    saveButton(form).click();
    const saved = await page.request('PUT', '/admin/people/bob');
    page.equal(JSON.stringify(saved.body), '{"revision":"13-87ec6580","enabled":false,"confirmed":{"admin":false,"disable":true,"recordings":0}}');
  },

  async 'admin: what someone disabled can no longer launch is for being disabled, not for a rule'(page) {
    const form = await editBob(page);
    tick(form.querySelector('.editor input[type=checkbox]:not([value])'), false);
    // As the gateway has it: staff still allows Purge, so there's no rule to name
    const lost = { tool: PURGE, zone: { id: 'general', name: 'General' }, allowed: false, because: 'DISABLED', sources: [] };
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({
      needs: ['DISABLE'], disabled: ['Bob@Example.com'], launches: [{ certIdentity: 'Bob@Example.com', changes: [lost] }],
    }));
    await page.until('what it does', () => form.textContent.includes('Can no longer launch'));
    page.equal(form.textContent.includes("Bob@Example.com: Can no longer launch Purge (General): they're disabled, so they can't sign in."), true);
    page.equal(form.textContent.includes('allows launching it'), false);
    page.equal(form.textContent.includes('no rule allows it'), false);
  },

  async 'admin: a change shows what each person may launch now, and no longer'(page) {
    const form = await editBob(page);
    tick(roleBox(form, 'staff'));
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({ launches: [{ certIdentity: 'Bob@Example.com', changes: BOB_LAUNCHES }], you: 'alice@example.com' }));
    await page.until('what it does', () => form.textContent.includes('Can no longer launch'));
    page.equal(form.textContent.includes('Bob@Example.com: Can no longer launch Verify (General): The rule for all denies launching it on zone General, inherited.'), true);
    page.equal(form.textContent.includes('Bob@Example.com: May launch Purge (General) now: staff allows launching it on the tool itself.'), true);
    // Shown, not asked
    page.equal(form.querySelectorAll('input[data-confirm]').length, 0);
    page.equal(saveButton(form).disabled, false);
  },

  async 'admin: roles changed here are changes to what they have now, read at one revision'(page) {
    const form = await editBob(page);
    tick(roleBox(form, 'staff'));
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/people/bob')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    const newer = [...ROLES, { id: 'newer', admin: false, manageTerminals: false }];
    // Meanwhile he got the new role, and lost the one he had
    const bobby = { ...BOB, roles: ['newer'] };
    // Read as another change came: the two don't go together, so they're read again
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(bobby, { revision: '14-0f0f' }));
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '15-1a1a', roles: newer });
    await page.sleep(50);
    page.equal(page.waiting('POST', '/admin/people/bob/preview'), false);
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(bobby, { revision: '15-1a1a' }));
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '15-1a1a', roles: newer });
    const again = await page.request('POST', '/admin/people/bob/preview');
    page.equal(again.text, '{"revision":"15-1a1a","roles":["staff","newer"]}');
    again.answer(200, previewOf({}, { revision: '15-1a1a' }));
    await page.until('it can be saved again', () => !saveButton(form).disabled);
    page.equal(roleBox(form, 'staff').checked, true);
    page.equal(roleBox(form, 'support').checked, false);
    page.equal(roleBox(form, 'newer').checked, true);
    await page.sleep(400);
    page.equal(page.waiting('PUT', '/admin/people/bob'), false);
  },

  async 'admin: a role ticked for someone new that is gone meanwhile is left out, and said so'(page) {
    await openAdmin(page);
    document.getElementById('add-person').click();
    const form = document.querySelector('#new-person form.editor');
    type(form.querySelector('input[type=text]'), 'dave@example.com');
    tick(roleBox(form, 'support'));
    (await page.request('POST', '/admin/people/preview')).answer(200, previewOf({}));
    await page.until('it can be added', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('POST', '/admin/people', true)).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '14-0f0f', roles: ROLES.filter((r) => r.id !== 'support') });
    const again = await page.request('POST', '/admin/people/preview');
    page.equal(again.text, '{"revision":"14-0f0f","certIdentity":"dave@example.com","enabled":true,"roles":[]}');
    page.equal(form.querySelector('p.error').textContent.includes("The role support is gone, so it's left out."), true);
    page.equal(roleBox(form, 'support'), null);
  },

  async 'admin: what is changed back is not a change'(page) {
    const form = await editBob(page);
    const name = form.querySelector('input[type=text]');
    type(name, 'Robert');
    type(name, 'Bob');
    tick(roleBox(form, 'support'), false);
    tick(roleBox(form, 'support'));
    const asked = await page.request('POST', '/admin/people/bob/preview');
    page.equal(asked.text, '{"revision":"13-87ec6580"}');
  },

  async 'admin: an answer for what was typed before does not make it savable'(page) {
    const form = await editBob(page);
    const name = form.querySelector('input[type=text]');
    type(name, 'Robert');
    const old = await page.request('POST', '/admin/people/bob/preview');
    type(name, ' ');
    old.answer(200, previewOf({}));
    await page.sleep(50);
    page.equal(saveButton(form).disabled, true);
    page.equal(form.textContent.includes('Nothing to save'), false);
    (await page.request('POST', '/admin/people/bob/preview')).answer(400, { title: 'Bad Request', status: 400, code: 'invalid_change', detail: 'the display name is empty' });
    await page.until('the refusal', () => !form.querySelector('p.error').hidden);
    page.equal(saveButton(form).disabled, true);
  },

  async 'admin: nothing can be changed while a save is on its way, and what can not be changed stays so'(page) {
    await openAdmin(page);
    buttonOf('Alice', 'Edit').click();
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { changed: false }));
    const form = editorOf('Alice');
    const name = form.querySelector('input[type=text]');
    const enabled = form.querySelector('.editor input[type=checkbox]:not([value])');
    page.equal(enabled.matches(':disabled'), true);
    type(name, 'Roberta');
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    const saving = await page.request('PUT', '/admin/people/alice');
    for (const control of [name, enabled, roleBox(form, 'staff'), saveButton(form), [...form.querySelectorAll('button')].find((b) => b.textContent === 'Cancel')]) {
      page.equal(control.matches(':disabled'), true);
    }
    saving.answer(400, { title: 'Bad Request', status: 400, code: 'invalid_change', detail: 'the display name is too long' });
    await page.until('the refusal', () => !form.querySelector('p.error').hidden);
    page.equal(name.matches(':disabled'), false);
    page.equal(roleBox(form, 'staff').matches(':disabled'), false);
    page.equal(enabled.matches(':disabled'), true);
    page.equal(name.value, 'Roberta');
  },

  async 'admin: a name the input can not show is not sent unless it is typed in'(page) {
    const lee = person('Bob\nLee', 'lee@example.com', { roles: ['support'] });
    await openAdmin(page, { ...PEOPLE, items: [ALICE, { ...lee, id: 'lee' }] });
    buttonOf('Bob\nLee', 'Edit').click();
    const first = await page.request('POST', '/admin/people/lee/preview');
    page.equal(first.text, '{"revision":"13-87ec6580"}');
    first.answer(200, previewOf({}, { changed: false }));
    const form = editorOf('Bob\nLee');
    tick(roleBox(form, 'staff'));
    page.equal((await page.request('POST', '/admin/people/lee/preview')).text, '{"revision":"13-87ec6580","roles":["staff","support"]}');
  },

  async 'admin: reopened after another save, an editor starts from what they are now'(page) {
    const three = ['auditor', 'everyone', 'newer'].map((id) => ({ id, admin: false, manageTerminals: false }));
    const bob = (roles, more) => ({ ...BOB, roles, ...more });
    await openAdmin(page, { ...PEOPLE, roles: three, items: [ALICE, bob(['auditor', 'everyone', 'newer'])] });
    buttonOf('Bob', 'Edit').click();
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}, { changed: false }));
    buttonOf('Alice', 'Edit').click();
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { changed: false }));
    // Another admin takes everyone away from Bob; Alice is saved after the conflict that makes
    const alice = editorOf('Alice');
    type(alice.querySelector('input[type=text]'), 'Alicia');
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}));
    await page.until('Alice can be saved', () => !saveButton(alice).disabled);
    saveButton(alice).click();
    (await page.request('PUT', '/admin/people/alice')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    (await page.request('GET', '/admin/people/alice')).answer(200, accessOf(ALICE, { revision: '14-0f0f' }));
    const without = { ...PEOPLE, revision: '14-0f0f', roles: three, items: [ALICE, bob(['auditor', 'newer'])] };
    (await page.request('GET', '/admin/people', true)).answer(200, without);
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { revision: '14-0f0f' }));
    await page.until('Alice can be saved again', () => !saveButton(alice).disabled);
    saveButton(alice).click();
    (await page.request('PUT', '/admin/people/alice')).answer(200, { revision: '15-2b2b', changed: true, id: 'alice' });
    (await page.request('GET', '/admin/people', true)).answer(200, {
      ...without, revision: '15-2b2b', items: [{ ...ALICE, displayName: 'Alicia' }, bob(['auditor', 'newer'])],
    });
    await page.until('the list again', () => personItem('Alicia'));
    // Bob's editor was open all along, with what he was before
    [...editorOf('Bob').querySelectorAll('button')].find((b) => b.textContent === 'Cancel').click();
    page.equal(personItem('Bob').textContent.includes('auditor, newer'), true);
    buttonOf('Bob', 'Edit').click();
    const first = await page.request('POST', '/admin/people/bob/preview');
    page.equal(first.text, '{"revision":"15-2b2b"}');
    first.answer(200, previewOf({}, { changed: false, revision: '15-2b2b' }));
    const form = editorOf('Bob');
    page.equal(roleBox(form, 'everyone').checked, false);
    tick(roleBox(form, 'newer'), false);
    page.equal((await page.request('POST', '/admin/people/bob/preview')).text, '{"revision":"15-2b2b","roles":["auditor"]}');
  },

  async 'admin: an entry shown before the list was read again edits at the revision it was shown at'(page) {
    await openAdmin(page);
    buttonOf('Bob', 'Edit').click();
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}, { changed: false }));
    // Kept as it was, with its editor, while the list is read again after another save
    const old = buttonOf('Bob', 'Edit');
    buttonOf('Alice', 'Edit').click();
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { changed: false }));
    const alice = editorOf('Alice');
    type(alice.querySelector('input[type=text]'), 'Alicia');
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}));
    await page.until('Alice can be saved', () => !saveButton(alice).disabled);
    saveButton(alice).click();
    (await page.request('PUT', '/admin/people/alice')).answer(200, { revision: '14-0f0f', changed: true, id: 'alice' });
    (await page.request('GET', '/admin/people', true)).answer(200, { ...PEOPLE, revision: '14-0f0f', items: [{ ...ALICE, displayName: 'Alicia' }, BOB] });
    await page.until('the list again', () => personItem('Alicia'));
    [...editorOf('Bob').querySelectorAll('button')].find((b) => b.textContent === 'Cancel').click();
    // That entry's Edit, as it would be if it were still shown: it goes with what it showed
    old.click();
    page.equal((await page.request('POST', '/admin/people/bob/preview')).text, '{"revision":"13-87ec6580"}');
  },

  async 'admin: cancelling one editor keeps the others, and what was typed in them'(page) {
    await openAdmin(page);
    buttonOf('Bob', 'Edit').click();
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}, { changed: false }));
    buttonOf('Alice', 'Edit').click();
    (await page.request('POST', '/admin/people/alice/preview')).answer(200, previewOf({}, { changed: false }));
    const alice = editorOf('Alice');
    const name = alice.querySelector('input[type=text]');
    type(name, 'Alicia');
    tick(roleBox(alice, 'support'));
    const pending = await page.request('POST', '/admin/people/alice/preview');
    [...editorOf('Bob').querySelectorAll('button')].find((b) => b.textContent === 'Cancel').click();
    page.equal(editorOf('Bob'), null);
    page.equal(editorOf('Alice'), alice);
    page.equal(name.value, 'Alicia');
    page.equal(roleBox(alice, 'support').checked, true);
    // Its preview on the way still counts
    pending.answer(200, previewOf({}));
    await page.until('Alice can be saved', () => !saveButton(alice).disabled);
  },

  async 'admin: lists roles with members and settings, marks what is retired, and what can not be read'(page) {
    await openRoles(page);
    page.equal(document.getElementById('people-page').hidden, true);
    page.equal(document.getElementById('roles-editable').hidden, false);
    const staff = roleItem('staff').textContent;
    page.equal(staff.includes('Everyone here'), true);
    page.equal(staff.includes('manages all terminals · Members: Alice (alice@example.com)'), true);
    page.equal(staff.includes('Zone General: launch: allow'), true);
    page.equal(staff.includes("Tool Verify: launch: deny. As stored, its launch rule isn't valid, so it denies"), true);
    page.equal(staff.includes('Tool Old (retired): launch: deny. Retired: kept, but its launch rule does nothing now'), true);
    page.equal(staff.includes('does nothing.'), false);
    page.equal(roleItem('support').textContent.includes('No launch rules of its own'), true);
    page.equal(roleItem('support').textContent.includes('reviewer · Members: Bob'), true);
    page.equal(roleItem('admins').textContent.includes('admin · No members'), true);
  },

  async 'admin: read-only shows no way to change roles'(page) {
    await openRoles(page, { ...ROLE_LIST, readOnly: true });
    page.equal(document.getElementById('roles-read-only').hidden, false);
    page.equal(document.getElementById('add-role').hidden, true);
    page.equal(roleButton('staff', 'Edit').hidden, true);
    page.equal(roleButton('staff', 'Remove').hidden, true);
  },

  async 'admin: a 403 for roles clears both pages'(page) {
    await openAdmin(page);
    document.querySelector('nav.tabs [data-tab=roles]').click();
    (await page.request('GET', '/admin/roles')).answer(403, { title: 'Forbidden', status: 403, code: 'denied', detail: 'Only admins may do this' });
    await page.until('the refusal', () => !document.getElementById('error').hidden);
    page.equal(document.getElementById('roles-page').hidden, true);
    page.equal(document.getElementById('people-page').hidden, true);
    page.equal(document.body.textContent.includes('alice@example.com'), false);
  },

  async 'admin: adds a role, and confirms that it makes admins'(page) {
    await openRoles(page);
    document.getElementById('add-role').click();
    const form = document.querySelector('#new-role form.editor');
    const [id, description] = form.querySelectorAll('input[type=text]');
    type(id, 'auditors');
    type(description, 'Reads casts');
    const plain = await page.request('POST', '/admin/roles/preview');
    page.equal(plain.text, '{"revision":"13-87ec6580","id":"auditors","description":"Reads casts","admin":false,"reviewer":false,"manageTerminals":false}');
    plain.answer(200, previewOf({}));
    await page.until('it can be added', () => !saveButton(form).disabled);
    tick(form.querySelector('input[data-flag=admin]'));
    page.equal(saveButton(form).disabled, true);
    (await page.request('POST', '/admin/roles/preview')).answer(200, previewOf({ needs: ['ADMIN'], newAdmins: ['carol@example.com'] }));
    await page.until('the question', () => boxFor(form, 'admin'));
    page.equal(form.textContent.includes('carol@example.com will be an admin'), true);
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'admin'));
    saveButton(form).click();
    const added = await page.request('POST', '/admin/roles', true);
    page.equal(added.text, '{"revision":"13-87ec6580","id":"auditors","description":"Reads casts","admin":true,"reviewer":false,"manageTerminals":false,"confirmed":{"admin":true,"disable":false,"recordings":0}}');
    added.answer(200, { revision: '14-0f0f', changed: true, id: 'auditors' });
    (await page.request('GET', '/admin/roles', true)).answer(200, { ...ROLE_LIST, revision: '14-0f0f', items: [...ROLE_LIST.items, roleOf('auditors', { admin: true })] });
    await page.until('the new role', () => roleItem('auditors'));
    page.equal(document.querySelector('#new-role form'), null);
  },

  async 'admin: someone added the same role first'(page) {
    await openRoles(page);
    document.getElementById('add-role').click();
    const form = document.querySelector('#new-role form.editor');
    type(form.querySelector('input[type=text]'), 'support');
    (await page.request('POST', '/admin/roles/preview')).answer(409, conflict('role_taken', { currentRevision: '14-0f0f' }));
    await page.until('the refusal', () => !form.querySelector('p.error').hidden);
    page.equal(form.querySelector('p.error').textContent, 'There is a role with this id already. Find it in the list.');
    page.equal(saveButton(form).disabled, true);
    type(form.querySelector('input[type=text]'), 'support2');
    page.equal((await page.request('POST', '/admin/roles/preview')).body.revision, '14-0f0f');
  },

  async 'admin: managing all terminals is shown, also for yourself, and not asked'(page) {
    const form = await editRole(page, 'support');
    tick(form.querySelector('input[data-flag=manageTerminals]'));
    const asked = await page.request('POST', '/admin/roles/support/preview');
    page.equal(asked.text, '{"revision":"13-87ec6580","manageTerminals":true}');
    asked.answer(200, previewOf({ gainedManage: ['alice@example.com', 'Bob@Example.com'], you: 'alice@example.com' }));
    await page.until('what it does', () => form.textContent.includes('will manage all terminals'));
    page.equal(form.textContent.includes("alice@example.com (you), Bob@Example.com will manage all terminals: see and end everyone's."), true);
    page.equal(form.querySelectorAll('input[data-confirm]').length, 0);
    page.equal(saveButton(form).disabled, false);
  },

  async 'admin: what is changed back in a role is not a change, and only the latest preview counts'(page) {
    const form = await editRole(page, 'staff');
    const description = form.querySelector('input[type=text]');
    const admin = form.querySelector('input[data-flag=admin]');
    type(description, 'Others');
    const old = await page.request('POST', '/admin/roles/staff/preview');
    type(description, 'Everyone here');
    tick(admin);
    tick(admin, false);
    old.answer(200, previewOf({}));
    const latest = await page.request('POST', '/admin/roles/staff/preview');
    page.equal(latest.text, '{"revision":"13-87ec6580"}');
    await page.sleep(50);
    page.equal(saveButton(form).disabled, true);
    latest.answer(200, previewOf({}, { changed: false }));
    await page.until('nothing to save', () => form.textContent.includes('Nothing to save'));
    page.equal(saveButton(form).disabled, true);
  },

  async 'admin: nothing in a role can be changed while it is saved'(page) {
    const form = await editRole(page, 'staff');
    const description = form.querySelector('input[type=text]');
    type(description, 'Others');
    (await page.request('POST', '/admin/roles/staff/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    const saving = await page.request('PUT', '/admin/roles/staff');
    for (const control of [description, form.querySelector('input[data-flag=admin]'), saveButton(form)]) page.equal(control.matches(':disabled'), true);
    saving.answer(400, { title: 'Bad Request', status: 400, code: 'invalid_change', detail: 'the description has more than 255 characters' });
    await page.until('the refusal', () => !form.querySelector('p.error').hidden);
    page.equal(description.matches(':disabled'), false);
    page.equal(description.value, 'Others');
    page.equal(saveButton(form).disabled, true);
  },

  async 'admin: after a change of the same role, what was typed stays, beside what it is now'(page) {
    const form = await editRole(page, 'staff');
    type(form.querySelector('input[type=text]'), 'Others');
    (await page.request('POST', '/admin/roles/staff/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/roles/staff')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    const changed = ROLE_LIST.items.map((r) => (r.id === 'staff' ? { ...r, admin: true } : r));
    (await page.request('GET', '/admin/roles', true)).answer(200, { ...ROLE_LIST, revision: '14-0f0f', items: changed });
    const again = await page.request('POST', '/admin/roles/staff/preview');
    // Only the description was changed here: it's an admin role now, and stays so
    page.equal(again.text, '{"revision":"14-0f0f","description":"Others"}');
    again.answer(200, previewOf({}, { revision: '14-0f0f' }));
    await page.until('it can be saved again', () => !saveButton(form).disabled);
    page.equal(form.querySelector('p.error').textContent.includes('Someone else changed staff meanwhile. Now: "Everyone here", admin, not reviewer, manages all terminals.'), true);
    page.equal(form.querySelector('input[data-flag=admin]').checked, true);
    page.equal(form.querySelector('input[type=text]').value, 'Others');
    page.equal(page.waiting('PUT', '/admin/roles/staff'), false);
  },

  async 'admin: a role removed meanwhile can not be saved'(page) {
    const form = await editRole(page, 'support');
    type(form.querySelector('input[type=text]'), 'Helpdesk');
    (await page.request('POST', '/admin/roles/support/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/roles/support')).answer(409, conflict('revision_conflict', { currentRevision: '14-0f0f' }));
    (await page.request('GET', '/admin/roles', true)).answer(200, { ...ROLE_LIST, revision: '14-0f0f', items: ROLE_LIST.items.filter((r) => r.id !== 'support') });
    await page.until('the notice', () => form.querySelector('p.error').textContent.includes('Someone else removed the role support meanwhile'));
    await page.sleep(400);
    page.equal(page.waiting('POST', '/admin/roles/support/preview'), false);
    page.equal(saveButton(form).disabled, true);
  },

  async 'admin: removing a role lists what goes and what changes for each member, and has to be confirmed'(page) {
    await openRoles(page);
    roleButton('support', 'Remove').click();
    const form = roleForm('support');
    const asked = await page.request('POST', '/admin/roles/support/deletion/preview');
    page.equal(asked.text, '{"revision":"13-87ec6580"}');
    asked.answer(200, previewOf(REMOVAL));
    await page.until('the question', () => boxFor(form, 'removal'));
    const text = form.textContent;
    page.equal(text.includes("Remove support, with its 2 memberships and 2 settings, 1 of them for what's retired. Adding support again gives none of them back."), true);
    page.equal(text.includes('Bob (Bob@Example.com)'), true);
    page.equal(text.includes('Tool Old (retired): launch: deny'), true);
    page.equal(text.includes('Can no longer launch Verify (General): The rule for all denies launching it on zone General, inherited.'), true);
    page.equal(text.includes('May launch Purge (General) now: staff allows launching it on the tool itself.'), true);
    // Said member by member, not again for everyone
    page.equal(text.includes('Bob@Example.com: Can no longer launch'), false);
    page.equal(text.includes('No longer a reviewer, but a user: sees their own recordings of the tools they may launch.'), true);
    page.equal(text.includes('Alice (alice@example.com), you'), true);
    page.equal(text.includes('Loses nothing: their other roles give all of it.'), true);
    page.equal(text.includes('dummy'), false);
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'removal'));
    page.equal(saveButton(form).disabled, false);
    saveButton(form).click();
    const removed = await page.request('POST', '/admin/roles/support/deletion', true);
    page.equal(removed.text, '{"revision":"13-87ec6580","confirmed":{"admin":false,"disable":false,"recordings":0,"removal":true}}');
    removed.answer(200, { revision: '14-0f0f', changed: true, id: 'support' });
    (await page.request('GET', '/admin/roles', true)).answer(200, { ...ROLE_LIST, revision: '14-0f0f', items: ROLE_LIST.items.filter((r) => r.id !== 'support') });
    await page.until('it is gone', () => !roleItem('support'));
  },

  async 'admin: removing a role that makes you an admin is warned of'(page) {
    await openRoles(page);
    roleButton('admins', 'Remove').click();
    const form = roleForm('admins');
    (await page.request('POST', '/admin/roles/admins/deletion/preview')).answer(200, previewOf({
      needs: ['REMOVAL'], lostAdmins: ['alice@example.com'], ownAdminLost: true, you: 'alice@example.com',
      removal: { role: 'admins', members: [], settings: [], losses: [] },
    }));
    await page.until('the warning', () => form.textContent.includes('You are taking away your own admin rights'));
    page.equal(form.querySelectorAll('input[data-confirm]').length, 1);
  },

  async 'admin: taking away your own admin rights also names the others who lose them'(page) {
    const form = await editRole(page, 'admins');
    tick(form.querySelector('input[data-flag=admin]'), false);
    (await page.request('POST', '/admin/roles/admins/preview')).answer(200, previewOf({
      lostAdmins: ['alice@example.com', 'Bob@Example.com'], ownAdminLost: true, you: 'alice@example.com',
    }));
    await page.until('the warning', () => form.textContent.includes('You are taking away your own admin rights'));
    page.equal(form.textContent.includes('Bob@Example.com will no longer be an admin either.'), true);
    page.equal(form.textContent.includes('alice@example.com will no longer'), false);
    // Without you among them, as before
    tick(form.querySelector('input[data-flag=manageTerminals]'));
    (await page.request('POST', '/admin/roles/admins/preview')).answer(200, previewOf({ lostAdmins: ['Bob@Example.com'] }));
    await page.until('the others', () => form.textContent.includes('Bob@Example.com will no longer be an admin.'));
    page.equal(form.textContent.includes('your own admin rights'), false);
  },

  async 'admin: a role entry edits at the revision it was shown at, and other forms stay open'(page) {
    const support = await editRole(page, 'support');
    const old = roleButton('support', 'Edit');
    type(support.querySelector('input[type=text]'), 'Helpdesk');
    await page.request('POST', '/admin/roles/support/preview');
    roleButton('staff', 'Edit').click();
    (await page.request('POST', '/admin/roles/staff/preview')).answer(200, previewOf({}, { changed: false }));
    const staff = roleForm('staff');
    type(staff.querySelector('input[type=text]'), 'Others');
    (await page.request('POST', '/admin/roles/staff/preview')).answer(200, previewOf({}));
    await page.until('staff can be saved', () => !saveButton(staff).disabled);
    saveButton(staff).click();
    (await page.request('PUT', '/admin/roles/staff')).answer(200, { revision: '14-0f0f', changed: true, id: 'staff' });
    const renamed = ROLE_LIST.items.map((r) => (r.id === 'staff' ? { ...r, description: 'Others' } : r));
    (await page.request('GET', '/admin/roles', true)).answer(200, { ...ROLE_LIST, revision: '14-0f0f', items: renamed });
    await page.until('the list again', () => roleItem('staff').textContent.includes('Others'));
    page.equal(roleForm('support'), support);
    page.equal(support.querySelector('input[type=text]').value, 'Helpdesk');
    [...support.querySelectorAll('button')].find((b) => b.textContent === 'Cancel').click();
    old.click();
    page.equal((await page.request('POST', '/admin/roles/support/preview')).text, '{"revision":"13-87ec6580"}');
    roleButton('support', 'Edit').click();
  },

  async 'admin: an editor open on People stays, with what was typed, while Roles is shown'(page) {
    const form = await editBob(page);
    type(form.querySelector('input[type=text]'), 'Robert');
    (await page.request('POST', '/admin/people/bob/preview')).answer(200, previewOf({}));
    await page.until('it can be saved', () => !saveButton(form).disabled);
    document.querySelector('nav.tabs [data-tab=roles]').click();
    (await page.request('GET', '/admin/roles', true)).answer(200, ROLE_LIST);
    await page.until('the roles', () => roleItem('staff'));
    page.equal(document.getElementById('people-page').hidden, true);
    document.querySelector('nav.tabs [data-tab=people]').click();
    (await page.request('GET', '/admin/people', true)).answer(200, PEOPLE);
    await page.until('the people', () => !document.getElementById('people-page').hidden);
    page.equal(editorOf('Bob'), form);
    page.equal(form.querySelector('input[type=text]').value, 'Robert');
    page.equal(saveButton(form).disabled, false);
  },

  async "admin: rules: the tree shows retired ones only when asked, and a tool's own, inherited and effective rules with their marks"(page) {
    await openRules(page);
    const shown = () => [...document.querySelectorAll('#rules-tree a')].map((a) => a.textContent).join(', ');
    page.equal(shown(), 'General, Ops, Check');
    page.equal(treeLink('Ops').nextElementSibling.textContent.includes('damaged'), true);
    page.equal(scopeText().includes('Pick a zone, system or tool'), true);
    tick(document.getElementById('show-retired'));
    page.equal(shown(), 'General, Ops, Check, Old, Old zone');
    const dave = { id: 'dave', certIdentity: 'dave@example.com', displayName: 'Dave', signsIn: false };
    await pickScope(page, 'Check', '/tools/check', rulesOf(CHECK, {
      all: ownRule('ALL', null, 'DENY', { ineffective: true }),
      roles: tierOf('REPLACE', [ownRule('ROLE', 'support', 'DENY', { problem: UNREADABLE }), ownRule('ROLE', 'staff', 'ALLOW')]),
      users: tierOf('MERGE', [
        ownRule('USER', 'dave', 'ALLOW', { person: dave }),
        ownRule('USER', 'gone-id', 'DENY', { problem: "it's for a role or person that isn't there, so it's for nobody" }),
      ]),
      damaged: true,
    }, {
      inherited: [reaching('ROLE', 'support', 'ALLOW', GENERAL), reaching('ALL', null, 'ALLOW', GENERAL, { problem: UNREADABLE })],
      effective: [reaching('ALL', null, 'DENY', CHECK), reaching('ROLE', 'staff', 'ALLOW', CHECK)],
      damagedAbove: [OPS],
    }));
    page.equal(treeLink('Check').getAttribute('aria-current'), 'true');
    const text = scopeText();
    page.equal(document.querySelector('#rule-scope h2').textContent, 'Tool Check');
    page.equal(text.includes('For all: Deny'), true);
    page.equal(document.querySelector('.own-all').textContent.includes('No effect today'), true);
    page.equal(text.includes("Roles: replaces what's inherited"), true);
    page.equal(text.includes(`support: DenyDamaged: ${UNREADABLE}.`), true);
    page.equal(text.includes("Users: merged with what's inherited"), true);
    // A disabled person's rule is said to be for them, not to have no effect
    const daves = [...document.querySelectorAll('#rule-scope li')].find((li) => li.textContent.startsWith('Dave (dave@example.com): Allow'));
    page.equal(daves.textContent.includes("For someone disabled, who can't sign in"), true);
    page.equal(daves.textContent.includes('No effect'), false);
    page.equal(text.includes("someone who isn't there (gone-id): DenyDamaged: it's for a role or person that isn't there"), true);
    page.equal(text.includes('Damaged rules further out, of system Ops, shape what it inherits.'), true);
    // What it inherits apart from what reaches it
    const [, inherited, effective] = [...document.querySelectorAll('#rule-scope ul.settings')].slice(-3);
    page.equal(inherited.textContent, `support: Allow, from zone GeneralAll: Allow, from zone GeneralDamaged there: ${UNREADABLE}.`);
    page.equal(effective.textContent, 'All: Deny, from tool Checkstaff: Allow, from tool Check');
    page.equal(text.includes("It can't be launched now"), true);
  },

  async 'admin: rules: an empty replacement says that the other tiers can still allow'(page) {
    await openRules(page);
    await pickScope(page, 'Check', '/tools/check', rulesOf(CHECK, { users: tierOf('REPLACE') }));
    page.equal(
      scopeText().includes("An empty replacement: no user rule reaches it, so nothing is allowed through users here. The roles' rules and the rule for all still can allow."),
      true,
    );
  },

  async 'admin: rules: a tool lists each person with their verdict as People groups them, and a zone its tools'(page) {
    await openRules(page);
    const at = { zone: { id: 'general', name: 'General' }, system: { id: 'ops', name: 'Ops' } };
    const carol = { id: 'carol', certIdentity: 'carol@example.com', displayName: 'Carol', signsIn: true };
    await pickScope(page, 'Check', '/tools/check', rulesOf(CHECK, {}, {
      signingIn: 3,
      people: [
        { person: rulePerson(ALICE), launch: { tool: CHECK, ...at, allowed: true, decidedBy: 'ROLE', problems: [],
          sources: [{ tier: 'ROLE', role: 'staff', decision: 'ALLOW', scope: CHECK, inherited: false }], overridden: [] } },
        { person: rulePerson(BOB), launch: { tool: CHECK, ...at, allowed: false, decidedBy: 'ROLE', denial: 'EXPLICIT', problems: [],
          sources: [{ tier: 'ROLE', role: 'support', decision: 'DENY', scope: CHECK, inherited: false }], overridden: [] } },
        { person: carol, launch: { tool: CHECK, ...at, allowed: false, denial: 'DEFAULT', problems: [], sources: [], overridden: [] } },
      ],
    }));
    const names = (list) => [...list.children].map((li) => li.querySelector('strong').textContent).join(', ');
    page.equal(document.querySelector('#rule-scope h3:nth-of-type(4)').textContent, 'Who may launch it (1 of 3 who may sign in)');
    page.equal(names(document.querySelector('#rule-scope ul.may')), 'Alice');
    page.equal(document.querySelector('#rule-scope ul.may').textContent.includes('staff allows launching it on the tool itself.'), true);
    const denied = document.querySelector('#rule-scope ul.denied');
    page.equal(names(denied), 'Bob');
    page.equal(denied.textContent.includes('Denied by a rule on the tool itself.'), true);
    const folded = document.querySelector('#rule-scope details.not-for-them');
    page.equal(folded.open, false);
    page.equal(folded.querySelector('summary').textContent, 'Not for them (1)');
    page.equal(folded.textContent.includes('No rule allows it: denied by default.'), true);

    await pickScope(page, 'General', '/zones/general', rulesOf(GENERAL, { roles: tierOf('MERGE', [ownRule('ROLE', 'staff', 'ALLOW')]) }, {
      signingIn: 3,
      effective: [reaching('ROLE', 'staff', 'ALLOW', GENERAL)],
      tools: [{ tool: CHECK, usable: true, allowed: 1 }, { tool: PURGE, usable: false, allowed: 0 }],
    }));
    page.equal(scopeText().includes('Nothing: a zone is as far out as rules go.'), true);
    const below = document.querySelector('#rule-scope ul.tools-below');
    page.equal(below.children[0].textContent, 'Check  1 of 3 may launch it');
    page.equal(below.querySelector('a').getAttribute('href'), '#rules/tools/check');
    page.equal(below.children[1].textContent.includes("Can't be used as it's stored"), true);
  },

  async 'admin: rules: removing a merged rule shows what it inherits, and the three removals are told apart'(page) {
    const bob = rulePerson(BOB);
    const form = await editRules(page, 'Check', '/tools/check', rulesOf(CHECK, {
      roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'DENY')]),
      users: tierOf('REPLACE', [ownRule('USER', 'bob', 'ALLOW', { person: bob })]),
    }, { inherited: [reaching('ROLE', 'support', 'ALLOW', GENERAL)] }));
    const at = '"revision":"13-87ec6580"';
    // Removing a rule in a merged tier: what it inherits then is said
    buttonIn(rowOf(form, 'roles', 'support'), 'Remove').click();
    page.equal(notesOf(form, 'roles').join(' '), "Without its rule here, support gets what's inherited: Allow, from zone General.");
    page.equal(await previewed(page, '/tools/check'), `{${at},"roles":{"mode":"MERGE","rules":[]},"users":{"mode":"REPLACE","rules":[{"target":"bob","decision":"ALLOW"}]}}`);
    // Replace back to Merge keeps its own rules
    choose(tierSet(form, 'users').querySelector('select'), 'MERGE');
    page.equal(notesOf(form, 'users').join(' '), 'Merged again: its own rules stay, on top of what it inherits.');
    page.equal(await previewed(page, '/tools/check'), `{${at},"roles":{"mode":"MERGE","rules":[]},"users":{"mode":"MERGE","rules":[{"target":"bob","decision":"ALLOW"}]}}`);
    // Deleting the last rule of a replacement leaves an empty one, which is said
    choose(tierSet(form, 'users').querySelector('select'), 'REPLACE');
    buttonIn(rowOf(form, 'users', 'Bob'), 'Remove').click();
    page.equal(
      notesOf(form, 'users').join(' '),
      "An empty replacement: no user rule reaches it, so nothing is allowed through users here. The roles' rules and the rule for all still can allow.",
    );
    page.equal(await previewed(page, '/tools/check'), `{${at},"roles":{"mode":"MERGE","rules":[]},"users":{"mode":"REPLACE","rules":[]}}`);
    // Inherit this tier drops its rules and its mode
    buttonIn(tierSet(form, 'users'), 'Inherit this tier').click();
    // And what that lets through for Bob, whose own rule goes
    page.equal(
      notesOf(form, 'users').join(' '),
      'It inherits users: its own user rules and its mode go. Without its rule here, Bob (Bob@Example.com) has no user rule here, as none is inherited.',
    );
    page.equal(buttonIn(tierSet(form, 'users'), 'Inherit this tier').hidden, true);
    page.equal(await previewed(page, '/tools/check'), `{${at},"roles":{"mode":"MERGE","rules":[]},"users":{"mode":"MERGE","rules":[]}}`);
  },

  async "admin: rules: replacing, keeping what's inherited, copies the effective tier with its own entries first"(page) {
    const form = await editRules(page, 'Check', '/tools/check', rulesOf(CHECK, {
      roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'DENY'), ownRule('ROLE', 'staff', 'ALLOW')]),
    }, {
      inherited: [
        reaching('ROLE', 'support', 'ALLOW', GENERAL), reaching('ROLE', 'staff', 'ALLOW', GENERAL),
        reaching('ROLE', 'admins', 'DENY', OPS), reaching('ROLE', 'ghost', 'ALLOW', GENERAL),
        reaching('USER', 'alice', 'DENY', GENERAL, { person: rulePerson(ALICE) }),
      ],
    }));
    buttonIn(tierSet(form, 'roles'), "Replace, keeping what's inherited").click();
    page.equal(buttonIn(tierSet(form, 'roles'), "Replace, keeping what's inherited").hidden, true);
    page.equal(tierSet(form, 'roles').querySelector('select').value, 'REPLACE');
    const notes = notesOf(form, 'roles').join(' ');
    page.equal(notes.includes('Later changes further out no longer reach it for roles.'), true);
    page.equal(notes.includes("Left out, as they're not there: ghost."), true);
    // Its own Deny of support stays, over the inherited Allow; only roles are copied
    page.equal(
      await previewed(page, '/tools/check'),
      '{"revision":"13-87ec6580","roles":{"mode":"REPLACE","rules":[{"target":"support","decision":"DENY"},{"target":"staff","decision":"ALLOW"},'
        + '{"target":"admins","decision":"DENY"}]},"users":{"mode":"MERGE","rules":[]}}',
    );
  },

  async 'admin: rules: the preview shows gains and losses, confirms recordings and each damaged rule, and says what an Allow for all does'(page) {
    const form = await editRules(page, 'Check', '/tools/check', rulesOf(CHECK, {
      all: ownRule('ALL', null, 'DENY', { problem: UNREADABLE }),
      users: tierOf('MERGE', [ownRule('USER', 'gone-id', 'DENY', { problem: "it's for a role or person that isn't there, so it's for nobody" })]),
      damaged: true,
    }));
    page.equal(form.textContent.includes(`For all, damaged: ${UNREADABLE}.`), true);
    page.equal(rowOf(form, 'users', "someone who isn't there").textContent.includes('not there: remove it to save'), true);
    buttonIn(rowOf(form, 'users', "someone who isn't there"), 'Remove').click();
    choose(form.querySelector('label select'), 'ALLOW');
    const at = { zone: { id: 'general', name: 'General' }, system: { id: 'ops', name: 'Ops' } };
    const carol = { id: 'carol', certIdentity: 'carol@example.com', displayName: 'Carol', signsIn: true };
    const dan = { id: 'dan', certIdentity: 'dan@example.com', displayName: 'Dan', signsIn: true };
    const sent = await previewed(page, '/tools/check', previewOf({
      needs: ['DAMAGED', 'RECORDINGS'], exposure: 3, exposedPeople: ['alice@example.com'],
      launches: [
        { certIdentity: 'Bob@Example.com', changes: [{ tool: CHECK, ...at, allowed: true, because: 'RULES', sources: [{ tier: 'ALL', decision: 'ALLOW', scope: CHECK, inherited: false }] }] },
        { certIdentity: 'dan@example.com', changes: [{ tool: PURGE, zone: at.zone, allowed: false, because: 'RULES', sources: [] }] },
      ],
      rules: {
        damaged: [
          { tier: 'ALL', mode: false, problem: UNREADABLE, becomes: 'ALLOW' },
          { tier: 'USER', target: 'gone-id', mode: false, problem: "it's for a role or person that isn't there, so it's for nobody" },
        ],
        allAllow: [{ tool: CHECK, newly: [rulePerson(BOB)], already: [rulePerson(ALICE)], denied: [{ person: carol, tier: 'ROLE', roles: ['viewers'] }, { person: dan, tier: 'USER', roles: [] }] }],
      },
    }));
    page.equal(sent, '{"revision":"13-87ec6580","all":"ALLOW","roles":{"mode":"MERGE","rules":[]},"users":{"mode":"MERGE","rules":[]}}');
    await page.until('what it does', () => boxFor(form, 'damaged'));
    const text = form.textContent;
    page.equal(
      boxFor(form, 'damaged').parentElement.textContent,
      `Saving writes its whole block, so it replaces or removes each of its damaged rules: the rule for all (${UNREADABLE}) becomes allow; `
        + "users someone who isn't there (gone-id) (it's for a role or person that isn't there, so it's for nobody) is removed.",
    );
    page.equal(text.includes("3 of others' recordings become visible, to alice@example.com"), true);
    page.equal(text.includes('Bob@Example.com: May launch Check (General / Ops) now: The rule for all allows launching it on the tool itself.'), true);
    page.equal(text.includes('dan@example.com: Can no longer launch Purge (General): no rule allows it.'), true);
    page.equal(
      form.querySelector('.all-allow').textContent,
      'On Check, the Allow for all lets Bob launch it. Alice could already. Still kept out: Carol, by a Deny of viewers; Dan, by their own Deny.',
    );
    // Both confirmed, or it can't be saved
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'damaged'));
    page.equal(saveButton(form).disabled, true);
    tick(boxFor(form, 'recordings'));
    page.equal(saveButton(form).disabled, false);
    saveButton(form).click();
    const put = await page.request('PUT', '/admin/rules/tools/check', true);
    page.equal(put.body.confirmed.damaged, true);
    page.equal(put.body.confirmed.recordings, 3);
    page.equal(put.body.all, 'ALLOW');
    put.answer(200, { revision: '14-aaaa', changed: true, id: 'tool:check' });
    // Saved: the editor closes, and the tree and the rules are read again
    (await page.request('GET', '/admin/rules', true)).answer(200, RULE_TREE);
    (await page.request('GET', '/admin/rules/tools/check', true)).answer(200, rulesOf(CHECK, { all: ownRule('ALL', null, 'ALLOW') }, { revision: '14-aaaa' }));
    await page.until('the rules as saved', () => scopeText().includes('Revision 14-aaaa'));
    page.equal(document.querySelector('#rule-scope form.editor'), null);
  },

  async 'admin: rules: after another change, the draft stays, what changed is said, and it needs a new preview'(page) {
    const form = await editRules(page, 'Check', '/tools/check', rulesOf(CHECK, { roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'ALLOW')]) }));
    choose(rowOf(form, 'roles', 'support').querySelector('select'), 'DENY');
    await previewed(page, '/tools/check');
    await page.until('it can be saved', () => !saveButton(form).disabled);
    saveButton(form).click();
    (await page.request('PUT', '/admin/rules/tools/check', true)).answer(409, conflict('revision_conflict', { currentRevision: '14-aaaa' }));
    page.equal(scopeText().includes('Revision 13-87ec6580'), true);
    // What's there now is read again: the scope, the choices, and the tree
    const at = { zone: { id: 'general', name: 'General' }, system: { id: 'ops', name: 'Ops' } };
    (await page.request('GET', '/admin/rules/tools/check', true)).answer(200, rulesOf(CHECK, {
      roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'ALLOW'), ownRule('ROLE', 'staff', 'DENY')]),
    }, {
      revision: '14-aaaa',
      inherited: [reaching('USER', 'alice', 'ALLOW', GENERAL, { person: rulePerson(ALICE) })],
      people: [{ person: rulePerson(ALICE), launch: { tool: CHECK, ...at, allowed: true, decidedBy: 'USER', problems: [],
        sources: [{ tier: 'USER', decision: 'ALLOW', scope: GENERAL, inherited: true }], overridden: [] } }],
    }));
    (await page.request('GET', '/admin/people', true)).answer(200, PEOPLE);
    (await page.request('GET', '/admin/rules', true)).answer(200, {
      ...RULE_TREE, revision: '14-aaaa',
      zones: [node(GENERAL, { ownRules: true }, node(OPS, {}, node(CHECK, { ownRules: true, damaged: true }))), node(OLD_ZONE)],
    });
    const notice = form.querySelector('p.error[role=alert]');
    await page.until('what changed', () => notice.textContent.includes('Someone else changed'));
    page.equal(
      notice.textContent,
      'Someone else changed the rules of tool Check meanwhile: roles staff none → deny. Your draft is kept below: review the new preview, and save again.',
    );
    page.equal(notice.hidden, false);
    page.equal(rowOf(form, 'roles', 'support').querySelector('select').value, 'DENY');
    page.equal(saveButton(form).disabled, true);
    // Around the draft, the view is of what's there now: its own rules, what it inherits, who may launch it, its
    // revision and the tree. The form is the same one, in the new view, and Edit stays off
    page.equal(document.querySelector('#rule-scope form.editor'), form);
    page.equal(rulesEdit().disabled, true);
    page.equal(scopeText().includes('Revision 14-aaaa'), true);
    page.equal(scopeText().includes('Revision 13-87ec6580'), false);
    page.equal(document.querySelector('#rule-scope .scope-rules').textContent.includes('staff: Deny'), true);
    page.equal(scopeText().includes(`Alice (${ALICE.certIdentity}): Allow, from zone General`), true);
    page.equal([...document.querySelector('#rule-scope ul.may').children].map((li) => li.querySelector('strong').textContent).join(), 'Alice');
    page.equal(treeLink('Check').nextSibling.textContent.includes('damaged'), true);
    // Not saved again by itself: previewed against what's there now, then saved only when asked
    const again = await page.request('POST', '/admin/rules/tools/check/preview');
    page.equal(again.text, '{"revision":"14-aaaa","roles":{"mode":"MERGE","rules":[{"target":"support","decision":"DENY"}]},"users":{"mode":"MERGE","rules":[]}}');
    page.equal(page.waiting('PUT', '/admin/rules/'), false);
    again.answer(200, previewOf({}, { revision: '14-aaaa' }));
    await page.until('it can be saved again', () => !saveButton(form).disabled);
    page.equal(notice.hidden, false);
    page.equal(page.waiting('PUT', '/admin/rules/'), false);
  },

  async 'admin: rules: a draft stays while another scope is shown, and cancelled there after, Edit works again'(page) {
    const check = rulesOf(CHECK, { roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'ALLOW')]) });
    const form = await editRules(page, 'Check', '/tools/check', check);
    choose(rowOf(form, 'roles', 'support').querySelector('select'), 'DENY');
    await previewed(page, '/tools/check');
    await page.until('it can be saved', () => !saveButton(form).disabled);
    await pickScope(page, 'Ops', '/zones/general/systems/ops', rulesOf(OPS));
    page.equal(document.querySelector('#rule-scope form.editor'), null);
    page.equal(rulesEdit().disabled, false);
    // Back: the same draft, as it was typed, and no second editor
    await pickScope(page, 'Check', '/tools/check', check);
    page.equal(document.querySelector('#rule-scope form.editor'), form);
    page.equal(document.querySelectorAll('#rule-scope form.editor').length, 1);
    page.equal(rowOf(form, 'roles', 'support').querySelector('select').value, 'DENY');
    page.equal(rulesEdit().disabled, true);
    buttonIn(form, 'Cancel').click();
    await page.until('the editor gone', () => !document.querySelector('#rule-scope form.editor'));
    page.equal(rulesEdit().disabled, false);
    page.equal(scopeText().includes('support: Allow'), true);
    // The Edit button shown opens an editor, of what's stored
    rulesEdit().click();
    (await page.request('GET', '/admin/people', true)).answer(200, PEOPLE);
    const again = await page.until('a new editor', () => document.querySelector('#rule-scope form.editor'));
    page.equal(again === form, false);
    page.equal(rowOf(again, 'roles', 'support').querySelector('select').value, 'ALLOW');
    (await page.request('POST', '/admin/rules/tools/check/preview')).answer(200, previewOf({}, { changed: false }));
  },

  async 'admin: rules: a scope that can not be read leaves nothing of the one before, and its draft comes back with it'(page) {
    const check = rulesOf(CHECK, { roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'ALLOW')]) });
    const form = await editRules(page, 'Check', '/tools/check', check);
    choose(rowOf(form, 'roles', 'support').querySelector('select'), 'DENY');
    await previewed(page, '/tools/check');
    treeLink('Ops').click();
    (await page.request('GET', '/admin/rules/zones/general/systems/ops', true)).answer(500, { title: 'Internal Server Error', status: 500, detail: 'Broken' });
    await page.until('the error', () => !document.getElementById('error').hidden);
    page.equal(window.location.hash, '#rules/zones/general/systems/ops');
    page.equal(document.querySelector('#rule-scope .scope-rules'), null);
    page.equal(document.querySelector('#rule-scope form.editor'), null);
    page.equal(scopeText(), "These rules couldn't be read. Pick a zone, system or tool again.");
    page.equal(document.querySelectorAll('#rules-tree a[aria-current=true]').length, 0);
    // The draft was kept, and comes back with its scope
    await pickScope(page, 'Check', '/tools/check', check);
    page.equal(document.getElementById('error').hidden, true);
    page.equal(document.querySelector('#rule-scope form.editor'), form);
    page.equal(rowOf(form, 'roles', 'support').querySelector('select').value, 'DENY');
    page.equal(treeLink('Check').getAttribute('aria-current'), 'true');
  },

  async 'admin: rules: read-only, and a retired scope, show no way to change them'(page) {
    await openRules(page, { ...RULE_TREE, readOnly: true });
    page.equal(document.getElementById('rules-read-only').hidden, false);
    page.equal(document.getElementById('rules-editable').hidden, true);
    await pickScope(page, 'Check', '/tools/check', rulesOf(CHECK, { roles: tierOf('MERGE', [ownRule('ROLE', 'staff', 'ALLOW')]) }, { readOnly: true, editable: false }));
    page.equal(rulesEdit().hidden, true);
    page.equal(scopeText().includes('Read-only: its rules change only by import.'), true);
    tick(document.getElementById('show-retired'));
    await pickScope(page, 'Old', '/tools/old', rulesOf(OLD, { roles: tierOf('MERGE', [ownRule('ROLE', 'support', 'DENY')]) }, { editable: false }));
    page.equal(rulesEdit().hidden, true);
    page.equal(scopeText().includes('Retired, or in something retired: its rules are kept as the import left them'), true);
    page.equal(scopeText().includes('support: Deny'), true);
  },

  async "admin: rules: a tool on someone's Access links to its rules"(page) {
    await openAdmin(page);
    accessButton('Bob').click();
    (await page.request('GET', '/admin/people/bob')).answer(200, accessOf(BOB, {
      launches: [{ tool: CHECK, zone: { id: 'general', name: 'General' }, allowed: true, decidedBy: 'ROLE', problems: [],
        sources: [{ tier: 'ROLE', role: 'support', decision: 'ALLOW', scope: GENERAL, inherited: true }], overridden: [] }],
    }));
    const link = await page.until('the link', () => personItem('Bob').querySelector('a.rules-link'));
    page.equal(link.getAttribute('href'), '#rules/tools/check');
    link.click();
    (await page.request('GET', '/admin/rules', true)).answer(200, RULE_TREE);
    (await page.request('GET', '/admin/rules/tools/check', true)).answer(200, rulesOf(CHECK));
    await page.until('its rules', () => document.querySelector('#rule-scope h2')?.textContent === 'Tool Check');
    page.equal(document.getElementById('people-page').hidden, true);
    page.equal(document.getElementById('rules-page').hidden, false);
    page.equal(document.querySelector('nav.tabs [data-tab=rules]').getAttribute('aria-selected'), 'true');
    // Leaving Rules leaves the address without it
    document.querySelector('nav.tabs [data-tab=people]').click();
    page.equal(window.location.hash, '');
  },

  async "admin: rules: a role's editor links to Rules"(page) {
    const form = await editRole(page, 'staff');
    page.equal(form.querySelector('a[href="#rules"]').textContent, 'Rules');
  },

  async 'admin: rules: a 403 clears the page'(page) {
    await openRules(page);
    treeLink('Check').click();
    (await page.request('GET', '/admin/rules/tools/check', true)).answer(403, { title: 'Forbidden', status: 403, detail: 'Only admins' });
    await page.until('the error', () => !document.getElementById('error').hidden);
    page.equal(document.getElementById('rules-page').hidden, true);
    page.equal(document.querySelectorAll('#rules-tree li').length, 0);
  },

  async 'player: can be saved, and then plays files by itself'(page) {
    const files = saved();
    const button = await page.until('the button', () =>
      [...document.querySelectorAll('button')].find((b) => b.textContent === 'Save player'));
    button.click();
    const file = await page.until('the file', () => files[0]);
    page.equal(file.name, 'terminalia-player.html');
    const frame = document.createElement('iframe');
    frame.src = file.url;
    document.body.append(frame);
    const shown = (id) => frame.contentDocument.getElementById(id);
    await page.until('the player', () => shown('status')?.textContent === 'Open a .cast file to play it');
    page.equal(shown('error').hidden, true);
    await open(page, asciicast(RECORDED), 'mine.cast', frame.contentDocument);
    page.equal(shown('title').textContent, 'mine.cast');
    page.equal(shown('status').textContent, '00:40 / 00:40');
    rewind(frame.contentDocument);
    shown('forward').click();
    page.equal(shown('status').textContent, '00:01 / 00:40');
  },
};
