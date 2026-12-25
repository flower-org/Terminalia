// The player: with a recording at /recordings/{id}, or at /replay.html with a file from the user's disk.
import { call, get } from '/api.js';
import { downloadMenu, savePlayerButton } from '/download.js';
import { recordingProblem } from '/format.js';
import { byId, load, openFile, showError, waitForFile } from '/player.js';

/** The file for this tab, which the user chose on the start page. Undefined if that's closed or has been reloaded. */
function chosenFile() {
  try {
    return window.opener?.openedFiles?.get(window.location.hash)?.file;
  } catch {
    // It has another site's page by now
    return undefined;
  }
}

async function play(id) {
  const recording = await get(`/recordings/${id}`);
  const content = await (await call('GET', `/recordings/${id}/content`)).text();
  // Unless the user has opened a file meanwhile
  if (byId('download')) load(content, { problem: recordingProblem(recording), durationMillis: recording.durationMillis });
  get('/me').then(
    (me) => {
      // Gone if the user has opened a file
      const place = byId('download');
      if (!place || !me.downloadRecordings) return;
      place.append(downloadMenu(recording));
      place.hidden = false;
    },
    (error) => showError(error.message),
  );
}

if (window.location.pathname === '/replay.html') {
  waitForFile();
  byId('open').after(savePlayerButton());
  const file = chosenFile();
  if (file) await openFile(file);
} else {
  try {
    await play(window.location.pathname.split('/').pop());
  } catch (error) {
    byId('status').textContent = error.message;
  }
}
