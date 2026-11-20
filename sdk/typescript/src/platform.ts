import { StreamAgentClient } from './transport.js';
import { type BusinessIdentity, type JsonObject, StreamAgentError, taskIdentifier } from './protocol.js';
function uuid(value: string): string {
  if (!taskIdentifier(value)) throw new StreamAgentError('INVALID_REQUEST');
  return value;
}
function identifier(value: string, max: number): string {
  if (typeof value !== 'string' || !new RegExp(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,${max-1}}$`).test(value)) throw new StreamAgentError('INVALID_REQUEST');
  return value;
}
class PlatformGroup {
  protected readonly identity: BusinessIdentity;
  constructor(protected readonly http: StreamAgentClient, identity: BusinessIdentity) {
    this.identity = identity === null ? null : Object.freeze({...identity});
  }
  protected call(method: 'GET' | 'POST' | 'DELETE', path: string, body?: JsonObject, key?: string): Promise<JsonObject> {
    return this.http.platformRequest(method, path, this.identity, {body, idempotencyKey: key});
  }
}

/** Published ContextResources routes. JSON views preserve recovery/reconciliation evidence. */
export class ContextResources extends PlatformGroup {
  upload(body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/context-resources`, body, key);
  }
  get(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/context-resources/${uuid(id)}`, undefined, undefined);
  }
  content(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/context-resources/${uuid(id)}/content`, undefined, undefined);
  }
  release(id: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/context-resources/${uuid(id)}/release`, undefined, undefined);
  }
  delete(id: string): Promise<JsonObject> {
    return this.call('DELETE', `/api/v1/context-resources/${uuid(id)}`, undefined, undefined);
  }
  forget(id: string): Promise<JsonObject> {
    return this.call('DELETE', `/api/v1/context-resources/${uuid(id)}/history`, undefined, undefined);
  }
  usage(): Promise<JsonObject> {
    return this.call('GET', `/api/v1/context-resources/usage`, undefined, undefined);
  }
}

/** Published V2Tasks routes. JSON views preserve recovery/reconciliation evidence. */
export class V2Tasks extends PlatformGroup {
  capabilities(): Promise<JsonObject> {
    return this.call('GET', `/api/v2/capabilities`, undefined, undefined);
  }
  capability(id: string, version: string): Promise<JsonObject> {
    return this.call('GET', `/api/v2/capabilities/${identifier(id, 100)}?version=${identifier(version, 32)}`, undefined, undefined);
  }
  submit(body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v2/tasks`, body, key);
  }
  get(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v2/tasks/${uuid(id)}`, undefined, undefined);
  }
  execution(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v2/tasks/${uuid(id)}/execution`, undefined, undefined);
  }
  usage(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v2/tasks/${uuid(id)}/usage`, undefined, undefined);
  }
  result(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v2/tasks/${uuid(id)}/result`, undefined, undefined);
  }
  cancel(id: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v2/tasks/${uuid(id)}/cancel`, body, key);
  }
  events(id: string, cursor: string | null, signal: AbortSignal, preview = false, consumer?: string): Promise<Response> {
    return this.http.openV2Events(id, this.identity, cursor, signal, preview, consumer);
  }
}

/** Published WorkItems routes. JSON views preserve recovery/reconciliation evidence. */
export class WorkItems extends PlatformGroup {
  create(body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items`, body, key);
  }
  get(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/work-items/${uuid(id)}`, undefined, undefined);
  }
  input(id: string, input: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/work-items/${uuid(id)}/inputs/${uuid(input)}`, undefined, undefined);
  }
  append(id: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items/${uuid(id)}/inputs`, body, key);
  }
  execute(id: string, input: string, body: JsonObject): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items/${uuid(id)}/inputs/${uuid(input)}/execute`, body, undefined);
  }
  recovery(id: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items/${uuid(id)}/recovery`, body, key);
  }
  retry(id: string, input: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items/${uuid(id)}/inputs/${uuid(input)}/retry`, body, key);
  }
  transition(id: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/work-items/${uuid(id)}/transitions`, body, key);
  }
  list(cursor: string | null = null, limit = 50): Promise<JsonObject> {
    if (!Number.isInteger(limit) || limit < 1 || limit > 100) throw new StreamAgentError('INVALID_REQUEST');
    return this.call('GET', '/api/v1/work-items?' + (cursor === null ? '' : 'cursor=' + uuid(cursor) + '&') + 'limit=' + limit);
  }
}

/** Published TaskDeliveryTools routes. JSON views preserve recovery/reconciliation evidence. */
export class TaskDeliveryTools extends PlatformGroup {
  constructor(http: StreamAgentClient, identity: BusinessIdentity, private readonly protocol: 1 | 2 = 2) { super(http, identity); if (![1,2].includes(protocol)) throw new StreamAgentError('INVALID_REQUEST'); }
  prepare(task: string, body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v${this.protocol}/tasks/${uuid(task)}/delivery-tools`, body, key);
  }
  start(task: string, operation: string): Promise<JsonObject> {
    return this.call('POST', `/api/v${this.protocol}/tasks/${uuid(task)}/delivery-tools/${uuid(operation)}/start`, undefined, undefined);
  }
  receipt(task: string, operation: string, body: JsonObject): Promise<JsonObject> {
    return this.call('POST', `/api/v${this.protocol}/tasks/${uuid(task)}/delivery-tools/${uuid(operation)}/receipt`, body, undefined);
  }
  get(task: string, operation: string): Promise<JsonObject> {
    return this.call('GET', `/api/v${this.protocol}/tasks/${uuid(task)}/delivery-tools/${uuid(operation)}`, undefined, undefined);
  }
}

/** Published ApplicationConversations routes. JSON views preserve recovery/reconciliation evidence. */
export class ApplicationConversations extends PlatformGroup {
  constructor(http: StreamAgentClient, identity: BusinessIdentity) { super(http, identity); if (!identity?.tenant || !identity.subject) throw new StreamAgentError('INVALID_IDENTITY'); }
  create(body: JsonObject, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/conversations`, body, key);
  }
  get(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/conversations/${uuid(id)}`, undefined, undefined);
  }
  turn(id: string, body: JsonObject, key: string): Promise<JsonObject> {
    if (!body || typeof body.text !== 'string' || !body.text.trim() || body.text.length > 4000) throw new StreamAgentError('INVALID_REQUEST');
    return this.call('POST', `/api/v1/conversations/${uuid(id)}/turns`, body, key);
  }
  getTurn(id: string, turn: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/conversations/${uuid(id)}/turns/${uuid(turn)}`, undefined, undefined);
  }
  cancelTurn(id: string, turn: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/conversations/${uuid(id)}/turns/${uuid(turn)}/cancel`, undefined, undefined);
  }
  close(id: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/conversations/${uuid(id)}/close`, undefined, undefined);
  }
  input(id: string, input: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/conversations/${uuid(id)}/inputs/${uuid(input)}`, undefined, undefined);
  }
  submitInput(id: string, input: string, key: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/conversations/${uuid(id)}/inputs/${uuid(input)}/submit`, undefined, key);
  }
  deliveries(id: string): Promise<JsonObject> {
    return this.call('GET', `/api/v1/conversations/${uuid(id)}/deliveries`, undefined, undefined);
  }
  ack(id: string, delivery: string): Promise<JsonObject> {
    return this.call('POST', `/api/v1/conversations/${uuid(id)}/deliveries/${uuid(delivery)}/ack`, undefined, undefined);
  }
  events(id: string, cursor: string | null, signal: AbortSignal): Promise<Response> {
    return this.http.openConversationEvents(id, this.identity, cursor, signal);
  }
}
