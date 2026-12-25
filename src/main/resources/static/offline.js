// Starts a downloaded recording: its page has it in Base64.
import { byId, load, showError } from '/player.js';

const recorded = byId('recording');
try {
  const bytes = Uint8Array.from(atob(recorded.textContent), (c) => c.charCodeAt(0));
  const { problem, duration } = recorded.dataset;
  load(new TextDecoder().decode(bytes), { problem, durationMillis: Number(duration) });
} catch (error) {
  showError(`Can't play this recording: ${error.message}`);
}
