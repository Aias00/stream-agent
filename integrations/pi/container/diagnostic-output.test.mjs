import { test } from 'node:test';
import assert from 'node:assert/strict';
import { diagnosticOutput } from './diagnostic-output.mjs';
test('diagnostic never splits RPC frames; only latest pending numeric record retained', () => {
  const chunks = [];
  const mux = diagnosticOutput({ write: b => chunks.push(Buffer.from(b)) });
  mux.data(Buffer.from('{"type":"agent_'));
  mux.status({ type: 'streamagent_transport_status', peer: 'model_bridge', status: 200 });
  mux.status({ type: 'streamagent_transport_status', peer: 'model_bridge', status: 429 });
  mux.data(Buffer.from('start"}\n{"type":"agent_end"}\n'));
  const rows = Buffer.concat(chunks).toString().trim().split('\n').map(JSON.parse);
  assert.deepEqual(rows.map(r => r.type), ['agent_start', 'agent_end', 'streamagent_transport_status']);
  assert.equal(rows[2].status, 429);
});
