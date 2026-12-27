// Calls to the API described in api/openapi.yaml.

export class ApiError extends Error {
  constructor(status, problem) {
    super(problem?.detail ?? problem?.title ?? `The gateway answered with ${status}`);
    this.status = status;
    this.fields = problem?.errors ?? [];
    /** The problem details as they came, such as code, and in the Admin pages currentRevision and preview. */
    this.problem = problem ?? {};
  }
}

function csrfToken() {
  const cookie = document.cookie.split('; ').find((c) => c.startsWith('XSRF-TOKEN='));
  return cookie ? decodeURIComponent(cookie.slice('XSRF-TOKEN='.length)) : '';
}

/** A number with all its digits, which a Number wouldn't keep. */
export class Exact {
  constructor(text) {
    // JSON doesn't allow 007 or .5, but inputs do
    this.text = text.replace(/^(-?)0*(?=\d)/, '$1').replace(/^(-?)(?=\.)/, (sign) => `${sign}0`);
  }

  toString() {
    return this.text;
  }
}

function toJson(value) {
  if (value instanceof Exact) return value.text;
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(toJson).join()}]`;
  return `{${Object.entries(value).map(([name, v]) => `${JSON.stringify(name)}:${toJson(v)}`).join()}}`;
}

export async function call(method, path, body) {
  const headers = {};
  if (method !== 'GET') headers['X-XSRF-TOKEN'] = csrfToken();
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(`/api/v1${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : toJson(body),
  });
  if (!response.ok) throw new ApiError(response.status, await response.json().catch(() => null));
  return response;
}

export const get = async (path) => (await call('GET', path)).json();

export const formatTime = (iso) => new Date(iso).toLocaleString();

/** An element with properties and children. Text always goes in as text, never as HTML. */
export function element(tag, properties = {}, ...children) {
  const created = Object.assign(document.createElement(tag), properties);
  created.append(...children.filter((c) => c != null));
  return created;
}
