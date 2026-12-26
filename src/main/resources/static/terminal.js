import { call, get } from '/api.js';
import { terminalStyle } from '/format.js';
import { InputSender } from '/input.js';

const id = window.location.pathname.split('/').pop();
const status = document.getElementById('status');
const end = document.getElementById('end');
const over = document.getElementById('over');
const encoder = new TextEncoder();
const ACKNOWLEDGE_EVERY = 64 * 1024;

const terminal = new window.Terminal({ scrollback: 10000, ...terminalStyle });
const fit = new window.FitAddon.FitAddon();
terminal.loadAddon(fit);
terminal.open(document.getElementById('terminal'));
fit.fit();

let socket = null;
let finished = false;
let attempts = 0;
let inputLost = false;
let ending = false;
let waitingTimer = null;

/** What's on the screen stays, but must not look live. */
function finish(message, headline = 'Session ended') {
  finished = true;
  over.textContent = headline;
  over.hidden = false;
  document.body.classList.add('over');
  dropInput();
  status.textContent = message;
  end.hidden = true;
  terminal.options.disableStdin = true;
  terminal.options.cursorBlink = false;
}

const REASONS = {
  USER_REQUEST: 'Ended at your request',
  ADMIN_REQUEST: 'Ended by an administrator',
  IDLE_TIMEOUT: 'Ended because nothing happened for too long',
  MAX_DURATION: 'Ended because it reached the maximum duration',
  DETACH_TIMEOUT: "Ended because it wasn't open in any tab for too long",
  USER_DISABLED: 'Ended because your account was disabled',
  RECORDING_FAILED: "Ended because it couldn't be recorded completely",
  GATEWAY_RESTART: 'Ended because the gateway was stopped or restarted',
};

const ENDED = ['EXITED', 'TERMINATED', 'FAILED'];

function describeEnd({ state, exitCode, terminationReason }) {
  if (state === 'EXITED') return `Finished with exit code ${exitCode}`;
  return state === 'FAILED' ? 'Could not be started' : (REASONS[terminationReason] ?? 'Ended');
}

/** To add to how it ended. */
function describeLoss() {
  if (input.waiting > 0) return ". Some of your input didn't reach the tool";
  return inputLost ? '. Some of your input may not have reached the tool' : '';
}

const isOpen = () => socket?.readyState === WebSocket.OPEN;
const control = (message) => isOpen() && socket.send(JSON.stringify(message));
const sendSize = () => control({ type: 'resize', cols: terminal.cols, rows: terminal.rows });

const input = new InputSender((bytes) => socket.send(bytes));

function sendInput(bytes) {
  // The gateway wouldn't take it either
  if (ending) return;
  if (!isOpen()) {
    inputLost = true;
    return;
  }
  // They were told, and went on
  if (inputLost) status.textContent = 'Connected';
  inputLost = false;
  input.add(bytes);
  // Not at once: usually the tool is only a little slower
  if (input.waiting > 0) waitingTimer ??= setInterval(showWaiting, 1000);
}

function showWaiting() {
  if (ending) return;
  if (input.waiting > 0) {
    status.textContent = `The tool isn't reading its input fast enough: ${Math.ceil(input.waiting / 1024)} KB are waiting`;
  } else {
    clearInterval(waitingTimer);
    waitingTimer = null;
    status.textContent = 'Connected';
  }
}

/** Or not, if that failed. */
function setEnding(value) {
  ending = value;
  end.disabled = value;
  // Not even what was pasted before
  if (value) input.pause();
  else input.resume();
}

function dropInput() {
  clearInterval(waitingTimer);
  waitingTimer = null;
  input.reset();
}

function connect() {
  const current = new WebSocket(`wss://${window.location.host}/ws/terminals/${id}`);
  socket = current;
  current.binaryType = 'arraybuffer';
  let drawn = 0;

  current.onopen = () => {
    attempts = 0;
    if (ending) status.textContent = 'Ending';
    else status.textContent = inputLost
      ? 'Connected. Some of your input may not have reached the tool: check before you continue'
      : 'Connected';
    end.hidden = false;
    end.disabled = ending;
    // The gateway sends the recent output again
    terminal.reset();
    sendSize();
  };
  current.onmessage = ({ data }) => {
    if (typeof data === 'string') {
      const message = JSON.parse(data);
      if (message.type === 'exit') finish(describeEnd(message) + describeLoss());
      if (message.type === 'inputRoom') input.allow(message.bytes);
      return;
    }
    // Acknowledged once it's drawn: the gateway stops reading the tool's output if this falls behind
    terminal.write(new Uint8Array(data), () => {
      drawn += data.byteLength;
      if (drawn >= ACKNOWLEDGE_EVERY && current === socket) {
        control({ type: 'ack', bytes: drawn });
        drawn = 0;
      }
    });
  };
  current.onclose = async ({ code }) => {
    if (finished) return;
    const discarded = input.waiting > 0;
    // Never sent again by itself: that could run a command twice
    if (!input.isDone) inputLost = true;
    dropInput();
    if (code === 4409) {
      return finish(`Opened in another tab${discarded ? '. Some of your input was discarded' : ''}`, 'Disconnected');
    }
    if (code === 4404) return finishGone();
    if (attempts >= 8) return finish('Connection lost. Reload to try again.', 'Disconnected');
    status.textContent = 'Reconnecting';
    setTimeout(connect, Math.min(10000, 500 * 2 ** attempts++));
  };
}

/** The gateway refused to connect: it has ended, or it's not this user's, although administrators can look it up. */
async function finishGone() {
  try {
    const found = await get(`/terminals/${id}`);
    if (ENDED.includes(found.state)) return finish(describeEnd(found) + describeLoss());
    finish(
      (found.state === 'STARTING' ? 'Still starting. Reload to try again' : "Still running, but it can't be opened here") +
        describeLoss(),
      'Disconnected',
    );
  } catch (error) {
    finish((error.status === 404 ? 'There is no such terminal' : error.message) + describeLoss(), 'Disconnected');
  }
}

terminal.onData((data) => sendInput(encoder.encode(data)));
// Mouse reports of some kinds aren't text: each character is one byte
terminal.onBinary((data) => sendInput(Uint8Array.from(data, (c) => c.charCodeAt(0))));
terminal.onResize(sendSize);
new ResizeObserver(() => fit.fit()).observe(document.getElementById('terminal'));

end.addEventListener('click', async () => {
  setEnding(true);
  try {
    await call('DELETE', `/terminals/${id}`);
    // The answer can come after the end, whose reason stays
    if (!finished) status.textContent = 'Ending';
  } catch (error) {
    if (finished) return;
    status.textContent = error.message;
    setEnding(false);
  }
});

get(`/terminals/${id}`)
  .then(({ toolName, terminationReason, recorded }) => {
    document.title = toolName;
    document.getElementById('title').textContent = toolName;
    // Not known isn't the same: the tool may still be starting
    document.getElementById('unrecorded').hidden = recorded !== false;
    if (!terminationReason || finished) return;
    setEnding(true);
    status.textContent = 'Ending';
  })
  .catch(() => {});
connect();
terminal.focus();
