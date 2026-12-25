import { call, element, formatTime, get } from '/api.js';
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

function field(parameter, id) {
  const { name, type, allowedValues, defaultValue } = parameter;
  let input;
  if (parameter.sensitive) {
    // Whatever else it is: its value is never shown
    input = element('input', { type: 'password', autocomplete: 'off' });
    input.minLength = parameter.minLength ?? 0;
    if (parameter.maxLength) input.maxLength = parameter.maxLength;
  } else if (type === 'BOOLEAN') {
    input = element('input', { type: 'checkbox', checked: defaultValue === true });
  } else if (allowedValues) {
    input = element('select', {}, ...allowedValues.map((v) => element('option', { value: v, textContent: v })));
    if (!parameter.required) input.prepend(element('option', { value: '', textContent: '' }));
    if (allowedValues.includes(String(defaultValue))) input.value = String(defaultValue);
  } else if (type === 'INTEGER') {
    input = element('input', { type: 'number', step: 1, min: parameter.minimum ?? '', max: parameter.maximum ?? '' });
    input.value = defaultValue ?? '';
  } else {
    input = element('input', { type: 'text', autocomplete: 'off', spellcheck: false });
    if (parameter.maxLength) input.maxLength = parameter.maxLength;
    input.value = defaultValue ?? '';
  }
  input.name = name;
  input.id = id;
  input.required = parameter.required && type !== 'BOOLEAN';
  const caption = element('span', {}, parameter.label ?? name);
  const hint = parameter.description && element('small', { className: 'soft', textContent: parameter.description });
  const problem = element('small', { className: 'error' });
  problem.dataset.field = `params.${name}`;
  return type === 'BOOLEAN'
    ? element('div', {}, element('label', { className: 'check' }, input, caption), hint, problem)
    : element('label', {}, caption, input, hint, problem);
}

function values(form, parameters) {
  const params = {};
  for (const { name, type } of parameters) {
    const input = form.elements.namedItem(name);
    if (type === 'BOOLEAN') params[name] = input.checked;
    else if (input.value !== '') params[name] = type === 'INTEGER' ? Number(input.value) : input.value;
  }
  return params;
}

async function launch(tool, form, button) {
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
      params: values(form, tool.parameters),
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
      if (target) target.textContent = message;
      return !target;
    });
    if (!error.fields?.length || elsewhere.length) showError(error);
  } finally {
    clearInterval(slow);
    button.disabled = false;
  }
}

function toolItem(tool) {
  const button = element('button', { type: 'submit', className: 'main', textContent: 'Start' });
  button.setAttribute('aria-label', `Start ${tool.name}`);
  const form = element('form', {}, ...tool.parameters.map((p) => field(p, `${tool.id}-${p.name}`)));
  form.id = `form-${tool.id}`;
  button.setAttribute('form', form.id);
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    launch(tool, form, button);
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
    element(
      'div',
      {},
      element('strong', { textContent: terminal.toolName }),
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
  const replayable = recording.state === 'COMPLETE' || recording.state === 'INCOMPLETE';
  const length = replayable ? `, ${formatDuration(recording.durationMillis)}` : recording.state === 'RECORDING' ? ', still recording' : '';
  const problem = recordingProblem(recording);
  const whose = recording.userId === me.id ? '' : `, user ${recording.userId}`;
  return element(
    'li',
    { className: 'row' },
    element(
      'div',
      {},
      element('strong', { textContent: recording.toolName }),
      element('p', { className: 'soft', textContent: `${formatTime(recording.startedAt)}${length}${whose}` }),
      problem && element('p', { className: 'error', textContent: problem }),
    ),
    element(
      'div',
      { className: 'actions' },
      replayable ? element('a', { className: 'button', href: `/recordings/${recording.id}`, textContent: 'Replay' }) : null,
      replayable && me.downloadRecordings ? downloadMenu(recording) : null,
    ),
  );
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
  const tools = (await get('/tools')).items;
  byId('tools').replaceChildren(...tools.map(toolItem));
  if (tools.length === 0) {
    byId('tools').append(element('li', { className: 'soft', textContent: 'You have no permission to run any tool yet.' }));
  }
  await refresh();
  // Terminals end, and tabs close, without this page knowing
  document.addEventListener('visibilitychange', () => document.hidden || refresh());
} catch (error) {
  showError(error);
}
