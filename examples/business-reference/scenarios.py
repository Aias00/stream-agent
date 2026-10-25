"""Three deterministic business domains sharing only the immutable-operation contract."""
import hashlib
import json
import re
import uuid

IDENTIFIER = re.compile(r'^[A-Za-z0-9_-]{1,64}$')
KINDS = {'resource_reserve': 'resource', 'notification_send': 'recipient', 'quota_consume': 'quota'}


class ScenarioBusiness:
    def __init__(self, connect, faults):
        self.connect, self.faults = connect, faults
        with connect() as db:
            db.executescript('''
                CREATE TABLE IF NOT EXISTS scenario_operations (
                    tenant TEXT NOT NULL, operation_id TEXT NOT NULL, user_id TEXT NOT NULL,
                    kind TEXT NOT NULL, resource_id TEXT NOT NULL, payload TEXT NOT NULL,
                    request_hash TEXT NOT NULL, outcome TEXT NOT NULL, receipt_id TEXT NOT NULL,
                    reason TEXT NOT NULL, PRIMARY KEY (tenant, operation_id)
                );
                CREATE TABLE IF NOT EXISTS reservations (
                    tenant TEXT NOT NULL, operation_id TEXT NOT NULL, resource_id TEXT NOT NULL,
                    receipt_id TEXT NOT NULL, UNIQUE (tenant, operation_id), UNIQUE (tenant, resource_id)
                );
                CREATE TABLE IF NOT EXISTS notifications (
                    tenant TEXT NOT NULL, operation_id TEXT NOT NULL, recipient TEXT NOT NULL,
                    message TEXT NOT NULL, receipt_id TEXT NOT NULL, UNIQUE (tenant, operation_id)
                );
                CREATE TABLE IF NOT EXISTS quota_accounts (
                    tenant TEXT NOT NULL, resource_id TEXT NOT NULL, remaining INTEGER NOT NULL CHECK (remaining >= 0),
                    PRIMARY KEY (tenant, resource_id)
                );
            ''')

    @staticmethod
    def allowed(tenant, user, kind, resource):
        if kind == 'resource_reserve':
            return (tenant, resource) in (('tenant-a', 'room-a'), ('tenant-b', 'room-b')) and user in ('alice', 'bob')
        expected = ('contact-' if kind == 'notification_send' else 'account-') + user
        return tenant == 'tenant-a' and user in ('alice', 'bob') and resource == expected

    @staticmethod
    def receipt(row):
        return {'schema_version': 1, 'operation_id': row['operation_id'], 'operation_kind': row['kind'],
                'resource_type': KINDS[row['kind']], 'resource_id': row['resource_id'],
                'request_hash': row['request_hash'], 'outcome': row['outcome'],
                'receipt_id': row['receipt_id'], 'reason': row['reason']}

    def handle(self, path, tenant, user, body, idempotency):
        operation = body.get('operation_id')
        if not isinstance(operation, str) or not IDENTIFIER.fullmatch(operation):
            return 400, {'error': 'invalid_operation_id'}, False
        prepare = path == '/scenarios/prepare'
        if prepare:
            kind, resource = body.get('kind'), body.get('resource_id')
            if not isinstance(kind, str) or kind not in KINDS or not isinstance(resource, str) or not IDENTIFIER.fullmatch(resource):
                return 400, {'error': 'invalid_request'}, False
            fields = {'operation_id', 'kind', 'resource_id'} | ({'message'} if kind == 'notification_send' else {'units'} if kind == 'quota_consume' else set())
            if set(body) != fields:
                return 400, {'error': 'invalid_request'}, False
            if kind == 'notification_send' and (not isinstance(body['message'], str) or not 1 <= len(body['message']) <= 1000):
                return 400, {'error': 'invalid_request'}, False
            if kind == 'quota_consume' and (type(body['units']) is not int or not 1 <= body['units'] <= 1000):
                return 400, {'error': 'invalid_request'}, False
            if not self.allowed(tenant, user, kind, resource):
                return 403, {'error': 'denied'}, False
            payload = {k: v for k, v in body.items() if k != 'operation_id'}
            encoded = json.dumps(payload, sort_keys=True, separators=(',', ':'), ensure_ascii=False)
            digest = hashlib.sha256(encoded.encode()).hexdigest()
        else:
            if set(body) != {'operation_id', 'expected_kind'} or not isinstance(body['expected_kind'], str) or body['expected_kind'] not in KINDS:
                return 400, {'error': 'invalid_request'}, False
        first_apply = False
        with self.connect() as db:
            db.execute('BEGIN' if path == '/scenarios/get' else 'BEGIN IMMEDIATE')
            row = db.execute('SELECT * FROM scenario_operations WHERE tenant=? AND operation_id=?', (tenant, operation)).fetchone()
            if row and (row['user_id'] != user or not self.allowed(tenant, user, row['kind'], row['resource_id'])):
                return 403, {'error': 'denied'}, False
            if prepare:
                if row and row['request_hash'] != digest:
                    return 409, {'error': 'operation_payload_conflict'}, False
                if not row:
                    db.execute('INSERT INTO scenario_operations VALUES (?,?,?,?,?,?,?,?,?,?)', (tenant, operation, user, kind, resource, encoded, digest, 'PREPARED', '', ''))
                    if kind == 'quota_consume':
                        db.execute('INSERT OR IGNORE INTO quota_accounts VALUES (?,?,5)', (tenant, resource))
            elif not row:
                return 404, {'error': 'operation_not_found'}, False
            elif row['kind'] != body['expected_kind']:
                return 409, {'error': 'operation_kind_mismatch'}, False
            elif path == '/scenarios/apply':
                if idempotency != operation:
                    return 409, {'error': 'operation_key_mismatch'}, False
                if row['outcome'] == 'PREPARED':
                    data, kind, resource = json.loads(row['payload']), row['kind'], row['resource_id']
                    receipt_id, outcome, reason = 'receipt-' + uuid.uuid4().hex, 'APPLIED', ''
                    if kind == 'resource_reserve':
                        acquired = db.execute('INSERT OR IGNORE INTO reservations VALUES (?,?,?,?)', (tenant, operation, resource, receipt_id)).rowcount
                        if not acquired:
                            outcome, reason = 'REJECTED', 'resource_unavailable'
                    elif kind == 'notification_send':
                        db.execute('INSERT INTO notifications VALUES (?,?,?,?,?)', (tenant, operation, resource, data['message'], receipt_id))
                        outcome = 'QUEUED'  # This mock queue does not claim external delivery.
                    else:
                        consumed = db.execute('UPDATE quota_accounts SET remaining=remaining-? WHERE tenant=? AND resource_id=? AND remaining>=?', (data['units'], tenant, resource, data['units'])).rowcount
                        if not consumed:
                            outcome, reason = 'REJECTED', 'quota_exceeded'
                    db.execute('UPDATE scenario_operations SET outcome=?,receipt_id=?,reason=? WHERE tenant=? AND operation_id=?', (outcome, receipt_id, reason, tenant, operation))
                    first_apply = True
            row = db.execute('SELECT * FROM scenario_operations WHERE tenant=? AND operation_id=?', (tenant, operation)).fetchone()
            result, data = self.receipt(row), json.loads(row['payload'])
        disconnect = self.faults and first_apply and data.get('message') == 'disconnect-after-queue'
        if self.faults and first_apply and data.get('message') == 'wrong-receipt-after-queue':
            result = {**result, 'operation_id': 'unrelated-operation'}
        if self.faults and first_apply and data.get('message') == 'claimed-delivered':
            result = {**result, 'outcome': 'DELIVERED'}
        return 200, result, disconnect

    def state(self, db):
        return {'reservations': db.execute('SELECT COUNT(*) FROM reservations').fetchone()[0],
                'notifications': db.execute('SELECT COUNT(*) FROM notifications').fetchone()[0],
                'quota': [dict(row) for row in db.execute('SELECT tenant,resource_id,remaining FROM quota_accounts')],
                'queued_messages': [dict(row) for row in db.execute('SELECT recipient,message FROM notifications')]}
