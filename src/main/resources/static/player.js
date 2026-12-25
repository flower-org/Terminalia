// Plays recordings on replay.html, and in downloaded ones, which have no gateway (download.js).
import { formatDuration, terminalStyle } from '/format.js';

export const byId = (id) => document.getElementById(id);
const status = byId('status');
const play = byId('play');
const back = byId('back');
const forward = byId('forward');
const position = byId('position');
const speed = byId('speed');
/** The buttons that play: in which direction, and whether they shorten pauses. The active one pauses instead. */
const modes = [
  { button: play, direction: 1, fast: false },
  { button: byId('backward'), direction: -1, fast: false },
  { button: byId('fast-backward'), direction: -1, fast: true },
  { button: byId('fast-forward'), direction: 1, fast: true },
].map((mode) => ({ ...mode, title: mode.button.title, icon: mode.button.querySelector('path').getAttribute('d') }));
const pause = byId('pause');

const PAUSE = 'M3 2h4v12H3zM9 2h4v12H9z';
/** Milliseconds. What appears within this time counts as one change, as a tool often writes a screen in several parts. */
const ONE_CHANGE = 100;
/** Seconds. The longest pause, if the user's isn't a number. */
const LONGEST_PAUSE = 0.5;
/** Characters given to the terminal at once. What's left can still be dropped if the user goes back meanwhile. */
const BATCH = 256 * 1024;
/** Ends an escape sequence that isn't complete. A reset doesn't, and what follows would be taken as part of it. */
const CANCEL = '\x18';

const terminal = new window.Terminal({ disableStdin: true, scrollback: 10000, ...terminalStyle });

let header;
/** Each has its time in seconds, its type, and its data: output, or a size. */
let events = [];
/** For each change, how many events there are up to its end. */
let changes = [];
let duration = 0;
/** How many events there are up to {@code time}, and how many of them the terminal has been given. */
let next = 0;
let drawn = 0;
let drawing = false;
let time = 0;
/** Which of the modes it's playing in, or null if paused. */
let active = null;
let frameId = 0;
let last = 0;
/** Milliseconds for which nothing has happened while playing, whatever the speed. */
let waited = 0;

/** Brings the terminal to {@code next}, one batch after the other. It can't undo output, so going back starts over. */
function draw() {
  if (drawing) return;
  if (drawn > next) {
    drawn = 0;
    write(CANCEL, () => {
      terminal.reset();
      terminal.resize(header.width, header.height);
    });
    return;
  }
  let output = '';
  while (drawn < next && output.length < BATCH) {
    const [, type, data] = events[drawn];
    if (type === 'r') {
      // Only once the output before it is drawn
      if (output) break;
      const [cols, rows] = data.split('x').map(Number);
      terminal.resize(cols, rows);
    } else if (type === 'o') {
      output += data;
    }
    drawn++;
  }
  if (output) write(output);
}

function write(output, then) {
  drawing = true;
  terminal.write(output, () => {
    then?.();
    drawing = false;
    draw();
  });
}

function show() {
  position.value = time;
  status.textContent = `${formatDuration(time * 1000)} / ${formatDuration(duration * 1000)}`;
  for (const mode of modes) {
    const { button } = mode;
    const title = mode.button === play && time >= duration ? 'Play from the start' : mode.title;
    button.title = mode === active ? 'Pause' : title;
    button.setAttribute('aria-label', button.title);
    button.querySelector('path').setAttribute('d', mode === active ? PAUSE : mode.icon);
    button.classList.toggle('active', mode === active);
  }
}

function move(to) {
  time = Math.max(0, Math.min(to, duration));
  while (next < events.length && events[next][0] <= time) next++;
  while (next > 0 && events[next - 1][0] > time) next--;
  draw();
}

function seek(to) {
  waited = 0;
  move(to);
  show();
}

/** Rounded, as 1.1 - 1 is more than 0.1. */
const millisBetween = (from, to) => Math.round((to - from) * 1000);

function findChanges() {
  const ends = [];
  let start = -Infinity;
  events.forEach(([at], i) => {
    if (millisBetween(start, at) > ONE_CHANGE) start = at;
    else ends.pop();
    ends.push(i + 1);
  });
  return ends;
}

/** When a change is complete, by its index. */
const endOf = (change) => events[changes[change] - 1][0];

/** Where a step to a change stops, or to before the first one, -1: at the start of the pause after it, as it's played. */
function stopAt(change) {
  const start = change < 0 ? 0 : endOf(change);
  if (active?.direction !== -1) return start;
  const following = events[change < 0 ? 0 : changes[change]];
  return following ? Math.max(start, following[0] - 0.001) : duration;
}

/**
 * While playing, a step against the direction ignores what's less than a second away: it would be passed again before
 * the next click.
 */
const leastStep = (against) => (active?.direction === against ? Number(speed.value) * 1000 : 0);

/** To the next change, or to the end if there's none. Goes on playing from there, if it was. */
function stepForward() {
  const least = leastStep(-1);
  const change = changes.findIndex((end, i) => end > next && millisBetween(time, stopAt(i)) >= least);
  seek(change < 0 ? duration : stopAt(change));
}

/** The index of the last change that was complete before what's shown, and is at least that many ms ago. Or -1. */
function previousChange(least = 0) {
  let i = changes.length - 1;
  while (i >= 0 && (changes[i] >= next || millisBetween(endOf(i), time) < least)) i--;
  return i;
}

/** To the change before the one that's shown, or to the start. */
function stepBack() {
  // Before the first change, the pause it would stop in is the one it's in
  seek(next === 0 ? 0 : stopAt(previousChange(leastStep(1))));
}

function longestPause() {
  const seconds = pause.valueAsNumber;
  return seconds >= 0 ? seconds : LONGEST_PAUSE;
}

const atEnd = () => (active.direction > 0 ? time >= duration : time <= 0);

function frame(now) {
  if (!active) return;
  const { direction, fast } = active;
  // Each change that's played backward is shown, however long it takes to draw, and however fast it's played
  if (direction > 0 || !drawing) {
    const before = next;
    const to = time + direction * ((now - last) / 1000) * Number(speed.value);
    const previous = direction < 0 ? previousChange() : -1;
    move(previous < 0 ? to : Math.max(to, endOf(previous)));
    waited = next === before ? waited + now - last : 0;
    if (fast && waited >= longestPause() * 1000) {
      // To what happens next. Backward, that's undone once its time has passed
      move(direction > 0 ? (events[next]?.[0] ?? duration) : (events[next - 1]?.[0] ?? 0));
      waited = 0;
    }
    if (atEnd()) active = null;
    show();
  }
  last = now;
  frameId = requestAnimationFrame(frame);
}

/** Plays in that mode from where it is, or pauses if it already does. */
function toggle(mode) {
  active = mode === active ? null : mode;
  if (active && atEnd()) seek(active.direction > 0 ? 0 : duration);
  waited = 0;
  last = performance.now();
  show();
  cancelAnimationFrame(frameId);
  frameId = requestAnimationFrame(frame);
}

for (const mode of modes) mode.button.addEventListener('click', () => toggle(mode));
back.addEventListener('click', stepBack);
forward.addEventListener('click', stepForward);
position.addEventListener('input', () => seek(Number(position.value)));

/** A line of a recording, or undefined if it's not JSON. */
function parsed(line) {
  try {
    return JSON.parse(line);
  } catch {
    return undefined;
  }
}

/** The header and events of a recording: asciicast v2. It can come from anywhere, so nothing in it is relied on. */
function parse(text) {
  const [first, ...lines] = text.split('\n').filter((line) => line.trim());
  const found = parsed(first ?? '');
  const isSize = (n) => Number.isInteger(n) && n > 0 && n <= 1000;
  if (found?.version !== 2 || !isSize(found.width) || !isSize(found.height)) {
    throw new Error("it isn't a recording in asciicast v2 format");
  }
  let latest = 0;
  const all = [];
  for (const [i, line] of lines.entries()) {
    const event = parsed(line);
    // Of a recording that was cut off, the last line may be there only in part
    if (event === undefined && i > 0 && i === lines.length - 1 && line.startsWith('[')) break;
    const [at, type, data] = Array.isArray(event) ? event : [];
    if (!Number.isFinite(at) || at < 0 || typeof type !== 'string' || typeof data !== 'string') {
      throw new Error(`line ${i + 2} isn't valid`);
    }
    // Never back in time, or a step could stop before an event forever
    latest = Math.max(latest, at);
    all.push([latest, type, data]);
  }
  const last = all.at(-1);
  return {
    header: found,
    duration: latest,
    /** Whether it has Terminalia's mark at the end. */
    ended: all.length === lines.length && last?.[1] === 'o' && last[2] === '',
    // Only what changes something, so not that mark either
    events: all.filter(([, type, data]) =>
      type === 'o' ? data !== '' : type === 'r' && /^\d+x\d+$/.test(data) && data.split('x').map(Number).every(isSize)),
  };
}

function showBar(id, text) {
  byId(id).textContent = text ?? '';
  byId(id).hidden = !text;
}

/** An error besides what's wrong with the recording itself. Null for none. */
export const showError = (text) => showBar('error', text);

/** Shows a recording instead of the current one, which stays if this one can't be played. */
export function load(text, { name = 'Recording', problem = null, durationMillis = 0 } = {}) {
  const recording = parse(text);
  active = null;
  cancelAnimationFrame(frameId);
  ({ header, events } = recording);
  changes = findChanges();
  // Recordings of older versions have no event at their end
  duration = Math.max(recording.duration, durationMillis / 1000);
  showBar('problem', problem);
  document.title = byId('title').textContent = typeof header.title === 'string' && header.title ? header.title : name;
  // More than any recording has, so it starts over
  drawn = Infinity;
  next = 0;
  byId('open').classList.remove('main');
  if (!terminal.element) terminal.open(byId('terminal'));
  position.max = duration;
  back.disabled = forward.disabled = position.disabled = false;
  for (const { button } of modes) button.disabled = false;
  // What the tool left on the screen is what most people look for
  seek(duration);
  return recording;
}

/** Without a recording: the user chooses one. */
export function waitForFile() {
  document.title = byId('title').textContent = 'Terminalia player';
  byId('status').textContent = 'Open a .cast file to play it';
  byId('open').classList.add('main');
}

byId('open').addEventListener('click', () => byId('file').click());
export async function openFile(file) {
  showError(null);
  try {
    const { ended } = load(await file.text(), { name: file.name });
    if (!ended) showBar('problem', "This file has no mark at its end, so the end of the recording may be missing");
    // That would download the other one
    byId('download')?.remove();
  } catch (error) {
    showError(`Can't open ${file.name}: ${error.message}`);
  }
}

byId('file').addEventListener('change', async ({ target }) => {
  if (target.files[0]) await openFile(target.files[0]);
  // So that the same file can be chosen again
  target.value = '';
});
