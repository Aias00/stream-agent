import { test } from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { openSocketRelay } from './socket-relay.mjs';

test('fixed Unix peer receives full request and returns full response after half-close', { timeout: 5000 }, async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'pi-relay-'));
  const socket = path.join(dir, 'model.sock');
  const upstream = net.createServer({ allowHalfOpen: true }, stream => {
    const chunks = [];
    stream.on('data', c => chunks.push(c));
    stream.on('end', () => stream.end(Buffer.concat(chunks)));
  });
  await new Promise(resolve => upstream.listen(socket, resolve));
  let relay;
  try {
    relay = await openSocketRelay(socket);
    const url = new URL(relay.baseUrl);
    const payload = Buffer.from('hello世界'.repeat(20000));
    const result = await new Promise((resolve, reject) => {
      const c = net.createConnection({ host: url.hostname, port: Number(url.port), allowHalfOpen: true });
      const chunks = [];
      c.on('error', reject); c.on('data', b => chunks.push(b));
      c.on('end', () => resolve(Buffer.concat(chunks)));
      c.on('connect', () => c.end(payload));
    });
    assert.deepEqual(result, payload);
    await relay.close();
    await relay.close();
  } finally {
    if (relay) await relay.close();
    await new Promise(resolve => upstream.close(resolve));
    await fs.rm(dir, { recursive: true });
  }
});

test('missing, relative and non-socket endpoints fail closed', async () => {
  await assert.rejects(openSocketRelay('relative'));
  await assert.rejects(openSocketRelay('/nonexistent-streamagent-model.sock'));
  await assert.rejects(openSocketRelay(import.meta.filename));
});
