// Stands in for the gateway and xterm.js, and runs one check of pages.js in the page it's loaded in, or all of them,
// each in a frame of its own, and reports what failed.
import { checks } from '/test/pages.js';

const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const name = new URLSearchParams(window.location.search).get('check');

class Socket {
  static OPEN = 1;
  static all = [];
  readyState = 0;
  sent = 0;

  constructor() {
    Socket.all.push(this);
  }

  send(data) {
    if (typeof data !== 'string') this.sent += data.length;
  }

  open(room) {
    this.readyState = 1;
    this.onopen();
    if (room !== undefined) this.room(room);
  }

  room(bytes) {
    this.message({ type: 'inputRoom', bytes });
  }

  message(message) {
    this.onmessage({ data: JSON.stringify(message) });
  }

  drop(code) {
    this.readyState = 3;
    this.onclose({ code });
  }
}

/** Requests wait until the check answers them. */
const requests = [];
function fetchStub(url, { method }) {
  return new Promise((done) => {
    const answer = (status, body) =>
      done(new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } }));
    requests.push({ method, path: url.slice('/api/v1'.length), answer });
  });
}

const until = async (what, condition) => {
  for (let i = 0; i < 300; i++) {
    const found = condition();
    if (found) return found;
    await sleep(20);
  }
  throw new Error(`Never: ${what}`);
};

const page = {
  sleep,
  until,
  text: (id) => document.getElementById(id).textContent,
  equal(actual, expected) {
    if (actual !== expected) throw new Error(`Expected ${expected}, but was ${actual}`);
  },
  /** The next request of that kind, once it's made. */
  request: (method, path) =>
    until(`${method} ${path}`, () => {
      const at = requests.findIndex((r) => r.method === method && r.path.startsWith(path));
      return at < 0 ? null : requests.splice(at, 1)[0];
    }),
  waiting: (method, path) => requests.some((r) => r.method === method && r.path.startsWith(path)),
  /** The connection after {@code previous}, or the first. */
  connection: (previous) => until('a connection', () => Socket.all[Socket.all.indexOf(previous) + 1]),
};

async function runOne() {
  window.WebSocket = Socket;
  window.fetch = fetchStub;
  window.Terminal = class {
    options = {};
    cols = 80;
    rows = 24;
    loadAddon() {}
    open() {}
    reset() {}
    focus() {}
    write(data, done) {
      done();
    }
    onData(typed) {
      page.type = typed;
    }
    onBinary() {}
    onResize() {}
  };
  window.FitAddon = { FitAddon: class { fit() {} } };
  // Its own await may need the check's answers
  import(window.location.pathname.startsWith('/terminals/') ? '/terminal.js' : '/index.js');
  await checks[name](page);
}

async function runAll() {
  const failed = await Promise.all(
    Object.keys(checks).map(
      (check) =>
        new Promise((done) => {
          const frame = document.createElement('iframe');
          window.addEventListener('message', ({ source, data }) => source === frame.contentWindow && done(data));
          setTimeout(() => done(`${check}: no result`), 20000);
          frame.src = `${check.startsWith('terminal') ? '/terminals/1' : '/'}?check=${encodeURIComponent(check)}`;
          document.body.append(frame);
        }),
    ),
  );
  await fetch('/test/result', {
    method: 'POST',
    body: [`${failed.length} checks`, ...failed.filter(Boolean)].join('\n'),
  });
}

if (name) {
  runOne().then(
    () => window.parent.postMessage('', '*'),
    (error) => window.parent.postMessage(`${name}: ${error.message}`, '*'),
  );
} else {
  runAll();
}
