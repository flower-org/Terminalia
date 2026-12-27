import { call, element, Exact, formatTime, get } from '/api.js';
import { downloadMenu } from '/download.js';
import { formatDuration, recordingProblem } from '/format.js';

const byId = (id) => document.getElementById(id);
let me;
// Answers can arrive in another order than they were asked for
let asked = 0;
let shown = 0;
let refreshFailed = false;
/** Terminals the user has ended here: an answer from before that mustn't undo it. */
const ended = new Set();
let runningTerminals = [];
let watching = false;
let watchTimer = null;
/** Recordings to show once no menu is open. */
let waiting = null;

function showError(error) {
  byId('error').textContent = error ? error.message : '';
  byId('error').hidden = !error;
}

const isNumeric = ({ type }) => type === 'INTEGER' || type === 'NUMBER';

function choice(texts, chosen) {
  const select = element('select', {}, ...texts.map((v) => element('option', { value: v, textContent: v })));
  if (texts.includes(String(chosen))) select.value = String(chosen);
  return select;
}

/**
 * `option` is what the parameter is on the command line, if the user may know. Its inputs go into `inputs`, by the
 * parameter's name: as names of the form's inputs, some would replace what the form itself has, such as `elements`.
 */
function field(parameter, option, inputs) {
  const { name, type, allowedValues, defaultValue, optional } = parameter;
  const check = type === 'BOOLEAN' && !optional;
  let input;
  let mustChoose = false;
  if (parameter.sensitive) {
    // Whatever else it is: its value is never shown
    input = element('input', { type: 'password', autocomplete: 'off' });
    input.minLength = parameter.minLength ?? 0;
    if (parameter.maxLength) input.maxLength = parameter.maxLength;
  } else if (check) {
    input = element('input', { type: 'checkbox', checked: defaultValue === true });
    if (allowedValues?.length === 1) {
      input.checked = allowedValues[0] === 'true';
      input.disabled = true;
    }
  } else if (type === 'BOOLEAN') {
    // A second checkbox beside the one that includes it would be confusing
    input = choice(allowedValues ?? ['true', 'false'], defaultValue);
  } else if (allowedValues) {
    input = choice(allowedValues, defaultValue);
    // If the user may not use the default, they have to choose
    mustChoose = !parameter.required && !optional && !allowedValues.includes(String(defaultValue));
    if (mustChoose) {
      input.prepend(element('option', { value: '', textContent: '' }));
      input.value = '';
    }
  } else if (isNumeric(parameter)) {
    input = element('input', {
      type: 'number', step: type === 'INTEGER' ? 1 : 'any', min: parameter.minimum ?? '', max: parameter.maximum ?? '',
    });
    input.value = defaultValue ?? '';
  } else {
    input = element('input', { type: 'text', autocomplete: 'off', spellcheck: false });
    if (parameter.maxLength) input.maxLength = parameter.maxLength;
    input.value = defaultValue ?? '';
  }
  input.dataset.parameter = name;
  // A text may be empty, unless it's required. That isn't the same as its default, or as leaving it out
  input.required = !check && (parameter.required || mustChoose || isNumeric(parameter) || parameter.sensitive);
  const text = parameter.label ?? option ?? name;
  const caption = element('span', {}, text);
  // A list to choose from, which only its arrow can be seen of, and the input over it
  const list = parameter.suggestions?.length && !allowedValues && !parameter.sensitive ? choice(parameter.suggestions) : null;
  const showChosen = () => list && (list.value = input.value);
  list?.setAttribute('aria-label', `Suggestions for ${text}`);
  list?.addEventListener('input', () => (input.value = list.value));
  input.addEventListener('input', showChosen);
  showChosen();
  const control = list ? element('div', { className: 'combo' }, input, list) : input;
  const hint = parameter.description && element('small', { className: 'soft', textContent: parameter.description });
  const problem = element('small', { className: 'error' });
  problem.dataset.field = `params.${name}`;
  inputs.set(name, { input });
  if (optional) {
    const include = element('input', { type: 'checkbox', checked: parameter.included === true });
    inputs.set(name, { input, include });
    include.setAttribute('aria-label', `Include ${text}`);
    input.setAttribute('aria-label', text);
    const start = input.value;
    const show = () => {
      input.disabled = !include.checked;
      if (list) list.disabled = input.disabled;
      // A select without that value is blank
      input.value = include.checked ? start : '';
      showChosen();
      problem.textContent = '';
    };
    show();
    include.addEventListener('input', show);
    return element('div', { className: 'optional' }, element('label', { className: 'check' }, include, caption), control, hint, problem);
  }
  return check
    ? element('div', {}, element('label', { className: 'check' }, input, caption), hint, problem)
    : element('label', {}, caption, control, hint, problem);
}

function values(inputs, parameters) {
  // Without a prototype, where some names would be found already
  const params = Object.create(null);
  for (const parameter of parameters) {
    const { name, type, optional } = parameter;
    const { input, include } = inputs.get(name);
    if (include && !include.checked) params[name] = null;
    else if (type === 'BOOLEAN') params[name] = optional ? input.value === 'true' : input.checked;
    else if (!isNumeric(parameter) || input.value === '') params[name] = input.value;
    // Never as a Number, which would round it
    else params[name] = new Exact(input.value);
  }
  return params;
}

/** As it would be typed in a shell, so that it's clear where each argument ends. A mask isn't a wildcard. */
const quoted = (argument, masked = false) =>
  /^[\w@%+=:,./-]+$/.test(masked ? argument.replaceAll('****', 'x') : argument) ? argument : `'${argument.replaceAll("'", "'\\''")}'`;

/** The command as the gateway would run it: only it knows how to build one. */
function preview(tool, form, inputs) {
  const command = element('code', {});
  const note = element('small', { className: 'soft', textContent: 'Some arguments aren\'t shown.', hidden: true });
  const details = element('details', { className: 'fold preview' }, element('summary', { textContent: 'Command preview' }), command, note);
  let number = 0;
  let timer = null;
  const show = (text, partial = false) => {
    command.textContent = text;
    note.hidden = !partial;
    updating(false);
  };
  // What's shown until the answer comes isn't what would run
  const updating = (is) => command.setAttribute('aria-busy', is);
  const ask = async () => {
    const mine = ++number;
    updating(true);
    if (!form.checkValidity()) {
      show('Fill in the form to see the command.');
      return;
    }
    const params = values(inputs, tool.parameters);
    // The gateway only needs to know that they're there
    for (const { name, sensitive } of tool.parameters) if (sensitive && params[name] != null) params[name] = '****';
    try {
      const answer = await (await call('POST', `/tools/${tool.id}/preview`, { params })).json();
      if (mine === number) show(answer.command.map(({ text, masked }) => quoted(text, masked)).join(' '), answer.partial);
    } catch (error) {
      if (mine !== number) return;
      const label = (field) => tool.parameters.find(({ name }) => field === `params.${name}`)?.label ?? field.replace('params.', '');
      show(error.fields?.length ? error.fields.map((f) => `${label(f.field)}: ${f.message}`).join('\n') : error.message);
    }
  };
  details.addEventListener('toggle', () => details.open && ask());
  form.addEventListener('input', () => {
    // What's on its way is about other values
    number++;
    updating(true);
    clearTimeout(timer);
    if (details.open) timer = setTimeout(ask, 300);
  });
  return details;
}

/** What the user can't change. One with a value, or a secret, looks like the other inputs. */
function constant({ text, executable, masked }) {
  const kind = element('small', { className: executable ? 'soft' : 'kind', textContent: executable ? 'command' : 'const' });
  const named = text.match(/^(-[^=]*)=(.*)$/s);
  if (executable || !(named || masked)) {
    return element('div', { className: executable ? 'const command' : 'const' }, element('code', { textContent: quoted(text) }), kind);
  }
  const [, option, value] = named ?? [null, 'Secret', text];
  const caption = element('span', { className: 'const' }, element('span', { textContent: option }), kind);
  return element('label', {}, caption, element('input', { type: 'text', readOnly: true, value }));
}

/** In the order of the command, if the user may see it. */
function fields(tool, inputs) {
  const inCommand = (tool.command ?? []).map((part) => {
    const found = tool.parameters.find(({ name }) => name === part.parameter);
    return found ? field(found, part.text, inputs) : constant(part);
  });
  const shown = new Set((tool.command ?? []).map(({ parameter }) => parameter));
  return [...inCommand, ...tool.parameters.filter(({ name }) => !shown.has(name)).map((p) => field(p, undefined, inputs))];
}

async function launch(tool, form, inputs, button) {
  // Opened before the request: browsers block tabs opened later as pop-ups
  const tab = window.open('about:blank', '_blank');
  button.disabled = true;
  form.querySelectorAll('[data-field]').forEach((e) => (e.textContent = ''));
  showError(null);
  // One that takes long is in the list, where it can be ended
  const slow = setInterval(refresh, 2000);
  try {
    const response = await call('POST', '/terminals', {
      toolId: tool.id,
      params: values(inputs, tool.parameters),
      size: { cols: 80, rows: 24 },
    });
    const url = `/terminals/${(await response.json()).id}`;
    if (tab) tab.location.replace(url);
    else window.location.assign(url);
    await refresh();
  } catch (error) {
    tab?.close();
    refresh();
    const elsewhere = (error.fields ?? []).filter(({ field: name, message }) => {
      const target = [...form.querySelectorAll('[data-field]')].find((e) => e.dataset.field === name);
      if (target) {
        target.textContent = message;
        target.closest('details').open = true;
      }
      return !target;
    });
    // The user may have gone to another zone meanwhile
    if (!form.closest('li').checkVisibility()) showError(new Error(`${pathOf({ ...tool, toolName: tool.name })}: ${error.message}`));
    else if (!error.fields?.length || elsewhere.length) showError(error);
    // The gateway doesn't say which value it was, or whether it was their combination
    if (error.status === 403) form.querySelector('.args')?.setAttribute('open', '');
  } finally {
    clearInterval(slow);
    button.disabled = false;
  }
}

/** What's chosen, in short: the tip of the iceberg while the form is folded. */
function glimpse(tool, inputs) {
  const params = values(inputs, tool.parameters);
  return tool.parameters
    .filter(({ name, type, optional }) => params[name] != null && (type !== 'BOOLEAN' || optional || params[name]))
    .map(({ name, label, type, optional, sensitive }) => {
      const text = label ?? tool.command?.find(({ parameter }) => parameter === name)?.text ?? name;
      if (type === 'BOOLEAN' && !optional) return text;
      return `${text}: ${params[name] === '' ? 'empty' : sensitive ? '****' : params[name]}`;
    })
    .join(', ');
}

function toolItem(tool) {
  const button = element('button', { type: 'submit', className: 'main', textContent: 'Start' });
  button.setAttribute('aria-label', `Start ${tool.name}`);
  const form = element('form');
  const inputs = new Map();
  const content = fields(tool, inputs);
  if (tool.command) content.push(preview(tool, form, inputs));
  if (content.length) {
    const tip = element('span', { className: 'tip' });
    const summary = element('summary', { title: 'Show all arguments' }, element('strong', { textContent: 'args' }), tip);
    const fold = element('details', { className: 'fold args' }, summary, element('div', { className: 'fields' }, ...content));
    form.append(fold);
    const showTip = () => (tip.textContent = glimpse(tool, inputs));
    form.addEventListener('input', showTip);
    showTip();
    // The browser can't point to a problem in there while it's closed. This event doesn't bubble
    form.addEventListener('invalid', () => (fold.open = true), true);
  }
  form.id = `form-${tool.id}`;
  button.setAttribute('form', form.id);
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    launch(tool, form, inputs, button);
  });
  const about = [tool.description, tool.recorded ? 'This tool is recorded.' : null].filter(Boolean).join(' ');
  return element(
    'li',
    {},
    element(
      'div',
      { className: 'row' },
      element('div', {}, element('strong', { textContent: tool.name }), element('p', { className: 'soft', textContent: about })),
      element('div', { className: 'actions' }, button),
    ),
    form,
  );
}

const toolList = (tools) => element('ul', { className: 'list' }, ...tools.map(toolItem));

/** The tools by zone or system, in alphabetical order. In a group, they keep theirs. */
function grouped(tools, by) {
  const groups = new Map();
  for (const tool of tools) {
    const { id, name } = tool[by];
    if (!groups.has(id)) groups.set(id, [name, []]);
    groups.get(id)[1].push(tool);
  }
  return [...groups.values()].sort(([a], [b]) => a.localeCompare(b));
}

function systemItem([name, tools], only) {
  const count = `${tools.length} ${tools.length === 1 ? 'command' : 'commands'}`;
  const summary = element('summary', {}, element('h3', { textContent: name }), element('small', { className: 'soft', textContent: count }));
  // If it's the only one, there's nothing to choose
  return element('details', { className: 'fold system', open: only }, summary, toolList(tools));
}

/** A tab for each zone, with its systems and then its own tools, like folders and files. Those not selected are only hidden, so all that's entered in them stays. */
function zoneTabs(tools) {
  const zones = grouped(tools, 'zone');
  const panels = zones.map(([, inZone], i) => {
    const direct = inZone.filter(({ system }) => !system);
    const systems = grouped(inZone.filter(({ system }) => system), 'system');
    const only = direct.length === 0 && systems.length === 1;
    const panel = element(
      'div',
      { id: `zone-${i}` },
      ...systems.map((system) => systemItem(system, only)),
      direct.length ? toolList(direct) : null,
    );
    panel.setAttribute('role', 'tabpanel');
    panel.setAttribute('aria-labelledby', `zone-tab-${i}`);
    return panel;
  });
  const tabs = zones.map(([name], i) => {
    const tab = element('button', { type: 'button', id: `zone-tab-${i}`, textContent: name });
    tab.setAttribute('role', 'tab');
    tab.setAttribute('aria-controls', `zone-${i}`);
    tab.addEventListener('click', () => select(i));
    return tab;
  });
  const select = (selected) => {
    tabs.forEach((tab, i) => {
      tab.setAttribute('aria-selected', i === selected);
      // The tab key goes on to the zone, and the arrows to the other tabs
      tab.tabIndex = i === selected ? 0 : -1;
      panels[i].hidden = i !== selected;
    });
  };
  const bar = element('div', { className: 'tabs' }, ...tabs);
  bar.setAttribute('role', 'tablist');
  bar.setAttribute('aria-label', 'Zones');
  bar.addEventListener('keydown', (event) => {
    const from = tabs.indexOf(event.target);
    const to = { ArrowLeft: from - 1, ArrowRight: from + 1, Home: 0, End: tabs.length - 1 }[event.key];
    if (to === undefined || event.ctrlKey || event.altKey || event.metaKey) return;
    event.preventDefault();
    const next = (to + tabs.length) % tabs.length;
    select(next);
    tabs[next].focus();
  });
  select(0);
  return [bar, ...panels];
}

/** The tools the user may run, by ID. */
let permitted = new Map();

function showTools(tools) {
  permitted = new Map(tools.map((tool) => [tool.id, tool]));
  const flat = tools.every(isUngrouped);
  byId('tools-title').hidden = !flat;
  byId('tools').replaceChildren(...(flat ? [toolList(tools)] : zoneTabs(tools)));
  if (tools.length === 0) {
    byId('tools').firstChild.append(element('li', { className: 'soft', textContent: 'You have no permission to run any tool yet.' }));
  }
}

/** Directly in the zone for everything that has no other. Its ID stays the same if it gets another name. */
const isUngrouped = ({ zone, system }) => zone.id === 'general' && !system;

/** Where the tool is, or was at launch, and its name. Only that if it's ungrouped. */
const pathOf = ({ zone, system, toolName }) =>
  isUngrouped({ zone, system }) ? toolName : [zone.name, system?.name, toolName].filter(Boolean).join(' → ');

/** Goes to the tool in the list above, wherever it is, and highlights it until the user goes on. */
function showTool(form) {
  const item = form.closest('li');
  const zone = item.closest('[role=tabpanel]');
  if (zone) byId(zone.getAttribute('aria-labelledby')).click();
  item.closest('.system')?.setAttribute('open', '');
  item.tabIndex = -1;
  item.addEventListener('blur', () => item.removeAttribute('tabindex'), { once: true });
  item.focus({ preventScroll: true });
  // Not all of it: with its arguments open, it can be longer than the window
  item.querySelector('.row').scrollIntoView({ block: 'center' });
}

function showToolButton({ toolId, toolName }) {
  const form = byId(`form-${toolId}`);
  const title = form ? `Show ${toolName} in the tools` : "You can't run this tool";
  const button = element('button', { type: 'button', className: 'show-tool', textContent: '↑', title, disabled: !form });
  button.setAttribute('aria-label', title);
  button.addEventListener('click', () => showTool(form));
  return button;
}

const isEnding = (terminal) => Boolean(terminal.terminationReason) || ended.has(terminal.id);

function runningItem(terminal) {
  const end = element('button', { type: 'button', textContent: 'End' });
  end.addEventListener('click', async () => {
    ended.add(terminal.id);
    showRunning();
    try {
      await call('DELETE', `/terminals/${terminal.id}`);
      watching = true;
    } catch (error) {
      ended.delete(terminal.id);
      showRunning();
      showError(error);
    }
    await refresh();
  });
  const starting = terminal.state === 'STARTING';
  const ending = isEnding(terminal);
  end.disabled = ending;
  const state = ending ? 'ending' : starting ? 'still starting' : terminal.state === 'RUNNING' ? 'open in a tab' : 'not open in any tab';
  return element(
    'li',
    { className: 'row' },
    showToolButton(terminal),
    element(
      'div',
      {},
      element('strong', { textContent: pathOf(terminal) }),
      element('p', { className: 'soft', textContent: `Started ${formatTime(terminal.createdAt)}, ${state}` }),
    ),
    element(
      'div',
      { className: 'actions' },
      starting || ending ? null : element('a', { className: 'button', href: `/terminals/${terminal.id}`, target: '_blank', textContent: 'Open' }),
      end,
    ),
  );
}

function recordingItem(recording) {
  const deleted = recording.deletion;
  const replayable = !deleted && (recording.state === 'COMPLETE' || recording.state === 'INCOMPLETE');
  const length = replayable ? `, ${formatDuration(recording.durationMillis)}` : recording.state === 'RECORDING' ? ', still recording' : '';
  const problem = deleted
    ? `Deleted by ${deleted.deletedBy} on ${formatTime(deleted.deletedAt)}${deleted.fileDeleted ? '' : ". Its file couldn't be removed yet. The gateway tries again every hour"}`
    : recordingProblem(recording);
  const whose = recording.userId === me.id ? '' : `, ${recording.userName}`;
  const deletable = recording.state !== 'RECORDING' && recording.actions.includes('DELETE');
  const remove = element('button', { type: 'button', textContent: 'Delete' });
  const item = element(
    'li',
    { className: 'row' },
    showToolButton(recording),
    element(
      'div',
      {},
      element('strong', { textContent: pathOf(recording) }),
      element('p', { className: 'soft', textContent: `${formatTime(recording.startedAt)}${length}${whose}` }),
      problem && element('p', { className: deleted ? 'soft' : 'error', textContent: problem }),
    ),
    element(
      'div',
      { className: 'actions' },
      replayable && recording.actions.includes('REPLAY') ? element('a', { className: 'button', href: `/recordings/${recording.id}`, textContent: 'Replay' }) : null,
      replayable && recording.actions.includes('DOWNLOAD') ? downloadMenu(recording) : null,
      deletable ? remove : null,
    ),
  );
  remove.addEventListener('click', () => askToDelete(recording, item));
  return item;
}

/** Shows which recording it is, as an admin may not be able to replay it. `item` is its place in the list. */
function askToDelete(recording, item) {
  const required = recording.recordingRequired;
  const reason = element('input', { required, maxLength: 1000, autocomplete: 'off' });
  const error = element('p', { className: 'error', hidden: true });
  error.role = 'alert';
  const cancel = element('button', { type: 'button', textContent: 'Cancel' });
  const confirm = element('button', { className: 'danger', textContent: 'Delete' });
  const length = recording.durationMillis === undefined ? '' : `, ${formatDuration(recording.durationMillis)}`;
  const form = element(
    'form',
    { className: 'fields' },
    element('h2', { textContent: 'Delete this recording?' }),
    element(
      'div',
      {},
      element('strong', { textContent: pathOf(recording) }),
      element('p', { textContent: `Run by ${recording.userName}` }),
      element('p', { textContent: `${formatTime(recording.startedAt)}${length}` }),
    ),
    element('p', { className: 'soft', textContent: "It can't be restored. Copies that were downloaded remain." }),
    element('label', {}, required ? 'Reason, as this tool had to be recorded' : 'Reason (optional)', reason),
    error,
    element('div', { className: 'actions' }, cancel, confirm),
  );
  const dialog = element('dialog', {}, form);
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('close', () => dialog.remove());
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    confirm.disabled = true;
    error.hidden = true;
    try {
      const deleted = await (await call('POST', `/recordings/${recording.id}/deletion`, { reason: reason.value })).json();
      dialog.close();
      // The list may have been refreshed meanwhile
      if (item.isConnected) item.replaceWith(recordingItem(deleted));
      else await refresh();
    } catch (e) {
      // The user may have closed it meanwhile
      if (!dialog.isConnected) {
        showError(e);
        return;
      }
      const [field] = e.fields ?? [];
      error.textContent = field ? `The reason ${field.message}` : e.message;
      error.hidden = false;
      confirm.disabled = false;
    }
  });
  document.body.append(dialog);
  dialog.showModal();
}

function showRunning() {
  byId('running').replaceChildren(...runningTerminals.map(runningItem));
  byId('running-section').hidden = runningTerminals.length === 0;
}

/** The files the user has opened here and their tabs, by the tab's hash. It takes its file from here, also when reloaded. */
window.openedFiles = new Map();

function forgetClosedFiles() {
  for (const [hash, { tab }] of window.openedFiles) if (tab.closed) window.openedFiles.delete(hash);
}

byId('open').addEventListener('click', () => byId('file').click());
byId('file').addEventListener('change', ({ target }) => {
  const [file] = target.files;
  if (!file) return;
  forgetClosedFiles();
  const hash = `#${crypto.randomUUID()}`;
  const tab = window.open(`/replay.html${hash}`, '_blank');
  if (tab) window.openedFiles.set(hash, { file, tab });
  showError(tab ? null : new Error('The browser blocked the new tab. Allow pop-ups for this page'));
  // So that the same file can be chosen again
  target.value = '';
});
// Such as when the user comes back from a tab they have closed
document.addEventListener('visibilitychange', forgetClosedFiles);

function showRecordings(page) {
  // It would close the user's menu
  waiting = byId('recordings').querySelector('details[open]') ? page : null;
  if (waiting) return;
  byId('recordings').replaceChildren(...page.items.map(recordingItem));
  if (page.items.length === 0) {
    byId('recordings').append(element('li', { className: 'soft', textContent: 'No recordings yet.' }));
  }
  showMore(page.nextCursor);
}

async function refresh() {
  const number = ++asked;
  try {
    const [running, recordings] = await Promise.all([
      get('/terminals?state=STARTING&state=RUNNING&state=DETACHED'),
      get('/recordings?limit=20'),
    ]);
    if (number < shown) return;
    shown = number;
    if (refreshFailed) showError(null);
    refreshFailed = false;
    runningTerminals = running.items;
    showRunning();
    // Only for a moment, so it's worth watching
    watching = runningTerminals.some(isEnding);
    watch(500);
    showRecordings(recordings);
  } catch (error) {
    if (number < shown) return;
    refreshFailed = true;
    showError(error);
    watch(2000);
  }
}

/** Looks again soon, as long as a terminal is ending. */
function watch(millis) {
  clearTimeout(watchTimer);
  if (watching) watchTimer = setTimeout(refresh, millis);
}

function showMore(cursor) {
  byId('more').hidden = !cursor;
  byId('more').onclick = async () => {
    try {
      const page = await get(`/recordings?limit=20&cursor=${encodeURIComponent(cursor)}`);
      byId('recordings').append(...page.items.map(recordingItem));
      showMore(page.nextCursor);
    } catch (error) {
      showError(error);
    }
  };
}

// This event doesn't bubble
byId('recordings').addEventListener('toggle', () => waiting && showRecordings(waiting), true);

try {
  me = await get('/me');
  byId('user').textContent = me.displayName;
  // Only a way there: the Admin API itself refuses anyone who isn't an admin
  if (me.admin) byId('user').after(element('a', { href: '/admin', textContent: 'Admin' }));
  showTools((await get('/tools')).items);
  await refresh();
  // Terminals end, and tabs close, without this page knowing
  document.addEventListener('visibilitychange', () => document.hidden || refresh());
} catch (error) {
  showError(error);
}
