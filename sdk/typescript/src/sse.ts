import { SseFrame, StreamAgentError } from './protocol.js';
import { bounded } from './transport.js';
export interface StreamLimits { maxFrameBytes?: number; maxStreamBytes?: number; maxFrames?: number }
/** Strict incremental UTF-8; complete frames only, with byte (not UTF-16) budgets. */
export class SseDecoder {
  readonly #decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
  readonly #maxFrame: number;
  readonly #maxStream: number;
  readonly #maxFrames: number;
  #bytes = 0;
  #frameBytes = 0;
  #frames = 0;
  #line = '';
  #data: string[] = [];
  #event = 'message';
  #id: string | undefined;
  #cr = false;
  #first = true;
  #finished = false;
  constructor(limits: StreamLimits = {}) {
    this.#maxFrame = bounded(limits.maxFrameBytes, 131072, 1024 * 1024);
    this.#maxStream = bounded(limits.maxStreamBytes, 8 * 1024 * 1024, 64 * 1024 * 1024);
    this.#maxFrames = bounded(limits.maxFrames, 8192, 65536);
  }
  push(bytes: Uint8Array): SseFrame[] {
    if (this.#finished) throw new StreamAgentError('INVALID_STATE');
    this.#bytes += bytes.byteLength;
    if (this.#bytes > this.#maxStream) throw new StreamAgentError('STREAM_LIMIT');
    let text: string;
    try { text = this.#decoder.decode(bytes, { stream: true }); }
    catch { throw new StreamAgentError('INVALID_UTF8'); }
    return this.#consume(text);
  }
  finish(): SseFrame[] {
    if (this.#finished) return [];
    this.#finished = true;
    let text: string;
    try { text = this.#decoder.decode(); }
    catch { throw new StreamAgentError('INVALID_UTF8'); }
    const frames = this.#consume(text);
    if (this.#cr) { this.#cr = false; this.#endLine(frames); }
    // A final line/data block without the event delimiter is intentionally discarded.
    return frames;
  }
  #consume(text: string): SseFrame[] {
    const frames: SseFrame[] = [];
    for (const char of text) {
      if (this.#first) { this.#first = false; if (char === '\uFEFF') continue; }
      if (this.#cr) {
        this.#cr = false;
        if (char === '\n') {
          this.#count(1); this.#endLine(frames); continue;
        }
        this.#endLine(frames);
      }
      this.#count(Buffer.byteLength(char));
      if (char === '\r') this.#cr = true;
      else if (char === '\n') this.#endLine(frames);
      else this.#line += char;
    }
    return frames;
  }
  #count(bytes: number) {
    this.#frameBytes += bytes;
    if (this.#frameBytes > this.#maxFrame) throw new StreamAgentError('FRAME_TOO_LARGE');
  }
  #endLine(frames: SseFrame[]) {
    const line = this.#line; this.#line = '';
    if (!line) {
      if (this.#data.length) {
        if (++this.#frames > this.#maxFrames) throw new StreamAgentError('STREAM_LIMIT');
        frames.push({ event: this.#event, ...(this.#id === undefined ? {} : { id: this.#id }), data: this.#data.join('\n') });
      }
      this.#event = 'message'; this.#id = undefined; this.#data = []; this.#frameBytes = 0;
    } else if (!line.startsWith(':')) {
      const at = line.indexOf(':');
      const field = at < 0 ? line : line.slice(0, at);
      const value = at < 0 ? '' : line.slice(at + 1).replace(/^ /, '');
      if (field === 'event') this.#event = value;
      else if (field === 'id' && !value.includes('\0')) this.#id = value;
      else if (field === 'data') this.#data.push(value);
    }
  }
}
