import {object, taskIdentifier, StreamAgentError} from './protocol.js';

export interface ConversationReceipt {
  id: string; status: 'OPEN' | 'CLOSED' | 'EXPIRED'; capability_id: string; capability_version: string;
  expires_at: number; event_cursor: number; turns: unknown[];
}
export interface ConversationTurnReceipt {
  turn_id: string; run_id: string; status: string; replayed: boolean;
}
const states = new Set(['CREATED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'RECOVERY_REQUIRED']);
export function validateConversation(value: unknown, expectedId?: string, capabilityId?: string, version?: string): ConversationReceipt {
  if (!object(value) || !taskIdentifier(value.id) || (expectedId !== undefined && value.id !== expectedId)
      || (typeof value.status !== 'string' || !['OPEN', 'CLOSED', 'EXPIRED'].includes(value.status)) || typeof value.capability_id !== 'string'
      || typeof value.capability_version !== 'string' || (capabilityId !== undefined && value.capability_id !== capabilityId)
      || (version !== undefined && value.capability_version !== version)
      || !Number.isSafeInteger(value.expires_at) || Number(value.expires_at) <= 0 || !Number.isSafeInteger(value.event_cursor)
      || Number(value.event_cursor) < 0 || !Array.isArray(value.turns)) throw new StreamAgentError('INVALID_CONVERSATION');
  return value as unknown as ConversationReceipt;
}
export function validateConversationTurn(value: unknown, expectedTurn?: string): ConversationTurnReceipt {
  if (!object(value) || !taskIdentifier(value.turn_id) || !taskIdentifier(value.run_id)
      || (expectedTurn !== undefined && value.turn_id !== expectedTurn) || (typeof value.status !== 'string' || !states.has(value.status))
      || typeof value.replayed !== 'boolean') throw new StreamAgentError('INVALID_CONVERSATION_TURN');
  return value as unknown as ConversationTurnReceipt;
}
