import { call, get } from '/api.js';
import { downloadMenu } from '/download.js';
import { recordingProblem } from '/format.js';
import { byId, load, showError } from '/player.js';

try {
  const id = window.location.pathname.split('/').pop();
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
} catch (error) {
  byId('status').textContent = error.message;
}
