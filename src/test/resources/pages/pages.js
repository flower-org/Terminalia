// What the pages do when things happen in an unusual order. See harness.js.
const WINDOW = 256 * 1024;
const MAY_BE_LOST = 'Connected. Some of your input may not have reached the tool: check before you continue';

const running = (more) => ({ id: 't1', toolName: 'Echo', state: 'RUNNING', createdAt: '2026-01-01T00:00:00Z', ...more });
const endButton = () => document.querySelector('#running button');
const openLink = () => document.querySelector('#running a');

/** The start page with one running terminal. */
async function start(page) {
  (await page.request('GET', '/me')).answer(200, { id: 'u1', displayName: 'Alice' });
  (await page.request('GET', '/tools')).answer(200, { items: [] });
  await answer(page, await list(page), [running()]);
  await page.until('the list', openLink);
}

/** A refresh: its two requests. */
const list = async (page) => [await page.request('GET', '/terminals?'), await page.request('GET', '/recordings')];

async function answer(page, [terminals, recordings], items) {
  terminals.answer(200, { items });
  recordings.answer(200, { items: [] });
  await page.sleep(50);
}

const refresh = () => document.dispatchEvent(new Event('visibilitychange'));

const shows = (page, ending) => {
  page.equal(endButton().disabled, ending);
  page.equal(openLink() === null, ending);
  page.equal(page.text('running').includes('ending'), ending);
};

export const checks = {
  async 'list: an answer from before End does not undo it'(page) {
    await start(page);
    refresh();
    const old = await list(page);
    endButton().click();
    (await page.request('DELETE', '/terminals/t1')).answer(202, running());
    const current = await list(page);
    await answer(page, current, [running({ terminationReason: 'USER_REQUEST' })]);
    shows(page, true);
    await answer(page, old, [running()]);
    shows(page, true);
    // It still looks again, until it's gone
    await answer(page, await list(page), []);
    page.equal(document.getElementById('running-section').hidden, true);
    await page.sleep(800);
    page.equal(page.waiting('GET', '/terminals?'), false);
  },

  async 'list: nor does one that comes while End is on its way'(page) {
    await start(page);
    refresh();
    const old = await list(page);
    endButton().click();
    await answer(page, old, [running()]);
    shows(page, true);
  },

  async 'list: goes on looking after a failure'(page) {
    await start(page);
    endButton().click();
    (await page.request('DELETE', '/terminals/t1')).answer(202, running());
    for (const request of await list(page)) request.answer(503, { detail: 'Try later' });
    await page.until('the error', () => page.text('error') === 'Try later');
    shows(page, true);
    await answer(page, await list(page), []);
    page.equal(document.getElementById('error').hidden, true);
    page.equal(document.getElementById('running-section').hidden, true);
  },

  async 'list: End can be repeated if it failed'(page) {
    await start(page);
    endButton().click();
    // At once, before anything is answered
    shows(page, true);
    (await page.request('DELETE', '/terminals/t1')).answer(500, { detail: 'No' });
    await page.until('the error', () => page.text('error') === 'No');
    shows(page, false);
    await answer(page, await list(page), [running()]);
    page.equal(page.text('error'), 'No');
    shows(page, false);
  },

  async 'terminal: End stops a paste, and says so'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.type('p'.repeat(2 * WINDOW));
    page.equal(socket.sent, WINDOW);
    document.getElementById('end').click();
    socket.room(32768);
    page.equal(socket.sent, WINDOW);
    (await page.request('DELETE', '/terminals/1')).answer(202, {});
    await page.until('Ending', () => page.text('status') === 'Ending');
    socket.room(32768);
    page.type('x');
    page.equal(socket.sent, WINDOW);
    socket.message({ type: 'exit', state: 'TERMINATED', terminationReason: 'USER_REQUEST' });
    page.equal(page.text('status'), "Ended at your request. Some of your input didn't reach the tool");
  },

  async 'terminal: a paste goes on if End failed'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.type('p'.repeat(2 * WINDOW));
    document.getElementById('end').click();
    socket.room(32768);
    (await page.request('DELETE', '/terminals/1')).answer(500, { detail: 'No' });
    await page.until('the error', () => page.text('status') === 'No');
    page.equal(socket.sent, WINDOW + 32768);
    page.equal(document.getElementById('end').disabled, false);
    socket.room(WINDOW);
    page.equal(socket.sent, 2 * WINDOW);
  },

  async 'terminal: why it ended stays, even if the answer to End comes later'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    document.getElementById('end').click();
    const request = await page.request('DELETE', '/terminals/1');
    socket.message({ type: 'exit', state: 'TERMINATED', terminationReason: 'ADMIN_REQUEST' });
    request.answer(202, {});
    await page.sleep(100);
    page.equal(page.text('status'), 'Ended by an administrator');
  },

  async 'terminal: shows that it is ending when it is opened'(page) {
    const socket = await page.connection();
    (await page.request('GET', '/terminals/1')).answer(200, running({ terminationReason: 'IDLE_TIMEOUT' }));
    await page.until('Ending', () => page.text('status') === 'Ending');
    socket.open(WINDOW);
    page.type('x');
    page.equal(socket.sent, 0);
    page.equal(page.text('status'), 'Ending');
    page.equal(document.getElementById('end').disabled, true);
  },

  async 'terminal: sends only what there is room for'(page) {
    const socket = await page.connection();
    socket.open();
    page.type('p'.repeat(WINDOW));
    page.equal(socket.sent, 0);
    socket.room(1000);
    page.equal(socket.sent, 1000);
    socket.room(500);
    page.equal(socket.sent, 1500);
  },

  async 'terminal: warns only if input may be lost'(page) {
    let socket = await page.connection();
    const reconnect = async (room) => {
      const previous = socket;
      previous.drop(1006);
      socket = await page.connection(previous);
      socket.open(room);
    };
    socket.open();
    await reconnect(1000);
    page.equal(page.text('status'), 'Connected');
    await reconnect(WINDOW);
    page.equal(page.text('status'), 'Connected');
    page.type('x');
    socket.room(1);
    await reconnect(WINDOW);
    page.equal(page.text('status'), 'Connected');
    page.type('y');
    await reconnect(WINDOW);
    page.equal(page.text('status'), MAY_BE_LOST);
    page.type('z');
    page.equal(page.text('status'), 'Connected');
  },

  async 'terminal: says if another tab made it discard input'(page) {
    const socket = await page.connection();
    socket.open(1000);
    page.type('p'.repeat(5000));
    socket.drop(4409);
    page.equal(page.text('status'), 'Opened in another tab. Some of your input was discarded');
    // The session itself goes on there
    page.equal(page.text('over'), 'Disconnected');
  },

  async 'terminal: shows clearly that it has ended'(page) {
    const socket = await page.connection();
    socket.open(WINDOW);
    page.equal(document.getElementById('over').hidden, true);
    page.equal(document.body.classList.contains('over'), false);
    socket.message({ type: 'exit', state: 'EXITED', exitCode: 0 });
    page.equal(document.getElementById('over').hidden, false);
    page.equal(document.body.classList.contains('over'), true);
    page.equal(page.text('over'), 'Session ended');
    page.equal(page.text('status'), 'Finished with exit code 0');
  },

  async 'terminal: shows why it ended while it was not connected'(page) {
    const socket = await page.connection();
    socket.drop(4404);
    // The page asks for its name first
    await page.request('GET', '/terminals/1');
    (await page.request('GET', '/terminals/1')).answer(200, { state: 'TERMINATED', terminationReason: 'IDLE_TIMEOUT' });
    await page.until('the end', () => page.text('over') === 'Session ended');
    page.equal(page.text('status'), 'Ended because nothing happened for too long');
  },

  async "terminal: does not say that another user's has ended while it runs"(page) {
    const socket = await page.connection();
    socket.drop(4404);
    await page.request('GET', '/terminals/1');
    // Administrators can look it up, but not open it
    (await page.request('GET', '/terminals/1')).answer(200, running());
    await page.until('the end', () => page.text('over') === 'Disconnected');
    page.equal(page.text('status'), "Still running, but it can't be opened here");
  },
};
