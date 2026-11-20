import net from 'node:net';
import path from 'node:path';
import fs from 'node:fs/promises';
import { peerStatusObserver } from './peer-status.mjs';

// This endpoint has one fixed Unix peer. It cannot select a URL, resolve DNS or dial TCP.
export async function openSocketRelay(socketPath, onStatus) {
  if (!path.isAbsolute(socketPath) || !(await fs.lstat(socketPath)).isSocket()) {
    throw new Error('A mounted Unix socket is required');
  }
  const peers = new Set();
  let closing = false;
  let connections = 0;
  const server = net.createServer({ allowHalfOpen: true }, incoming => {
    if (closing || connections >= 4) { incoming.destroy(); return; }
    connections++;
    const outgoing = net.createConnection({ path: socketPath, allowHalfOpen: true });
    if (onStatus) outgoing.on('data', peerStatusObserver(onStatus));
    peers.add(incoming); peers.add(outgoing);
    let released = false;
    const release = () => {
      incoming.destroy(); outgoing.destroy();
      peers.delete(incoming); peers.delete(outgoing);
      if (!released) { released = true; connections--; }
    };
    incoming.on('error', release); outgoing.on('error', release);
    // Normal half-closes still allow a complete response before both sides close.
    incoming.on('close', release); outgoing.on('close', release);
    const startup = setTimeout(release, 3000);
    startup.unref();
    outgoing.once('connect', () => clearTimeout(startup));
    outgoing.once('close', () => clearTimeout(startup));
    incoming.pipe(outgoing); outgoing.pipe(incoming);
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  return {
    baseUrl: `http://127.0.0.1:${server.address().port}`,
    close: async () => {
      closing = true;
      for (const peer of peers) peer.destroy();
      if (server.listening) await new Promise(resolve => server.close(resolve));
    },
  };
}
