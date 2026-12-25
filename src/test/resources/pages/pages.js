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

/** By default, changes at 1, 10 and 30 seconds, the second in two parts, and the end at 40. */
const RECORDED = [[1, 'o', 'a'], [10, 'o', 'b'], [10.05, 'o', 'c'], [30, 'o', 'd'], [40, 'o', '']];

async function replay(page, events = RECORDED) {
  (await page.request('GET', '/recordings/1')).answer(200, { state: 'COMPLETE', durationMillis: 40000 });
  const lines = [{ version: 2, width: 80, height: 24 }, ...events].map((line) => JSON.stringify(line));
  (await page.request('GET', '/recordings/1/content')).answer(200, lines.join('\n'));
  await page.until('the recording', () => !document.getElementById('forward').disabled);
}

/** Waits until xterm.js shows that as the first line. */
const line = (page, expected) =>
  page.until(`"${expected}" on the screen`, () => {
    const { active } = page.terminal.buffer;
    return active.getLine(active.baseY).translateToString(true) === expected;
  });

/** Plays the recording by the given milliseconds, in frames of 50, as if they had passed. */
function clock() {
  let now = 0;
  let frame;
  performance.now = () => now;
  window.requestAnimationFrame = (next) => {
    frame = next;
    return 0;
  };
  return (millis) => {
    for (const end = now + millis; now < end; ) {
      now += 50;
      frame(now);
    }
  };
}

/** The default recording, with a clock of its own. */
async function timed(page, events) {
  const pass = clock();
  await replay(page, events);
  const at = (screen, status) => {
    page.equal(page.screen, screen);
    page.equal(page.text('status'), `${status} / 00:40`);
  };
  return { pass, at };
}

const click = (id) => document.getElementById(id).click();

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

  async 'replay: steps from change to change'(page) {
    await replay(page);
    const steps = [
      ['forward', 'a', '00:01 / 00:40'],
      ['forward', 'abc', '00:10 / 00:40'],
      ['forward', 'abcd', '00:30 / 00:40'],
      ['forward', 'abcd', '00:40 / 00:40'],
      ['back', 'abc', '00:10 / 00:40'],
      ['back', 'a', '00:01 / 00:40'],
      ['back', '', '00:00 / 00:40'],
      ['back', '', '00:00 / 00:40'],
    ];
    for (const [button, screen, status] of steps) {
      click(button);
      page.equal(page.screen, screen);
      page.equal(page.text('status'), status);
    }
  },

  async 'replay: goes on playing after a step'(page) {
    await replay(page);
    const play = document.getElementById('play');
    click('play');
    click('forward');
    click('forward');
    page.equal(page.screen, 'abc');
    page.equal(play.title, 'Pause');
    // Not to the change it has only just reached
    click('back');
    page.equal(page.screen, 'a');
    page.equal(play.title, 'Pause');
    click('play');
    page.equal(play.title, 'Play');
  },

  async 'replay: 100 ms is one change, however it is rounded'(page) {
    await replay(page, [[0, 'o', 'a'], [1, 'o', 'b'], [1.1, 'o', 'c'], [10, 'o', 'd'], [10.1, 'o', 'e'], [10.201, 'o', 'f']]);
    page.equal(page.screen, 'a');
    for (const screen of ['abc', 'abcde', 'abcdef']) {
      click('forward');
      page.equal(page.screen, screen);
    }
    for (const screen of ['abcde', 'abc', 'a', 'a']) {
      click('back');
      page.equal(page.screen, screen);
    }
  },

  async 'replay: steps past times that go backwards'(page) {
    await replay(page, [[10, 'o', 'a'], [9, 'o', 'b'], [20, 'o', 'c']]);
    click('forward');
    page.equal(page.screen, 'ab');
    click('forward');
    page.equal(page.screen, 'abc');
  },

  async 'replay: steps from inside a change'(page) {
    await replay(page);
    const position = document.getElementById('position');
    const drag = () => {
      position.value = 10.02;
      position.dispatchEvent(new Event('input'));
      page.equal(page.screen, 'ab');
    };
    drag();
    click('forward');
    page.equal(page.screen, 'abc');
    drag();
    click('back');
    page.equal(page.screen, 'a');
  },

  async 'replay: steps without any output'(page) {
    await replay(page, []);
    click('forward');
    page.equal(page.text('status'), '00:40 / 00:40');
    click('back');
    page.equal(page.text('status'), '00:00 / 00:40');
  },

  async 'replay: back at 16x skips the last 16 seconds'(page) {
    await replay(page);
    document.getElementById('speed').value = '16';
    click('forward');
    click('forward');
    click('forward');
    click('play');
    click('back');
    page.equal(page.screen, 'abc');
    click('back');
    page.equal(page.screen, '');
  },

  async 'replay: back reaches a change from exactly a second ago'(page) {
    await replay(page, [[1.2, 'o', 'a'], [17.2, 'o', 'b'], [30, 'o', 'c']]);
    document.getElementById('speed').value = '16';
    click('forward');
    click('forward');
    click('play');
    click('back');
    page.equal(page.screen, 'a');
  },

  async 'replay: fast forward shortens pauses, at any speed'(page) {
    const { pass, at } = await timed(page);
    click('fast-forward');
    pass(450);
    at('', '00:00');
    pass(50);
    at('a', '00:01');
    // The second part of the change follows in its own time
    pass(500);
    at('ab', '00:10');
    pass(100);
    at('abc', '00:10');
    document.getElementById('speed').value = '4';
    pass(400);
    at('abc', '00:11');
    pass(100);
    at('abcd', '00:30');
    // Nothing happens until the end either
    pass(500);
    at('abcd', '00:40');
    page.equal(document.getElementById('play').title, 'Play again');
  },

  async 'replay: the user sets the longest pause'(page) {
    const { pass, at } = await timed(page);
    const pause = document.getElementById('pause');
    pause.value = '2';
    click('forward');
    click('fast-forward');
    pass(1950);
    at('a', '00:02');
    // A step starts a new pause
    click('forward');
    pass(1900);
    at('abc', '00:11');
    pass(100);
    at('abcd', '00:30');
    click('back');
    pause.value = '';
    pass(500);
    at('abcd', '00:30');
  },

  async 'replay: plays backward from the end'(page) {
    const { pass, at } = await timed(page);
    click('backward');
    at('abcd', '00:40');
    pass(9900);
    at('abcd', '00:30');
    pass(200);
    at('abc', '00:29');
    pass(19800);
    at('abc', '00:10');
    pass(200);
    at('a', '00:09');
    pass(10000);
    at('', '00:00');
    page.equal(document.getElementById('play').title, 'Play');
  },

  async 'replay: fast backward shortens pauses'(page) {
    const { pass, at } = await timed(page);
    click('fast-backward');
    pass(450);
    at('abcd', '00:39');
    pass(100);
    at('abc', '00:29');
    pass(650);
    at('a', '00:09');
    pass(550);
    at('', '00:00');
    pass(500);
    at('', '00:00');
    page.equal(document.getElementById('play').title, 'Play');
  },

  async 'replay: steps while playing backward'(page) {
    const { pass, at } = await timed(page);
    click('backward');
    click('back');
    at('abc', '00:29');
    pass(1000);
    at('abc', '00:28');
    click('forward');
    at('abcd', '00:40');
    click('back');
    click('back');
    at('a', '00:09');
    pass(100);
    at('a', '00:09');
    click('forward');
    at('abc', '00:29');
    click('back');
    click('back');
    at('', '00:00');
  },

  async 'replay: backward shows each change at 16x'(page) {
    const { pass } = await timed(page, [[1, 'o', 'a'], [1.15, 'o', 'b'], [1.3, 'o', 'c']]);
    document.getElementById('speed').value = '16';
    const seen = new Set();
    click('backward');
    for (let i = 0; i < 100; i++) {
      pass(50);
      seen.add(page.screen);
    }
    page.equal([...seen].join(), 'abc,ab,a,');
    page.equal(document.querySelector('.active'), null);
  },

  async 'replay: back before the first change goes to the start'(page) {
    const { pass, at } = await timed(page, [[10, 'o', 'a']]);
    click('backward');
    click('back');
    at('', '00:09');
    pass(5000);
    at('', '00:04');
    click('back');
    at('', '00:00');
  },

  async 'replay: back without any output goes to the start'(page) {
    const { pass, at } = await timed(page, []);
    click('backward');
    pass(5000);
    click('back');
    at('', '00:00');
  },

  async 'replay: switches between ways of playing where it is'(page) {
    const { pass, at } = await timed(page);
    const active = () => [...document.querySelectorAll('.active')].map((b) => `${b.id} ${b.title}`).join();
    click('fast-forward');
    page.equal(active(), 'fast-forward Pause');
    pass(1200);
    at('abc', '00:10');
    // At normal speed, the pause isn't shortened any more
    click('play');
    page.equal(active(), 'play Pause');
    page.equal(document.getElementById('fast-forward').title, 'Fast forward: shortens pauses');
    pass(3000);
    at('abc', '00:13');
    click('fast-forward');
    pass(550);
    at('abcd', '00:30');
    click('backward');
    page.equal(active(), 'backward Pause');
    pass(2000);
    at('abc', '00:28');
    click('fast-backward');
    pass(700);
    at('a', '00:09');
    click('play');
    pass(1000);
    at('abc', '00:10');
    click('play');
    page.equal(active(), '');
    pass(5000);
    at('abc', '00:10');
  },

  async 'replay: steps keep the way of playing'(page) {
    const { pass, at } = await timed(page);
    const plays = (id) => page.equal(document.querySelector('.active')?.id, id);
    click('fast-forward');
    click('forward');
    click('forward');
    at('abc', '00:10');
    plays('fast-forward');
    click('back');
    at('a', '00:01');
    plays('fast-forward');
    pass(700);
    at('abc', '00:10');
    click('fast-backward');
    click('forward');
    at('abcd', '00:40');
    plays('fast-backward');
    click('back');
    at('abc', '00:29');
    plays('fast-backward');
    pass(700);
    at('a', '00:09');
  },

  async 'xterm: draws each change that is played backward'(page) {
    const part = 'x'.repeat(1000) + '\r\n';
    const large = Array.from({ length: 2000 }, (_, i) => [i / 100000, 'o', part]);
    const changes = Array.from({ length: 5 }, (_, i) => [1 + i, 'o', `\x1b[2J\x1b[H${i}`]);
    await replay(page, [...large, ...changes]);
    document.getElementById('pause').value = '0.02';
    const seen = new Set();
    page.terminal.onWriteParsed(() => {
      const { active } = page.terminal.buffer;
      seen.add(active.getLine(active.baseY).translateToString(true));
    });
    click('fast-backward');
    await page.until('the start', () => !document.querySelector('.active'));
    for (const i of [0, 1, 2, 3]) page.equal(seen.has(String(i)), true);
  },

  async 'xterm: back out of an incomplete control sequence'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'o', '\x1b[31'], [3, 'o', 'mD']]);
    click('forward');
    click('forward');
    await page.sleep(100);
    click('back');
    // The same text was there before
    await page.sleep(100);
    await line(page, 'ABC');
  },

  async 'xterm: back out of an incomplete title'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'o', '\x1b]0;foo'], [3, 'o', '\x07D']]);
    click('forward');
    click('forward');
    await page.sleep(100);
    click('back');
    // The same text was there before
    await page.sleep(100);
    await line(page, 'ABC');
    click('forward');
    click('forward');
    await line(page, 'ABCD');
  },

  async 'xterm: resizes between the output before and after'(page) {
    await replay(page, [[1, 'o', 'ABC'], [2, 'r', '100x30'], [2.01, 'o', 'D']]);
    click('forward');
    click('forward');
    await line(page, 'ABCD');
    page.equal(page.terminal.cols, 100);
    click('back');
    await line(page, 'ABC');
    page.equal(page.terminal.cols, 80);
  },

  async 'xterm: many quick steps do not pile up'(page) {
    const part = 'x'.repeat(1000) + '\r';
    const large = Array.from({ length: 1000 }, (_, i) => [1 + i / 100000, 'o', part]);
    await replay(page, [...large, [2, 'o', '\x1b[2J\x1b[HB'], [3, 'o', 'C']]);
    for (let i = 0; i < 30; i++) {
      click('forward');
      click('forward');
      click('forward');
      click('back');
    }
    await line(page, 'B');
    // Once in full, and the batch that was being drawn
    if (page.written > 2.5e6) throw new Error(`Wrote ${page.written}`);
  },
};
