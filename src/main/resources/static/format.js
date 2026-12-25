// What the pages show the same way. Without imports: it's also in downloaded recordings (download.js).

export const formatDuration = (millis) => {
  const seconds = Math.floor(millis / 1000);
  const parts = [Math.floor(seconds / 60) % 60, seconds % 60].map((n) => String(n).padStart(2, '0'));
  const hours = Math.floor(seconds / 3600);
  return (hours ? `${hours}:` : '') + parts.join(':');
};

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
