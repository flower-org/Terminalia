import { call, formatDuration, get, recordingProblem, terminalStyle } from '/api.js';

const byId = (id) => document.getElementById(id);
const status = byId('status');
const play = byId('play');
const back = byId('back');
const forward = byId('forward');
const position = byId('position');
const speed = byId('speed');

const PLAY = 'M4 2l10 6-10 6z';
const PAUSE = 'M3 2h4v12H3zM9 2h4v12H9z';
/** Milliseconds. What appears within this time counts as one change, as a tool often writes a screen in several parts. */
const ONE_CHANGE = 100;
/** Characters given to the terminal at once. What's left can still be dropped if the user goes back meanwhile. */
const BATCH = 256 * 1024;
/** Ends an escape sequence that isn't complete. A reset doesn't, and what follows would be taken as part of it. */
const CANCEL = '\x18';

const terminal = new window.Terminal({ disableStdin: true, scrollback: 10000, ...terminalStyle });

let header;
let events = [];
/** For each change, how many events there are up to its end. */
let changes = [];
let duration = 0;
/** How many events there are up to {@code time}, and how many of them the terminal has been given. */
let next = 0;
let drawn = 0;
let drawing = false;
let restart = false;
let time = 0;
let playing = false;
let last = 0;

/** Brings the terminal to {@code next}, one batch after the other. */
function draw() {
  if (drawing) return;
  if (restart) {
    restart = false;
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
  play.title = playing ? 'Pause' : time >= duration ? 'Play again' : 'Play';
  play.setAttribute('aria-label', play.title);
  play.querySelector('path').setAttribute('d', playing ? PAUSE : PLAY);
}

function advance(to) {
  time = Math.min(to, duration);
  while (next < events.length && events[next][0] <= time) next++;
  draw();
}

function seek(to) {
  if (to < time) {
    restart = true;
    next = 0;
  }
  advance(to);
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

const endOf = (change) => events[change - 1][0];

/** To the next change, or to the end if there's none. Goes on playing from there, if it was. */
function stepForward() {
  const change = changes.find((end) => end > next);
  seek(change ? endOf(change) : duration);
}

/** To the change before the one that's shown, or to the start. */
function stepBack() {
  // While playing, what was only just reached doesn't count: it would be reached again before the next click
  const least = playing ? Number(speed.value) * 1000 : 0;
  let i = changes.length - 1;
  while (i >= 0 && (changes[i] >= next || millisBetween(endOf(changes[i]), time) < least)) i--;
  seek(i < 0 ? 0 : endOf(changes[i]));
}

function frame(now) {
  if (!playing) return;
  advance(time + ((now - last) / 1000) * Number(speed.value));
  last = now;
  if (time >= duration) playing = false;
  show();
  requestAnimationFrame(frame);
}

play.addEventListener('click', () => {
  if (!playing && time >= duration) seek(0);
  playing = !playing;
  last = performance.now();
  show();
  requestAnimationFrame(frame);
});
back.addEventListener('click', stepBack);
forward.addEventListener('click', stepForward);
position.addEventListener('input', () => seek(Number(position.value)));

try {
  const id = window.location.pathname.split('/').pop();
  const recording = await get(`/recordings/${id}`);
  const problem = recordingProblem(recording);
  byId('problem').textContent = problem;
  byId('problem').hidden = !problem;
  const lines = (await (await call('GET', `/recordings/${id}/content`)).text()).split('\n').filter(Boolean);
  header = JSON.parse(lines[0]);
  let latest = 0;
  events = lines.slice(1).map((line) => {
    const [at, type, data] = JSON.parse(line);
    // Never back in time, or a step could stop before an event forever
    latest = Math.max(latest, at);
    return [latest, type, data];
  });
  // The list shows this duration too. Recordings of older versions have no event at their end
  duration = Math.max(events.at(-1)?.[0] ?? 0, recording.durationMillis / 1000);
  // Such as the mark at the end: nothing changes there
  events = events.filter(([, , data]) => data !== '');
  changes = findChanges();
  document.title = byId('title').textContent = header.title ?? 'Recording';
  terminal.resize(header.width, header.height);
  terminal.open(byId('terminal'));
  position.max = duration;
  play.disabled = back.disabled = forward.disabled = position.disabled = false;
  seek(0);
} catch (error) {
  status.textContent = error.message;
}
