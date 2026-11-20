import { platformRoute } from './platform-routes.js';
import { capacityFeedback, validateCapacity, type ExecutionCapacity } from './capacity.js';
import type { ClientObservation } from './telemetry.js';
import {validateConversation, validateConversationTurn, type ConversationReceipt, type ConversationTurnReceipt} from './conversations.js';
import { BusinessIdentity, CreateTaskRequest, cursorSequence, identityHeaders, JsonObject, object, sameJson, parseJson, StreamAgentError,
  TaskBinding, TaskReceipt, taskIdentifier, validateBinding, validateResult, validateTask } from './protocol.js';

export interface ClientOptions {
  origin: string;
  apiKey: string;
  allowInsecureLoopback?: boolean;
  requestTimeoutMs?: number;
  totalRequestTimeoutMs?: number;
  maxResponseBytes?: number;
  maxRequestBytes?: number;
  maxAttempts?: number;
  maxStreamDurationMs?: number;
  /** Injection for isolated tests; never sourced from a task/model. */
  fetch?: typeof fetch;
}
export interface RequestOptions { body?: unknown; idempotencyKey?: string; signal?: AbortSignal }
export function bounded(value: number | undefined, fallback: number, ceiling: number): number {
  const result = value ?? fallback;
  if (!Number.isSafeInteger(result) || result < 1 || result > ceiling) throw new StreamAgentError('INVALID_CONFIGURATION');
  return result;
}
export function requireActive(signal?: AbortSignal): void {
  if (signal?.aborted) throw new StreamAgentError('OBSERVATION_CANCELLED');
}
export async function pause(ms: number, signal: AbortSignal): Promise<void> {
  requireActive(signal);
  await new Promise<void>((resolve, reject) => {
    const aborted = () => { clearTimeout(timer); signal.removeEventListener('abort', aborted); reject(new StreamAgentError('OBSERVATION_CANCELLED')); };
    const timer = setTimeout(() => { signal.removeEventListener('abort', aborted); resolve(); }, ms);
    signal.addEventListener('abort', aborted, { once: true });
  });
}
export function normalizeOrigin(value: string, allowInsecureLoopback = false): string {
  if (typeof value !== 'string' || /[\x00-\x20\x7f]/.test(value) || !/^https?:\/\/[^/?#\\]+\/?$/i.test(value)) throw new StreamAgentError('INVALID_CONFIGURATION');
  let url: URL;
  try { url = new URL(value); } catch { throw new StreamAgentError('INVALID_CONFIGURATION'); }
  if (url.username || url.password || url.search || url.hash || url.pathname !== '/'
    || !(url.protocol === 'https:' || (allowInsecureLoopback && url.protocol === 'http:'
      && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname)))) throw new StreamAgentError('INVALID_CONFIGURATION');
  return url.origin;
}
export class StreamAgentClient {
  readonly origin: string;
  readonly #key: string;
  readonly #fetch: typeof fetch;
  readonly #requestTimeout: number;
  readonly #totalTimeout: number;
  readonly #maxResponseBytes: number;
  readonly #maxRequestBytes: number;
  readonly #attempts: number;
  readonly #streamDuration: number;
  constructor(options: ClientOptions) {
    const origin = normalizeOrigin(options.origin, options.allowInsecureLoopback);
    if (typeof options.apiKey !== 'string' || !options.apiKey || options.apiKey.length > 8192 || /[^\x21-\x7e]/.test(options.apiKey)) throw new StreamAgentError('INVALID_CONFIGURATION');
    this.origin = origin;
    this.#key = options.apiKey;
    this.#fetch = options.fetch ?? globalThis.fetch;
    this.#requestTimeout = bounded(options.requestTimeoutMs, 15000, 300000);
    this.#totalTimeout = bounded(options.totalRequestTimeoutMs, 60000, 600000);
    this.#maxResponseBytes = bounded(options.maxResponseBytes, 131072, 8 * 1024 * 1024);
    this.#maxRequestBytes = bounded(options.maxRequestBytes, 1048576, 1048576);
    this.#attempts = bounded(options.maxAttempts, 3, 5);
    this.#streamDuration = bounded(options.maxStreamDurationMs, 180000, 600000);
  }
  #headers(identity: BusinessIdentity, accept: string): Record<string, string> {
    return { 'X-API-Key': this.#key, ...identityHeaders(identity), Accept: accept };
  }
  /** V1 locally constructed paths only; not a general authenticated HTTP proxy. */
  async recordObservation(binding: TaskBinding, identity: BusinessIdentity, observation: Readonly<ClientObservation>): Promise<unknown> {
    validateBinding(binding);
    if (!binding.taskId) throw new StreamAgentError('INVALID_STATE');
    return this.requestJson('/api/v1/tasks/' + binding.taskId + '/observations', identity, { body: observation, idempotencyKey: observation.observation_id });
  }
  /** Rules choose authorized v3 capabilities. The ordinary v1 request allowlist stays unchanged. */
  async previewRoute(request: import('./routing.js').RouteRequest, identity: BusinessIdentity, signal?: AbortSignal): Promise<import('./routing.js').RouteEvaluation> {
    const {validateRouteEvaluation}=await import('./routing.js');
    return validateRouteEvaluation(await this.#json('/api/v3/routes/preview',identity,{body:request,signal},false,false,undefined,true));
  }
  async dispatchRoute(request: import('./routing.js').RouteRequest, identity: BusinessIdentity, idempotencyKey: string, signal?: AbortSignal): Promise<import('./routing.js').RouteReceipt> {
    const {validateRouteReceipt}=await import('./routing.js');
    return validateRouteReceipt(await this.#json('/api/v3/routes/dispatch',identity,{body:request,idempotencyKey,signal},false,false,undefined,true));
  }
  async routeDecision(id: string, identity: BusinessIdentity, signal?: AbortSignal): Promise<import('./routing.js').RouteReceipt> {
    if(!taskIdentifier(id))throw new StreamAgentError('INVALID_REQUEST');
    const {validateRouteReceipt}=await import('./routing.js');
    const result=validateRouteReceipt(await this.#json('/api/v3/routes/decisions/'+id,identity,{signal},false,false,undefined,true));
    if(result.id!==id)throw new StreamAgentError('INVALID_RESPONSE');return result;
  }
  async capacity(identity: BusinessIdentity, signal?: AbortSignal): Promise<ExecutionCapacity> {
    return validateCapacity(await this.#json('/api/v1/capacity',identity,{signal},false));
  }
  async requestJson(path: string, identity: BusinessIdentity, options: RequestOptions = {}): Promise<unknown> {
    return this.#json(path, identity, options, false);
  }
  async #json(path: string, identity: BusinessIdentity, options: RequestOptions, cancel: boolean, conversation = false, conversationMethod?: 'GET' | 'POST' | 'PUT' | 'DELETE', routing=false, platform=false): Promise<unknown> {
    const parts = path.split('/');
    const capacity=path==='/api/v1/capacity';
    if(capacity && (cancel || options.body!==undefined || options.idempotencyKey!==undefined))throw new StreamAgentError('INVALID_REQUEST');
    const valid = cancel ? parts.length === 6 && parts[5] === 'cancel'
      : path === '/api/v1/tasks' || (parts.length === 5 || (parts.length === 6 && ['result','usage','observations','execution'].includes(parts[5]!)));
    if(parts[5]==='execution' && (options.body!==undefined || options.idempotencyKey!==undefined))throw new StreamAgentError('INVALID_REQUEST');
    if (platform) {
      platformRoute(conversationMethod!, path, options);
    } else if (conversation) {
      const uuid = '[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}';
      const child = `/api/v1/conversations/${uuid}`;
      const method = conversationMethod ?? (options.body === undefined && !cancel ? 'GET' : 'POST');
      const routes: Record<string, RegExp[]> = {
        GET: [new RegExp(`^${child}$`), new RegExp(`^${child}/(?:turns|inputs|operations|reminders)/${uuid}$`), new RegExp(`^${child}/(?:user-memory|deliveries)$`), new RegExp(`^${child}/user-memory/[A-Za-z0-9][A-Za-z0-9_.-]{0,79}$`)],
        POST: [/^\/api\/v1\/conversations$/, new RegExp(`^${child}/(?:turns|close|operations|reminders)$`), new RegExp(`^${child}/(?:turns|reminders)/${uuid}/cancel$`), new RegExp(`^${child}/deliveries/${uuid}/ack$`), new RegExp(`^${child}/inputs/${uuid}/submit$`)],
        PUT: [new RegExp(`^${child}/user-memory/[A-Za-z0-9][A-Za-z0-9_.-]{0,79}$`)],
        DELETE: [new RegExp(`^${child}/user-memory/[A-Za-z0-9][A-Za-z0-9_.-]{0,79}\\?expected_version=(?:0|[1-9][0-9]{0,15})$`)]
      };
      if (!routes[method]?.some(rule => rule.test(path)) || (options.body !== undefined && !['POST', 'PUT'].includes(method)))
        throw new StreamAgentError('INVALID_REQUEST');
      if (!identity?.tenant || !identity.subject) throw new StreamAgentError('INVALID_IDENTITY');
    } else if (routing) {
      const routeRead=/^\/api\/v3\/routes\/decisions\/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(path);
      if (!(routeRead && options.body===undefined && options.idempotencyKey===undefined || ['/api/v3/routes/preview','/api/v3/routes/dispatch'].includes(path) && object(options.body))) throw new StreamAgentError('INVALID_REQUEST');
    } else if (!capacity && (!valid || parts.slice(0, 4).join('/') !== '/api/v1/tasks'
      || (parts.length > 4 && !taskIdentifier(parts[4]))
      || (options.body !== undefined && path !== '/api/v1/tasks' && parts[5] !== 'observations'))) throw new StreamAgentError('INVALID_REQUEST');
    const headers = this.#headers(identity, 'application/json');
    let payload: string | undefined;
    if (options.body !== undefined) {
      if (!platform && !(routing && path==='/api/v3/routes/preview' && options.idempotencyKey===undefined) && (!options.idempotencyKey || !/^[A-Za-z0-9_.:-]{1,128}$/.test(options.idempotencyKey))) throw new StreamAgentError('INVALID_REQUEST');
      try { payload = JSON.stringify(options.body); } catch { throw new StreamAgentError('INVALID_REQUEST'); }
      if (payload === undefined || Buffer.byteLength(payload) > this.#maxRequestBytes) throw new StreamAgentError('INVALID_REQUEST');
      headers['Content-Type'] = 'application/json';
      if(options.idempotencyKey!==undefined)headers['Idempotency-Key'] = options.idempotencyKey;
    } else if (options.idempotencyKey !== undefined) {
      if (!platform && (!conversation || conversationMethod !== 'POST' || !/^\/api\/v1\/conversations\/[a-f0-9-]{36}\/inputs\/[a-f0-9-]{36}\/submit$/.test(path) || !/^[A-Za-z0-9_.:-]{1,128}$/.test(options.idempotencyKey))) throw new StreamAgentError('INVALID_REQUEST');
      if(options.idempotencyKey!==undefined)headers['Idempotency-Key'] = options.idempotencyKey;
    }
    requireActive(options.signal);
    const total = AbortSignal.timeout(this.#totalTimeout);
    const cancellation = options.signal ? AbortSignal.any([options.signal, total]) : total;
    const wait = async (ms: number) => {
      try { await pause(ms, cancellation); }
      catch { requireActive(options.signal); throw new StreamAgentError('TIMEOUT', true); }
    };
    const attempts = platform && conversationMethod === 'POST' && !options.idempotencyKey ? 1 : this.#attempts;
    for (let attempt = 0; attempt < attempts; attempt++) {
      requireActive(options.signal);
      if (total.aborted) throw new StreamAgentError('TIMEOUT', true);
      const signal = AbortSignal.any([cancellation, AbortSignal.timeout(this.#requestTimeout)]);
      let response: Response | undefined;
      try {
        response = await this.#fetch(this.origin + path, { method: conversationMethod ?? (payload === undefined && !cancel ? 'GET' : 'POST'),
          headers, body: payload, signal, redirect: 'error' });
        if (!response.ok) {
          const feedback=await capacityFeedback(response);
          if (feedback.retryable && attempt + 1 < attempts && feedback.retryAfterMs<=5000) {
            await wait(feedback.retryAfterMs);continue;
          }
          throw new StreamAgentError('HTTP_ERROR',feedback.retryable,response.status,feedback.retryAfterMs,feedback.reason);
        }
        if (response.headers.get('content-type')?.split(';', 1)[0].trim().toLowerCase() !== 'application/json') throw new StreamAgentError('INVALID_JSON');
        const reader = response.body?.getReader();
        if (!reader) throw new StreamAgentError('INVALID_JSON');
        const chunks: Uint8Array[] = [];
        let count = 0;
        try {
          for (;;) {
            const item = await reader.read();
            if (item.done) break;
            count += item.value.byteLength;
            if (count > this.#maxResponseBytes) throw new StreamAgentError('RESPONSE_TOO_LARGE');
            chunks.push(item.value);
          }
        } finally { await reader.cancel().catch(() => {}); }
        requireActive(options.signal);
        let text: string;
        try { text = new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)); }
        catch { throw new StreamAgentError('INVALID_UTF8'); }
        return parseJson(text);
      } catch (error) {
        if (response?.body && !response.body.locked) await response.body.cancel().catch(() => {});
        requireActive(options.signal);
        if (total.aborted) throw new StreamAgentError('TIMEOUT', true);
        if (error instanceof StreamAgentError) throw error;
        if (attempt + 1 === attempts) throw new StreamAgentError('TRANSPORT_INTERRUPTED', true);
        // Unknown POST outcomes always replay the exact captured bytes and original key.
        await wait(500 * (attempt + 1));
      }
    }
    throw new StreamAgentError('TRANSPORT_INTERRUPTED', true);
  }
  /** Explicit published platform routes, using the same bounded authenticated transport. */
  async platformRequest(method: 'GET' | 'POST' | 'DELETE', path: string, identity: BusinessIdentity, options: RequestOptions = {}): Promise<JsonObject> {
    if (path.startsWith('/api/v1/conversations') && (!identity?.tenant || !identity.subject)) throw new StreamAgentError('INVALID_IDENTITY');
    const value = await this.#json(path, identity, options, false, false, method, false, true);
    if (!object(value)) throw new StreamAgentError('INVALID_RESPONSE');
    return value as JsonObject;
  }
  async openV2Events(id: string, identity: BusinessIdentity, cursor: string | null, signal: AbortSignal, preview = false, consumer?: string): Promise<Response> {
    if (typeof preview !== 'boolean' || (consumer !== undefined && !/^[a-z0-9][a-z0-9_-]{0,63}$/.test(consumer))) throw new StreamAgentError('INVALID_REQUEST');
    const query = new URLSearchParams({preview: String(preview)});
    if (consumer !== undefined) query.set('consumer', consumer);
    return this.#events(id, identity, cursor, signal, '/api/v2/tasks/' + id + '/events?' + query);
  }
  async createTask(request: CreateTaskRequest, binding: TaskBinding, identity: BusinessIdentity,
    idempotencyKey: string, signal?: AbortSignal): Promise<TaskReceipt> {
    validateBinding(binding);
    if (!object(request) || !object(request.input) || request.capability_id !== binding.capabilityId || request.capability_version !== binding.capabilityVersion
      || (binding.businessReference !== undefined && !sameJson(request.business_reference, binding.businessReference))) throw new StreamAgentError('INVALID_REQUEST');
    return validateTask(await this.requestJson('/api/v1/tasks', identity, { body: request, idempotencyKey, signal }), binding);
  }
  async getTask(binding: TaskBinding, identity: BusinessIdentity, signal?: AbortSignal): Promise<TaskReceipt> {
    if (!taskIdentifier(binding.taskId)) throw new StreamAgentError('INVALID_STATE');
    return validateTask(await this.requestJson('/api/v1/tasks/' + binding.taskId, identity, { signal }), binding);
  }
  /** Durable server evidence; never model/client TTFT inferred from server timestamps. */
  async getExecution(binding: TaskBinding, identity: BusinessIdentity, signal?: AbortSignal): Promise<JsonObject> {
    validateBinding(binding);
    if(!taskIdentifier(binding.taskId))throw new StreamAgentError('INVALID_STATE');
    const value=await this.requestJson('/api/v1/tasks/'+binding.taskId+'/execution',identity,{signal});
    if(!object(value) || value.task_id!==binding.taskId || value.capability_id!==binding.capabilityId || value.capability_version!==binding.capabilityVersion || value.source!=='durable_database' || !object(value.timing) || !object(value.usage))throw new StreamAgentError('INVALID_TASK');
    return value as JsonObject;
  }
  async getResult<T = JsonObject>(binding: TaskBinding, identity: BusinessIdentity,
    decode?: (data: JsonObject) => T, signal?: AbortSignal) {
    if (!taskIdentifier(binding.taskId)) throw new StreamAgentError('INVALID_STATE');
    return validateResult(await this.requestJson('/api/v1/tasks/' + binding.taskId + '/result', identity, { signal }), binding, decode);
  }
  /** Explicit remote cancellation. Local abort/close never invokes this method. */
  async cancelTask(binding: TaskBinding, identity: BusinessIdentity, signal?: AbortSignal): Promise<TaskReceipt> {
    validateBinding(binding);
    if (!taskIdentifier(binding.taskId)) throw new StreamAgentError('INVALID_STATE');
    return validateTask(await this.#json('/api/v1/tasks/' + binding.taskId + '/cancel', identity, { signal }, true), binding);
  }
  /** Separate zero-trust conversation path family; never broadens the Task proxy allowlist. */
  /** Bounded extension transport; limited to the published conversation route family. */
  async conversationRequest(method: 'GET' | 'POST' | 'PUT' | 'DELETE', path: string, identity: BusinessIdentity, options: RequestOptions = {}): Promise<unknown> {
    return this.#json(path, identity, options, method === 'POST', true, method);
  }
  async createConversation(capabilityId: string, version: string, identity: BusinessIdentity, idempotencyKey: string, signal?: AbortSignal): Promise<ConversationReceipt> {
    if (!/^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$/.test(capabilityId) || !/^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$/.test(version)) throw new StreamAgentError('INVALID_REQUEST');
    return validateConversation(await this.#json('/api/v1/conversations', identity, {body: {capability_id: capabilityId, capability_version: version}, idempotencyKey, signal}, false, true), undefined, capabilityId, version);
  }
  async getConversation(id: string, identity: BusinessIdentity, signal?: AbortSignal): Promise<ConversationReceipt> {
    return validateConversation(await this.#json('/api/v1/conversations/' + id, identity, {signal}, false, true), id);
  }
  async submitConversationTurn(id: string, text: string, identity: BusinessIdentity, idempotencyKey: string, signal?: AbortSignal): Promise<ConversationTurnReceipt> {
    if (typeof text !== 'string' || !text.trim() || text.length > 4000) throw new StreamAgentError('INVALID_REQUEST');
    return validateConversationTurn(await this.#json('/api/v1/conversations/' + id + '/turns', identity, {body: {text}, idempotencyKey, signal}, false, true));
  }
  /** Retry an already persisted ASR final; never resends audio to the recognition provider. */
  async submitConversationInput(id: string, input: string, identity: BusinessIdentity, idempotencyKey: string, signal?: AbortSignal): Promise<ConversationTurnReceipt> {
    return validateConversationTurn(await this.conversationRequest('POST', `/api/v1/conversations/${id}/inputs/${input}/submit`, identity, {idempotencyKey, signal}));
  }
  async getConversationTurn(id: string, turn: string, identity: BusinessIdentity, signal?: AbortSignal): Promise<unknown> {
    return this.#json('/api/v1/conversations/' + id + '/turns/' + turn, identity, {signal}, false, true);
  }
  async cancelConversationTurn(id: string, turn: string, identity: BusinessIdentity, signal?: AbortSignal): Promise<unknown> {
    return this.#json('/api/v1/conversations/' + id + '/turns/' + turn + '/cancel', identity, {signal}, true, true);
  }
  async closeConversation(id: string, identity: BusinessIdentity, signal?: AbortSignal): Promise<ConversationReceipt> {
    return validateConversation(await this.#json('/api/v1/conversations/' + id + '/close', identity, {signal}, true, true), id);
  }
  async openConversationEvents(id: string, identity: BusinessIdentity, cursor: string | null | undefined, signal: AbortSignal): Promise<Response> {
    if (!identity?.tenant || !identity.subject) throw new StreamAgentError('INVALID_IDENTITY');
    return this.#events(id, identity, cursor, signal, '/api/v1/conversations/' + id + '/events');
  }
  /** Observation only. Closing this response never sends a task cancellation. */
  async openEvents(taskId: string, identity: BusinessIdentity, cursor: string | null | undefined,
    signal: AbortSignal): Promise<Response> {
    return this.#events(taskId, identity, cursor, signal, '/api/v1/tasks/' + taskId + '/events?preview=true');
  }
  async #events(taskId: string, identity: BusinessIdentity, cursor: string | null | undefined, signal: AbortSignal, path: string): Promise<Response> {
    if (!taskIdentifier(taskId)) throw new StreamAgentError('INVALID_STATE');
    cursorSequence(taskId, cursor);
    requireActive(signal);
    const headers = this.#headers(identity, 'text/event-stream');
    if (cursor) headers['Last-Event-ID'] = cursor;
    let response: Response;
    const handshake = new AbortController();
    const deadline = setTimeout(() => handshake.abort(), this.#requestTimeout);
    deadline.unref();
    const lifetime = AbortSignal.timeout(this.#streamDuration);
    const boundedSignal = AbortSignal.any([signal, handshake.signal, lifetime]);
    try { response = await this.#fetch(this.origin + path,
      { headers, signal: boundedSignal, redirect: 'error' }); }
    catch { requireActive(signal); throw new StreamAgentError(handshake.signal.aborted || lifetime.aborted ? 'TIMEOUT' : 'TRANSPORT_INTERRUPTED', true); }
    finally { clearTimeout(deadline); }
    if (!response.ok) {
      await response.body?.cancel().catch(() => {});
      if (response.status === 410) throw new StreamAgentError('HISTORY_UNAVAILABLE', true, 410);
      throw new StreamAgentError('HTTP_ERROR', [429, 502, 503, 504].includes(response.status), response.status);
    }
    if (response.headers.get('content-type')?.split(';', 1)[0].trim().toLowerCase() !== 'text/event-stream' || !response.body) {
      await response.body?.cancel().catch(() => {});
      throw new StreamAgentError('INVALID_EVENT');
    }
    return response;
  }
}
