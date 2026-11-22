import { createHash } from 'node:crypto';
const fields = ['tenantId', 'clientId', 'businessIdentity', 'capability', 'definition', 'version',
  'grants', 'scopes', 'tools', 'modelRoute', 'engine', 'image', 'resourceConfig', 'engineConfig'];
function canonical(value) {
  if (value === null || ['string', 'boolean'].includes(typeof value)) return JSON.stringify(value);
  if (typeof value === 'number' && Number.isFinite(value)) return JSON.stringify(value);
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  if (value && typeof value === 'object' && Object.getPrototypeOf(value) === Object.prototype)
    return '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}';
  throw new Error('PARTITION_VALUE');
}
// Lists are deliberately order-sensitive: a different representation may lose sharing,
// but must never accidentally widen sharing. Hash immutable scopes/IDs, never credentials.
export function partitionFingerprint(descriptor) {
  if (!descriptor || Object.keys(descriptor).sort().join() !== [...fields].sort().join()
    || fields.some(key => descriptor[key] === undefined || descriptor[key] === null)) throw new Error('PARTITION_FIELDS');
  const bytes = canonical(descriptor);
  if (Buffer.byteLength(bytes) > 32768) throw new Error('PARTITION_LIMIT');
  return createHash('sha256').update(bytes).digest('hex');
}
