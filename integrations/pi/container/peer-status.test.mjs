import { test } from 'node:test';
import assert from 'node:assert/strict';
import { peerStatusObserver } from './peer-status.mjs';
test('fragmented status only, independent connections, no headers or body retained', () => {
  const a = [], b = [];
  const first = peerStatusObserver(x => a.push(x)), second = peerStatusObserver(x => b.push(x));
  first(Buffer.from('HTTP/1.1 4')); second(Buffer.from('HTTP/1.1 200 OK\r\nsecret-header: hidden\r\nbody'));
  first(Buffer.from('29 Busy\r\nsecret\r\nbody'));
  first(Buffer.from('HTTP/1.1 503 Later\r\n'));
  assert.deepEqual(a, [{ type: 'streamagent_transport_status', peer: 'model_bridge', status: 429 }]);
  assert.equal(b[0].status, 200);
});
test('malformed/oversized prefixes remain unknown; diagnostic sink failure is isolated', () => {
  const records = [];
  peerStatusObserver(x => records.push(x))(Buffer.from('x'.repeat(100000)));
  peerStatusObserver(x => records.push(x))(Buffer.from('HTTP/1.1 999 Invalid\r\n'));
  assert.deepEqual(records, []);
  assert.doesNotThrow(() => peerStatusObserver(() => { throw new Error('sink'); })(Buffer.from('HTTP/1.1 502 Bad\r\n')));
});
