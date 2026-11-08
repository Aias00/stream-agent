import { JsonObject, StreamAgentError } from './protocol.js';
export interface ClientObservation {
  observation_id: string;
  basis: 'request' | 'observation';
  mode: 'initial' | 'resumed' | 'replay';
  source: 'typescript-sdk' | 'java-sdk' | 'browser' | 'backend';
  outcome: 'completed' | 'task_failed' | 'task_cancelled' | 'observation_cancelled' | 'interrupted';
  first_content_ms: number | null;
  terminal_received_ms: number | null;
  business_commit_ms: number | null;
  elapsed_ms: number;
}
export interface ClientTimingOptions {
  /** performance.now() captured BEFORE submission in this same process; omit to measure subscription only. */
  requestStartedAt?: number;
  mode?: ClientObservation['mode'];
  onObservation?: (value: Readonly<ClientObservation>) => void;
  /** Best-effort, separately authenticated POST; never commits business data or advances a cursor. */
  report?: boolean;
}
/** No content or identifiers in dimensions. One independent tracker per observe invocation. */
export class ClientTiming {
  readonly #start: number;
  readonly #basis: ClientObservation['basis'];
  #first: number | null = null;
  #terminal: number | null = null;
  #commit: number | null = null;
  #ended = false;
  constructor(readonly options: ClientTimingOptions = {}, readonly mode: ClientObservation['mode'] = options.mode ?? 'initial', readonly clock: () => number = () => performance.now(), observedStart?: number) {
    const now = clock(); this.#start = options.requestStartedAt ?? observedStart ?? now;
    if (!Number.isFinite(this.#start) || this.#start > now || now - this.#start > 86400000 || !['initial','resumed','replay'].includes(mode)) throw new StreamAgentError('INVALID_CONFIGURATION');
    this.#basis = options.requestStartedAt === undefined ? 'observation' : 'request';
  }
  #elapsed(): number { return Math.min(86400000, Math.max(0, Math.round(this.clock() - this.#start))); }
  received(event: string, data: JsonObject) {
    if (this.#ended) return;
    if (event === 'task.preview' && typeof data.delta === 'string' && data.delta.length && this.#first === null) this.#first = this.#elapsed();
    if (['task.completed','task.failed','task.cancelled','task.expired'].includes(event) || event === 'task.snapshot' && typeof (data.task as JsonObject | undefined)?.status === 'string'
      && ['COMPLETED','FAILED','CANCELLED','EXPIRED'].includes((data.task as JsonObject).status as string)) this.#terminal ??= this.#elapsed();
  }
  committed(status: string) { if (this.#terminal !== null && ['COMPLETED','FAILED','CANCELLED','EXPIRED'].includes(status)) this.#commit ??= this.#elapsed(); }
  finish(status: string, cancelled = false): Readonly<ClientObservation> | undefined {
    if (this.#ended) return; this.#ended = true;
    const outcome: ClientObservation['outcome'] = status === 'COMPLETED' ? 'completed' : status === 'CANCELLED' ? 'task_cancelled'
      : ['FAILED','EXPIRED'].includes(status) ? 'task_failed' : cancelled ? 'observation_cancelled' : 'interrupted';
    return Object.freeze({ observation_id: crypto.randomUUID(), basis: this.#basis, mode: this.mode, source: 'typescript-sdk', outcome,
      first_content_ms: this.#first, terminal_received_ms: this.#terminal, business_commit_ms: this.#commit, elapsed_ms: Math.max(this.#elapsed(),this.#commit ?? 0,this.#terminal ?? 0,this.#first ?? 0) });
  }
}
