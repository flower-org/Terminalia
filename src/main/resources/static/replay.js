import { call, formatDuration, get, recordingProblem } from '/api.js';

const byId = (id) => document.getElementById(id);
const status = byId('status');
const play = byId('play');
const position = byId('position');
const speed = byId('speed');

const terminal = new window.Terminal({ disableStdin: true, scrollback: 10000, fontFamily: 'ui-monospace, Menlo, Consolas, monospace', fontSize: 14 });

let header;
let events = [];
let duration = 0;
let next = 0;
let time = 0;
let playing = false;
let last = 0;

function apply([, type, data]) {
  if (type === 'o') {
    terminal.write(data);
  } else if (type === 'r') {
    const [cols, rows] = data.split('x').map(Number);
    // Queued behind the output before it
    terminal.write('', () => terminal.resize(cols, rows));
  }
}

function show() {
  position.value = time;
  status.textContent = `${formatDuration(time * 1000)} / ${formatDuration(duration * 1000)}`;
  play.textContent = playing ? 'Pause' : time >= duration ? 'Play again' : 'Play';
}

function advance(to) {
  time = Math.min(to, duration);
  while (next < events.length && events[next][0] <= time) apply(events[next++]);
}

function seek(to) {
  if (to < time) {
    terminal.reset();
    terminal.resize(header.width, header.height);
    next = 0;
  }
  advance(to);
  show();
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
position.addEventListener('input', () => seek(Number(position.value)));

try {
  const id = window.location.pathname.split('/').pop();
  const recording = await get(`/recordings/${id}`);
  const problem = recordingProblem(recording);
  byId('problem').textContent = problem;
  byId('problem').hidden = !problem;
  const lines = (await (await call('GET', `/recordings/${id}/content`)).text()).split('\n').filter(Boolean);
  header = JSON.parse(lines[0]);
  events = lines.slice(1).map((line) => JSON.parse(line));
  // The list shows this duration too. Recordings of older versions have no event at their end
  duration = Math.max(events.at(-1)?.[0] ?? 0, recording.durationMillis / 1000);
  document.title = byId('title').textContent = header.title ?? 'Recording';
  terminal.resize(header.width, header.height);
  terminal.open(byId('terminal'));
  position.max = duration;
  play.disabled = position.disabled = false;
  seek(0);
} catch (error) {
  status.textContent = error.message;
}
