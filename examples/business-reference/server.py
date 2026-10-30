#!/usr/bin/env python3
"""Local reference business API. SQLite operations/receipts; not a production backend."""
import argparse
from collections import deque
from contextlib import contextmanager
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from scenarios import ScenarioBusiness

IDENTIFIER = re.compile(r'^[A-Za-z0-9_-]{1,64}$')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=18090)
    parser.add_argument('--database', default='data/business-reference.sqlite3')
    parser.add_argument('--faults', action='store_true', help='Enable deterministic fault responses for contract tests')
    args = parser.parse_args()
    token = os.environ.get('REFERENCE_BUSINESS_SERVICE_TOKEN', '')
    if not token or len(token) > 4096 or any(not 33 <= ord(c) <= 126 for c in token):
        parser.error('set REFERENCE_BUSINESS_SERVICE_TOKEN to a nonempty service credential')
    database = Path(args.database)
    database.parent.mkdir(parents=True, exist_ok=True)
    requests, lock = deque(maxlen=256) if args.faults else None, threading.Lock()

    @contextmanager
    def connect():
        db = sqlite3.connect(database, timeout=3)
        db.row_factory = sqlite3.Row
        db.execute('PRAGMA foreign_keys=ON')
        try:
            yield db
            db.commit()
        except BaseException:
            db.rollback()
            raise
        finally:
            db.close()

    with connect() as db:
        db.executescript('''
            CREATE TABLE IF NOT EXISTS operations (
                tenant TEXT NOT NULL, operation_id TEXT NOT NULL, user_id TEXT NOT NULL,
                resource_id TEXT NOT NULL, note TEXT NOT NULL, request_hash TEXT NOT NULL,
                outcome TEXT NOT NULL, receipt_id TEXT NOT NULL,
                PRIMARY KEY (tenant, operation_id)
            );
            CREATE TABLE IF NOT EXISTS notes (
                receipt_id TEXT PRIMARY KEY, tenant TEXT NOT NULL, operation_id TEXT NOT NULL,
                body TEXT NOT NULL, UNIQUE (tenant, operation_id),
                FOREIGN KEY (tenant, operation_id) REFERENCES operations(tenant, operation_id)
            );
        ''')

    scenarios = ScenarioBusiness(connect, args.faults)

    def receipt(row):
        return {'schema_version': 1, 'operation_id': row['operation_id'], 'resource_type': 'ticket',
                'resource_id': row['resource_id'], 'request_hash': row['request_hash'],
                'outcome': row['outcome'], 'receipt_id': row['receipt_id']}

    def owns_ticket(tenant, user, ticket):
        return tenant == 'tenant-a' and user == 'alice' and ticket == 'ticket-a'

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *unused):
            pass

        def authorized(self):
            return hmac.compare_digest(self.headers.get('Authorization', '').encode(), ('Bearer ' + token).encode())

        def reply(self, status, value):
            data = json.dumps(value).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self):
            if not self.authorized():
                return self.reply(401, {'error': 'unauthorized'})
            tenant, user = self.headers.get('X-Business-Tenant', ''), self.headers.get('X-Business-User', '')
            if tenant not in ('tenant-a', 'tenant-b') or user not in ('alice', 'bob'):
                return self.reply(403, {'error': 'denied'})
            try:
                size = int(self.headers.get('Content-Length', '0'))
                if not 0 < size <= 8192:
                    raise ValueError()
                body = json.loads(self.rfile.read(size))
                if not isinstance(body, dict):
                    raise ValueError()
            except (ValueError, TypeError):
                return self.reply(400, {'error': 'invalid_request'})
            if requests is not None:
                with lock:
                    requests.append({'path': self.path, 'tenant': tenant, 'user': user})
            if self.path in ('/scenarios/prepare', '/scenarios/get', '/scenarios/apply'):
                status, result, disconnect = scenarios.handle(self.path, tenant, user, body, self.headers.get('Idempotency-Key', ''))
                if disconnect:
                    self.close_connection = True
                    return
                return self.reply(status, result)
            if self.path == '/knowledge/search':
                if set(body) != {'query'} or not isinstance(body['query'], str) or not 1 <= len(body['query']) <= 1000:
                    return self.reply(400, {'error': 'invalid_request'})
                if args.faults and body['query'] == 'invalid-result':
                    return self.reply(200, {'answer': 42, 'source': 'fixture'})
                return self.reply(200, {'answer': tenant + ' FAQ: contact your service team.', 'source': tenant + '/faq'})
            if self.path == '/tickets/get':
                if set(body) != {'ticket_id'}:
                    return self.reply(400, {'error': 'invalid_request'})
                if not owns_ticket(tenant, user, body['ticket_id']):
                    return self.reply(403, {'error': 'denied'})
                return self.reply(200, {'ticket_id': 'ticket-a', 'status': 'open', 'summary': 'Delivery enquiry'})
            if self.path not in ('/operations/prepare', '/operations/get', '/tickets/add-note'):
                return self.reply(404, {'error': 'not_found'})
            operation_id = body.get('operation_id')
            if not isinstance(operation_id, str) or not IDENTIFIER.fullmatch(operation_id):
                return self.reply(400, {'error': 'invalid_operation_id'})
            prepare = self.path == '/operations/prepare'
            if prepare:
                if set(body) != {'operation_id', 'ticket_id', 'note'} or not isinstance(body['note'], str) or not 1 <= len(body['note']) <= 1000:
                    return self.reply(400, {'error': 'invalid_request'})
                if not owns_ticket(tenant, user, body['ticket_id']):
                    return self.reply(403, {'error': 'denied'})
            elif set(body) != {'operation_id'}:
                return self.reply(400, {'error': 'invalid_request'})
            first_apply = False
            # Serialize lookup, payload conflict check and effect/receipt commit in the business database.
            with connect() as db:
                db.execute('BEGIN IMMEDIATE' if self.path != '/operations/get' else 'BEGIN')
                row = db.execute('SELECT * FROM operations WHERE tenant=? AND operation_id=?', (tenant, operation_id)).fetchone()
                if row and (row['user_id'] != user or not owns_ticket(tenant, user, row['resource_id'])):
                    return self.reply(403, {'error': 'denied'})
                if prepare:
                    encoded = json.dumps({'ticket_id': body['ticket_id'], 'note': body['note']}, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()
                    digest = hashlib.sha256(encoded).hexdigest()
                    if row and row['request_hash'] != digest:
                        return self.reply(409, {'error': 'operation_payload_conflict'})
                    if not row:
                        db.execute('INSERT INTO operations VALUES (?,?,?,?,?,?,?,?)', (tenant, operation_id, user, body['ticket_id'], body['note'], digest, 'PREPARED', ''))
                elif not row:
                    return self.reply(404, {'error': 'operation_not_found'})
                elif self.path == '/tickets/add-note':
                    if self.headers.get('Idempotency-Key') != operation_id:
                        return self.reply(409, {'error': 'operation_key_mismatch'})
                    if row['outcome'] == 'PREPARED':
                        note_id = 'note-' + uuid.uuid4().hex
                        db.execute('INSERT INTO notes VALUES (?,?,?,?)', (note_id, tenant, operation_id, row['note']))
                        db.execute("UPDATE operations SET outcome='APPLIED',receipt_id=? WHERE tenant=? AND operation_id=?", (note_id, tenant, operation_id))
                        first_apply = True
                row = db.execute('SELECT * FROM operations WHERE tenant=? AND operation_id=?', (tenant, operation_id)).fetchone()
                result, note = receipt(row), row['note']
            # No success response is sent before the transaction commits.
            if args.faults and first_apply and note == 'disconnect-after-write':
                self.close_connection = True
                return
            if args.faults and first_apply and note == 'wrong-receipt-after-write':
                result = {**result, 'operation_id': 'unrelated-operation'}
            return self.reply(200, result)

        def do_GET(self):
            if not args.faults or self.path != '/__fixture/state' or not self.authorized():
                return self.reply(404, {'error': 'not_found'})
            with connect() as db, lock:
                return self.reply(200, {'notes': db.execute('SELECT COUNT(*) FROM notes').fetchone()[0], 'requests': list(requests), **scenarios.state(db)})

    class ReferenceServer(ThreadingHTTPServer):
        # The idempotency example accepts concurrent retries. The default backlog
        # of five can reset connections before the eight-caller test reaches HTTP.
        request_queue_size = 32

    server = ReferenceServer(('127.0.0.1', args.port), Handler)
    server.daemon_threads = True
    print(json.dumps({'port': server.server_port}), flush=True)
    try:
        server.serve_forever()
    finally:
        server.server_close()


if __name__ == '__main__':
    main()
