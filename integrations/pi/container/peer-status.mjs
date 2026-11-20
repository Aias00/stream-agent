// Observe only the first HTTP status line on a relay connection. Never retain headers/body.
// Keep-alive later responses are deliberately not inferred without a full HTTP parser.
export function peerStatusObserver(publish) {
  let prefix = '';
  let done = false;
  return bytes => {
    if (done) return;
    for (const byte of bytes) {
      if (prefix.length >= 32) { done = true; prefix = ''; return; }
      if (byte === 10) {
        done = true;
        const match = /^HTTP\/1\.[01] ([1-5][0-9]{2})(?: |\r)/.exec(prefix);
        prefix = '';
        if (match) {
          try { publish({ type: 'streamagent_transport_status', peer: 'model_bridge',
            status: Number(match[1]) }); } catch { /* diagnostics cannot break transport */ }
        }
        return;
      }
      prefix += String.fromCharCode(byte);
    }
  };
}
