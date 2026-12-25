// Starts a downloaded page: it has its recording in Base64, or none if it's only the player.
import { byId, load, showError, waitForFile } from '/player.js';

function start(recorded) {
  const bytes = Uint8Array.from(atob(recorded.textContent), (c) => c.charCodeAt(0));
  const { problem, duration } = recorded.dataset;
  load(new TextDecoder().decode(bytes), { problem, durationMillis: Number(duration) });
}

try {
  if (byId('recording')) start(byId('recording'));
  else waitForFile();
} catch (error) {
  showError(`Can't play this recording: ${error.message}`);
}
