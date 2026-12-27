// Stands in for the gateway and xterm.js, and runs one check of pages.js in the page it's loaded in, or all of them,
// each in a frame of its own, and reports what failed.
import { checks, prepare } from '/test/pages.js';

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
const realFetch = window.fetch.bind(window);
const windowsFile = async (url) => new Response((await (await realFetch(url)).text()).replaceAll('\n', '\r\n'));
function fetchStub(url, { method, body } = {}) {
  if (!url.startsWith('/api/')) return page.windows ? windowsFile(url) : realFetch(url);
  return new Promise((done) => {
    const answer = (status, body) =>
      done(new Response(typeof body === 'string' ? body : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } }));
    requests.push({ method, path: url.slice('/api/v1'.length), text: body, body: body && JSON.parse(body), answer });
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
  /** All text written to the terminal since it was last reset. */
  screen: '',
  /** Whether the gateway's files have the line ends of Windows. */
  windows: false,
  sleep,
  until,
  text: (id) => document.getElementById(id).textContent,
  equal(actual, expected) {
    if (actual !== expected) throw new Error(`Expected ${expected}, but was ${actual}`);
  },
  /** The next request of that kind, once it's made: to that path, or one that starts with it unless {@code exactly}. */
  request: (method, path, exactly = false) =>
    until(`${method} ${path}`, () => {
      const at = requests.findIndex((r) => r.method === method && (exactly ? r.path === path : r.path.startsWith(path)));
      return at < 0 ? null : requests.splice(at, 1)[0];
    }),
  waiting: (method, path, exactly = false) =>
    requests.some((r) => r.method === method && (exactly ? r.path === path : r.path.startsWith(path))),
  /** The connection after {@code previous}, or the first. */
  connection: (previous) => until('a connection', () => Socket.all[Socket.all.indexOf(previous) + 1]),
};

async function useRealTerminal() {
  await new Promise((done, failed) => {
    document.head.append(Object.assign(document.createElement('script'), { src: '/webjars/xterm__xterm/lib/xterm.js', onload: done, onerror: failed }));
  });
  page.written = 0;
  window.Terminal = class extends window.Terminal {
    constructor(options) {
      super(options);
      page.terminal = this;
    }
    write(data, done) {
      page.written += data.length;
      super.write(data, done);
    }
  };
}

async function runOne() {
  window.WebSocket = Socket;
  window.fetch = fetchStub;
  window.Terminal = class {
    options = {};
    cols = 80;
    rows = 24;
    loadAddon() {}
    open() {}
    reset() {
      page.screen = '';
    }
    resize() {}
    focus() {}
    write(data, done) {
      if (typeof data === 'string') page.screen += data;
      done?.();
    }
    onData(typed) {
      page.type = typed;
    }
    onBinary() {}
    onResize() {}
  };
  if (name.startsWith('xterm')) await useRealTerminal();
  window.FitAddon = { FitAddon: class { fit() {} } };
  prepare[name]?.();
  // Its own await may need the check's answers
  const path = window.location.pathname;
  import(path === '/' ? '/index.js' : path === '/admin' ? '/admin.js' : path.startsWith('/terminals/') ? '/terminal.js' : '/replay.js');
  await checks[name](page);
}

/** The page for each check, by the start of its name. */
const PATHS = { list: '/', terminal: '/terminals/1', replay: '/recordings/1', xterm: '/recordings/1', player: '/replay.html', admin: '/admin' };

/**
 * Runs every check in a frame of its own, eight at a time: each has 20 seconds from when its frame starts, also when
 * the machine is busy. A frame is removed once its check is done.
 */
async function runAll() {
  const names = Object.keys(checks);
  const failed = [];
  let next = 0;
  async function worker() {
    while (next < names.length) {
      const i = next++;
      const check = names[i];
      failed[i] = await new Promise((done) => {
        const frame = document.createElement('iframe');
        function finish(result) {
          clearTimeout(timer);
          window.removeEventListener('message', receive);
          frame.remove();
          done(result);
        }
        function receive({ source, data }) {
          if (source === frame.contentWindow) finish(data);
        }
        window.addEventListener('message', receive);
        const timer = setTimeout(() => finish(`${check}: no result`), 20000);
        frame.src = `${PATHS[check.split(':')[0]]}?check=${encodeURIComponent(check)}`;
        document.body.append(frame);
      });
    }
  }
  await Promise.all(Array.from({ length: 8 }, worker));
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
