import { object, StreamAgentError } from './protocol.js';
import type { RequestOptions } from './transport.js';
// Every route is checked together with its verb and body/key requirements.
const routes: ReadonlyArray<readonly [string, RegExp, boolean, boolean]> = [
  ['POST', new RegExp("^/api/v1/context\\-resources$"), true, true],
  ['GET', new RegExp("^/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['GET', new RegExp("^/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/content$"), false, false],
  ['POST', new RegExp("^/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/release$"), false, false],
  ['DELETE', new RegExp("^/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['DELETE', new RegExp("^/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/history$"), false, false],
  ['GET', new RegExp("^/api/v1/context\\-resources/usage$"), false, false],
  ['GET', new RegExp("^/api/v2/capabilities$"), false, false],
  ['GET', new RegExp("^/api/v2/capabilities/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}\\?version=[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$"), false, false],
  ['POST', new RegExp("^/api/v2/tasks$"), true, true],
  ['GET', new RegExp("^/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['GET', new RegExp("^/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/execution$"), false, false],
  ['GET', new RegExp("^/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/usage$"), false, false],
  ['GET', new RegExp("^/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/result$"), false, false],
  ['POST', new RegExp("^/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/cancel$"), true, true],
  ['POST', new RegExp("^/api/v1/work\\-items$"), true, true],
  ['GET', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['GET', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['POST', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs$"), true, true],
  ['POST', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/execute$"), true, false],
  ['POST', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/recovery$"), true, true],
  ['POST', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/retry$"), true, true],
  ['POST', new RegExp("^/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/transitions$"), true, true],
  ['POST', new RegExp("^/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools$"), true, true],
  ['POST', new RegExp("^/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/start$"), false, false],
  ['POST', new RegExp("^/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/receipt$"), true, false],
  ['GET', new RegExp("^/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations$"), true, true],
  ['GET', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns$"), true, true],
  ['GET', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/cancel$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/close$"), false, false],
  ['GET', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/submit$"), false, true],
  ['GET', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/deliveries$"), false, false],
  ['POST', new RegExp("^/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/deliveries/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/ack$"), false, false],
  ['GET', /^\/api\/v1\/work-items\?(?:cursor=[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}&)?limit=(?:[1-9]|[1-9][0-9]|100)$/, false, false]
];
export function platformRoute(method: string, path: string, options: RequestOptions): void {
  const rule = routes.find(([verb, pattern]) => verb === method && pattern.test(path));
  if (!rule || rule[2] !== (options.body !== undefined) || (rule[2] && !object(options.body))
      || rule[3] !== (options.idempotencyKey !== undefined)
      || (options.idempotencyKey !== undefined && !/^[A-Za-z0-9_.:-]{1,128}$/.test(options.idempotencyKey))) throw new StreamAgentError('INVALID_REQUEST');
}
