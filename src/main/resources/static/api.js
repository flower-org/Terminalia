// Calls to the API described in api/openapi.yaml.

export class ApiError extends Error {
  constructor(status, problem) {
    super(problem?.detail ?? problem?.title ?? `The gateway answered with ${status}`);
    this.status = status;
    this.fields = problem?.errors ?? [];
  }
}

function csrfToken() {
  const cookie = document.cookie.split('; ').find((c) => c.startsWith('XSRF-TOKEN='));
  return cookie ? decodeURIComponent(cookie.slice('XSRF-TOKEN='.length)) : '';
}

export async function call(method, path, body) {
  const headers = {};
  if (method !== 'GET') headers['X-XSRF-TOKEN'] = csrfToken();
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(`/api/v1${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) throw new ApiError(response.status, await response.json().catch(() => null));
  return response;
}

export const get = async (path) => (await call('GET', path)).json();

export const formatTime = (iso) => new Date(iso).toLocaleString();

export const formatDuration = (millis) => {
  const seconds = Math.floor(millis / 1000);
  const parts = [Math.floor(seconds / 60) % 60, seconds % 60].map((n) => String(n).padStart(2, '0'));
  const hours = Math.floor(seconds / 3600);
  return (hours ? `${hours}:` : '') + parts.join(':');
};

/** An element with properties and children. Text always goes in as text, never as HTML. */
export function element(tag, properties = {}, ...children) {
  const created = Object.assign(document.createElement(tag), properties);
  created.append(...children.filter((c) => c != null));
  return created;
}

/** What's wrong with a recording, or null. */
export function recordingProblem({ state, problem }) {
  if (state === 'FAILED') return 'Nothing was recorded';
  if (state === 'UNREADABLE') return "Can't be read at the moment. The gateway tries again when it restarts";
  if (state !== 'INCOMPLETE') return null;
  return problem === 'GATEWAY_STOPPED'
    ? 'Incomplete: the gateway stopped unexpectedly, so the end is missing'
    : "Incomplete: it couldn't be saved to the end";
}

/** For xterm.js: the colours are style.css's. */
export const terminalStyle = {
  fontFamily: 'ui-monospace, Menlo, Consolas, monospace',
  fontSize: 14,
  theme: {
    background: '#101216',
    foreground: '#e6e9ef',
    cursor: '#a3d17f',
    cursorAccent: '#101216',
    selectionBackground: '#4a5a44',
    // xterm.js's own are hard to read on this
    red: '#f07178',
    green: '#8fc76b',
    blue: '#6ea8fe',
    magenta: '#c792ea',
  },
};
