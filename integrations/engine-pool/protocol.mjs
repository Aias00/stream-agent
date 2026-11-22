// Private supervisor control protocol. Never multiplex this with ACP task traffic.
import path from 'node:path';
import { Transform } from 'node:stream';
import { TextDecoder } from 'node:util';

export const CONTROL_LIMIT = 4096;
export const CONTROL_RESPONSE_LIMIT = 32768;
export const FRAME_LIMIT = 1024 * 1024;
export const QUEUE_LIMIT = 2 * FRAME_LIMIT;
export const GENERATION_MAX = 9223372036854775807n;
const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
export const isId = value => typeof value === 'string' && uuid.test(value);
export const isGeneration = value => typeof value === 'string'
  && /^[1-9][0-9]{0,18}$/.test(value) && BigInt(value) <= GENERATION_MAX;
export function fail(code) { throw new Error(code); }
export function socketPath(value) {
  if (!path.isAbsolute(value) || Buffer.byteLength(value) > 103 || value.includes('\0')) fail('SOCKET_PATH');
  return value;
}
export function decodeControl(bytes, maxSlots) {
  if (bytes.length > CONTROL_LIMIT) fail('CONTROL_LIMIT');
  let value;
  try { value = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)); }
  catch { fail('PROTOCOL'); }
  if (!value || typeof value !== 'object' || Array.isArray(value)) fail('PROTOCOL');
  const base = ['v', 'op', 'hostId', 'hostGeneration'];
  const lease = ['slot', 'leaseGeneration', 'runId', 'partition'];
  const keys = ['start', 'stop'].includes(value.op) ? [...base, ...lease] : base;
  if (Object.keys(value).sort().join() !== keys.sort().join() || value.v !== 1
    || !['start', 'stop', 'status', 'drain'].includes(value.op)
    || !isId(value.hostId) || !isGeneration(value.hostGeneration)) fail('PROTOCOL');
  if (keys.includes('slot') && (!Number.isInteger(value.slot) || value.slot < 0 || value.slot >= maxSlots
    || !isGeneration(value.leaseGeneration) || !isId(value.runId)
    || typeof value.partition !== 'string' || !/^[a-f0-9]{64}$/.test(value.partition))) fail('PROTOCOL');
  return value;
}

// Whole NDJSON frames, byte-preserving, with ordinary stream backpressure. No promise queue.
// A malicious producer cannot force a partial frame or unbounded allocation onto its peer.
export class AcpFrames extends Transform {
  constructor() {
    super({ readableHighWaterMark: 16384, writableHighWaterMark: 16384 });
    this.pending = Buffer.alloc(0);
    this.decoder = new TextDecoder('utf-8', { fatal: true });
  }
  _transform(chunk, encoding, done) {
    try {
      let rest = chunk;
      while (rest.length) {
        const at = rest.indexOf(10);
        const piece = at < 0 ? rest : rest.subarray(0, at);
        if (this.pending.length + piece.length > FRAME_LIMIT) fail('ACP_FRAME_LIMIT');
        this.pending = Buffer.concat([this.pending, piece]);
        if (at < 0) break;
        const text = this.decoder.decode(this.pending);
        let value;
        try { value = JSON.parse(text); } catch { fail('ACP_PROTOCOL'); }
        if (!value || typeof value !== 'object' || Array.isArray(value) || value.jsonrpc !== '2.0') fail('ACP_PROTOCOL');
        const frame = Buffer.concat([this.pending, Buffer.from('\n')]);
        this.pending = Buffer.alloc(0);
        if (this.readableLength + frame.length > QUEUE_LIMIT) fail('ACP_QUEUE_LIMIT');
        this.push(frame);
        rest = rest.subarray(at + 1);
      }
      done();
    } catch (error) { done(error); }
  }
  _flush(done) { done(this.pending.length ? new Error('ACP_TRUNCATED') : undefined); }
}
