const CHUNK = 16 * 1024;
/** How much input the gateway lets be on its way to the tool, from all connections together. */
export const WINDOW = 256 * 1024;

/** Sends input only as fast as the tool reads it: the rest waits here, so that a large paste isn't lost. */
export class InputSender {
  #send;
  #queue = [];
  #waiting = 0;
  #room = 0;
  /** Whether this connection has sent anything since the gateway last had nothing outstanding. */
  #unconfirmed = false;
  #paused = false;

  constructor(send) {
    this.#send = send;
  }

  /** How many bytes wait here. */
  get waiting() {
    return this.#waiting;
  }

  /** Whether everything has reached the tool, as far as the gateway has said. */
  get isDone() {
    return this.#waiting === 0 && !this.#unconfirmed;
  }

  add(bytes) {
    if (bytes.length === 0) return;
    this.#queue.push(bytes);
    this.#waiting += bytes.length;
    this.#pump();
  }

  /** The gateway has room for that many bytes more. A new connection has none until it says so. */
  allow(count) {
    this.#room += count;
    if (this.#room >= WINDOW) this.#unconfirmed = false;
    this.#pump();
  }

  /** Sends nothing more until it's resumed, whatever there's room for. What waits here is kept. */
  pause() {
    this.#paused = true;
  }

  resume() {
    this.#paused = false;
    this.#pump();
  }

  /** For a new connection: drops what's waiting. */
  reset() {
    this.#queue = [];
    this.#waiting = 0;
    this.#room = 0;
    this.#unconfirmed = false;
  }

  #pump() {
    while (!this.#paused && this.#queue.length > 0 && this.#room > 0) {
      const first = this.#queue[0];
      const length = Math.min(first.length, CHUNK, this.#room);
      this.#send(first.subarray(0, length));
      this.#room -= length;
      this.#unconfirmed = true;
      this.#waiting -= length;
      if (length === first.length) this.#queue.shift();
      else this.#queue[0] = first.subarray(length);
    }
  }
}
