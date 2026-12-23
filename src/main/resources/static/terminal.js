import { call, get } from '/api.js';

const id = window.location.pathname.split('/').pop();
const status = document.getElementById('status');
const end = document.getElementById('end');
const encoder = new TextEncoder();
const INPUT_CHUNK = 16 * 1024;
const ACKNOWLEDGE_EVERY = 64 * 1024;

const terminal = new window.Terminal({ scrollback: 10000, fontFamily: 'ui-monospace, Menlo, Consolas, monospace', fontSize: 14 });
const fit = new window.FitAddon.FitAddon();
terminal.loadAddon(fit);
terminal.open(document.getElementById('terminal'));
fit.fit();

let socket = null;
let finished = false;
let attempts = 0;

function finish(message) {
  finished = true;
  status.textContent = message;
  end.hidden = true;
  terminal.options.disableStdin = true;
  terminal.options.cursorBlink = false;
}

function describeEnd({ state, exitCode }) {
  if (state === 'EXITED') return `Finished with exit code ${exitCode}`;
  return state === 'FAILED' ? 'Could not be started' : 'Ended';
}

const isOpen = () => socket?.readyState === WebSocket.OPEN;
const control = (message) => isOpen() && socket.send(JSON.stringify(message));
const sendSize = () => control({ type: 'resize', cols: terminal.cols, rows: terminal.rows });

function sendInput(bytes) {
  for (let from = 0; isOpen() && from < bytes.length; from += INPUT_CHUNK) {
    socket.send(bytes.subarray(from, from + INPUT_CHUNK));
  }
}

function connect() {
  const current = new WebSocket(`wss://${window.location.host}/ws/terminals/${id}`);
  socket = current;
  current.binaryType = 'arraybuffer';
  let drawn = 0;

  current.onopen = () => {
    attempts = 0;
    status.textContent = 'Connected';
    end.hidden = false;
    // The gateway sends the recent output again
    terminal.reset();
    sendSize();
  };
  current.onmessage = ({ data }) => {
    if (typeof data === 'string') {
      const message = JSON.parse(data);
      if (message.type === 'exit') finish(describeEnd(message));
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
    if (code === 4409) return finish('Opened in another tab');
    if (code === 4404) return finish(await whyGone());
    if (attempts >= 8) return finish('Connection lost. Reload to try again.');
    status.textContent = 'Reconnecting';
    setTimeout(connect, Math.min(10000, 500 * 2 ** attempts++));
  };
}

async function whyGone() {
  try {
    return describeEnd(await get(`/terminals/${id}`));
  } catch (error) {
    return error.status === 404 ? 'There is no such terminal' : error.message;
  }
}

terminal.onData((data) => sendInput(encoder.encode(data)));
// Mouse reports of some kinds aren't text: each character is one byte
terminal.onBinary((data) => sendInput(Uint8Array.from(data, (c) => c.charCodeAt(0))));
terminal.onResize(sendSize);
new ResizeObserver(() => fit.fit()).observe(document.getElementById('terminal'));

end.addEventListener('click', async () => {
  end.disabled = true;
  try {
    await call('DELETE', `/terminals/${id}`);
    status.textContent = 'Ending';
  } catch (error) {
    status.textContent = error.message;
    end.disabled = false;
  }
});

get(`/terminals/${id}`)
  .then(({ toolName }) => {
    document.title = toolName;
    document.getElementById('title').textContent = toolName;
  })
  .catch(() => {});
connect();
terminal.focus();
