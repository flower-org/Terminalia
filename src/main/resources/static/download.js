import { call } from '/api.js';
import { recordingProblem } from '/format.js';
import { byId, showError } from '/player.js';

/** The downloaded page's script, in this order. Their imports are only of each other. */
const SCRIPTS = ['/format.js', '/player.js', '/offline.js'];

async function text(url) {
  const response = await fetch(url);
  if (!response.ok) throw new Error(`The gateway answered with ${response.status}`);
  return response.text();
}

/** Several modules as one, without imports. So they can't have the same name for different things. */
const joined = (modules) =>
  modules.map((module) => module.replace(/^import [^;]*;\r?\n/gm, '').replace(/^export /gm, '')).join('\n');

/** For a script in the page itself, which can't have the end tag in it, and no source map next to it. */
const inline = (script) => script.replace(/<\/(?=script)/gi, '<\\/').replace(/^\/\/# sourceMappingURL=.*$/gm, '');

const base64 = (blob) =>
  new Promise((done, failed) => {
    const reader = new FileReader();
    reader.onload = () => done(reader.result.slice(reader.result.indexOf(',') + 1));
    reader.onerror = () => failed(reader.error);
    reader.readAsDataURL(blob);
  });

/** This page as one file that needs nothing else. Returns what adds a recording to it. */
async function standalone() {
  const page = new DOMParser().parseFromString(await text('/replay.html'), 'text/html');
  const nonce = crypto.randomUUID();
  const add = (parent, tag, content, attributes = {}) => {
    const added = page.createElement(tag);
    for (const [name, value] of Object.entries(attributes)) added.setAttribute(name, value);
    added.textContent = content;
    parent.append(added);
  };

  for (const link of page.querySelectorAll('link[rel=stylesheet]')) {
    add(page.head, 'style', await text(link.getAttribute('href')));
    link.remove();
  }
  for (const script of page.querySelectorAll('script')) {
    if (script.type !== 'module') add(page.head, 'script', inline(await text(script.getAttribute('src'))), { nonce });
    script.remove();
  }
  const player = inline(joined(await Promise.all(SCRIPTS.map(text))));
  // Nothing can be loaded or sent, and only these scripts run
  const policy = page.createElement('meta');
  policy.httpEquiv = 'Content-Security-Policy';
  policy.content =
    `default-src 'none'; script-src 'nonce-${nonce}'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'`;
  page.querySelector('meta[charset]').after(policy);
  page.getElementById('download').remove();
  page.querySelector('a[href="/"]').replaceWith('Terminalia');

  return (recorded, { problem, duration, title }) => {
    page.title = title;
    add(page.body, 'script', recorded, {
      type: 'text/plain', id: 'recording', 'data-duration': duration, ...(problem && { 'data-problem': problem }),
    });
    add(page.body, 'script', player, { type: 'module', nonce });
    return new Blob([`<!DOCTYPE html>\n${page.documentElement.outerHTML}\n`], { type: 'text/html' });
  };
}

function save(blob, name) {
  const link = document.createElement('a');
  link.href = URL.createObjectURL(blob);
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 60000);
}

/** Shows the menu to download that recording. The gateway checks the permission again, and audits it. */
export function setUpDownload(recording) {
  const menu = byId('download');
  // The user has opened a file meanwhile
  if (!menu) return;
  const name = `${recording.toolId}_${recording.startedAt.slice(0, 19).replaceAll(':', '-')}`;
  const content = async () => (await call('GET', `/recordings/${recording.id}/download`)).blob();
  const files = {
    async html() {
      // First, as only what's asked for next is audited
      const fill = await standalone();
      return fill(await base64(await content()), {
        problem: recordingProblem(recording),
        duration: recording.durationMillis,
        title: recording.toolName,
      });
    },
    cast: content,
  };
  for (const [type, file] of Object.entries(files)) {
    const button = byId(`download-${type}`);
    button.addEventListener('click', async () => {
      button.disabled = true;
      showError(null);
      try {
        save(await file(), `${name}.${type}`);
        menu.open = false;
      } catch (error) {
        menu.open = false;
        showError(`Can't download: ${error.message}`);
      } finally {
        button.disabled = false;
      }
    });
  }
  menu.addEventListener('keydown', ({ key }) => {
    if (key !== 'Escape') return;
    menu.open = false;
    menu.querySelector('summary').focus();
  });
  document.addEventListener('click', ({ target }) => menu.contains(target) || (menu.open = false));
  menu.hidden = false;
}
