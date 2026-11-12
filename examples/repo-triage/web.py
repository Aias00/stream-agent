#!/usr/bin/env python3
"""Independent, authenticated repository review console using standard Task APIs."""
import argparse
import contextlib
import hashlib
import hmac
import http.cookies
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import triage
import integration
import reviews
import watch
import gate_metrics

PREFIX = '/reviews'
COOKIE = 'repo_triage_session'
TERMINAL = {'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'}


class Problem(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code


class Application:
    def __init__(self, database, auth_file, api, origin, github_factory=reviews.github_from_env, auto_publish=False):
        self.database = Path(database).expanduser().absolute()
        self.api, self.origin, self.github_factory = api, origin.rstrip('/'), github_factory
        self.auto_publish = auto_publish
        triage.Http(self.origin, {})  # Reject insecure non-loopback or ambiguous origins.
        auth_file = Path(auth_file).expanduser().absolute()
        self.auth = json.loads(auth_file.read_text())
        password = self.auth.get('password', {})
        self.password = password if isinstance(password, dict) else {}
        if self.password:
            if self.password.get('algorithm') != 'pbkdf2-sha256' or not isinstance(self.password.get('iterations'), int) or not 100000 <= self.password['iterations'] <= 1000000 or not re.fullmatch(r'[0-9a-f]{32}', self.password.get('salt', '')) or not re.fullmatch(r'[0-9a-f]{64}', self.password.get('hash', '')):
                raise ValueError('Invalid password verifier')
        if not self.password and not re.fullmatch(r'[A-Za-z0-9_-]{40,100}', self.auth.get('access_key', '')):
            raise ValueError('Expected a private generated business access key')
        self.auth_db = auth_file.with_suffix('.sessions.sqlite')
        self.lock, self.streams = threading.Lock(), threading.BoundedSemaphore(8)
        self.attempts = []
        self.assets = Path(__file__).with_name('web')
        with self.session_db() as db:
            db.execute('CREATE TABLE IF NOT EXISTS sessions(hash TEXT PRIMARY KEY,csrf TEXT NOT NULL,expires REAL NOT NULL)')
            db.execute('CREATE TABLE IF NOT EXISTS auth_binding(id INTEGER PRIMARY KEY CHECK(id=1),fingerprint TEXT NOT NULL)')
            prior = db.execute('SELECT fingerprint FROM auth_binding WHERE id=1').fetchone()
            fingerprint = triage.digest(json.dumps(self.password, sort_keys=True) if self.password else self.auth['access_key'])
            if not prior or prior[0] != fingerprint:
                db.execute('DELETE FROM sessions')
                db.execute('INSERT OR REPLACE INTO auth_binding VALUES(1,?)', (fingerprint,))
        self.auth_db.chmod(0o600)
        with self.read_db() as db:
            binding = db.execute('SELECT value FROM binding WHERE id=1').fetchone()
            if not binding:
                raise ValueError('Run the adapter before starting its console')
            binding = json.loads(binding[0])
            expected = {'origin': api.origin, 'tenant': api.headers['X-Agent-Tenant'], 'subject': api.headers['X-Agent-Subject']}
            if any(binding[k] != v for k, v in expected.items()):
                raise ValueError('Console application identity differs from the adapter database')

    @contextlib.contextmanager
    def session_db(self):
        db = sqlite3.connect(self.auth_db, timeout=3)
        try:
            yield db
            db.commit()
        finally:
            db.close()

    @contextlib.contextmanager
    def read_db(self):
        db = sqlite3.connect(self.database.as_uri() + '?mode=ro', uri=True, timeout=3)
        db.row_factory = sqlite3.Row
        try:
            db.execute('BEGIN')
            yield db
        finally:
            db.close()

    def login(self, key):
        now = time.time()
        with self.lock:
            self.attempts = [x for x in self.attempts if now-x < 60]
            if len(self.attempts) >= 30:
                raise Problem(429, 'LOGIN_RATE_LIMITED')
            self.attempts.append(now)
        valid = False
        if isinstance(key, str) and len(key) <= 4096:
            if self.password:
                actual = hashlib.pbkdf2_hmac('sha256', key.encode(), bytes.fromhex(self.password['salt']), self.password['iterations']).hex()
                valid = hmac.compare_digest(actual, self.password['hash'])
            else:
                valid = hmac.compare_digest(hashlib.sha256(key.encode()).digest(), hashlib.sha256(self.auth['access_key'].encode()).digest())
        if not valid:
            raise Problem(401, 'INVALID_PASSWORD' if self.password else 'INVALID_ACCESS_KEY')
        token, csrf = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        with self.session_db() as db:
            db.execute('DELETE FROM sessions WHERE expires<=?', (now,))
            db.execute('INSERT INTO sessions VALUES(?,?,?)', (triage.digest(token), csrf, now+3600))
        return token, csrf

    def session(self, raw):
        try:
            cookie = http.cookies.SimpleCookie(raw)
            token = cookie[COOKIE].value
        except (KeyError, http.cookies.CookieError):
            raise Problem(401, 'SESSION_REQUIRED') from None
        if not re.fullmatch(r'[A-Za-z0-9_-]{43}', token):
            raise Problem(401, 'SESSION_REQUIRED')
        with self.session_db() as db:
            row = db.execute('SELECT csrf,expires FROM sessions WHERE hash=? AND expires>?', (triage.digest(token), time.time())).fetchone()
        if not row:
            raise Problem(401, 'SESSION_REQUIRED')
        return token, row[0]

    def data(self, event_id=None):
        with self.read_db() as db:
            events = triage.status(type('ReadStore', (), {'db': db})())
            snapshots = {r['id']: json.loads(r['payload']) for r in db.execute('SELECT id,payload FROM events')}
            stopping={int(r['path'].split(':')[-1]) for r in db.execute("SELECT path FROM operations WHERE path LIKE 'operator:stop:%' AND receipt IS NULL")}
        groups = {}
        for event in events:
            snapshot = snapshots[event['id']]
            # Only business display fields are exposed, never local credentials or raw operations.
            event['stop_pending']=event['id'] in stopping
            event['display_state'] = 'STOPPING' if event['stop_pending'] else triage.display_state(event)
            event['snapshot'] = {k: snapshot.get(k) for k in ('title', 'state', 'updated_at', 'author', 'head_sha', 'base_sha', 'coverage')}
            groups.setdefault((event['repo'], event['number']), []).append(event)
        result = []
        for (repo, number), history in groups.items():
            latest = history[-1]
            publication = next((event['review'] for event in reversed(history) if event['review'] and event['snapshot'].get('head_sha') == latest['snapshot'].get('head_sha')), None)
            result.append({'repo': repo, 'number': number, 'kind': latest['kind'],
                           'title': latest['snapshot']['title'], 'state': latest['display_state'], 'queue_state': latest['state'],
                           'github_url': f'https://github.com/{repo}/{"pull" if latest["kind"] == "PR" else "issues"}/{number}',
                           'event_count': len(history), 'latest': latest, 'history': history, 'review': publication,
                           'interaction': __import__('operator_actions').describe(latest)})
        if event_id is not None:
            for item in result:
                if any(event['id'] == event_id for event in item['history']):
                    return item
            raise Problem(404, 'EVENT_NOT_FOUND')
        return [{k: v for k, v in item.items() if k != 'history'} for item in sorted(result, key=lambda x: x['latest']['id'], reverse=True)]

    def analytics(self,repository=None):
        import analytics
        if repository is not None:repository=triage.repository(repository)
        with self.read_db() as db:return analytics.snapshot(db,repository)

    def known_task(self, task):
        if not re.fullmatch(r'[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}', task):
            raise Problem(404, 'TASK_NOT_FOUND')
        with self.read_db() as db:
            known=db.execute('SELECT 1 FROM events WHERE task_id=?',(task,)).fetchone()
            if not known and db.execute("SELECT 1 FROM sqlite_master WHERE name='review_node_attempts' AND type='table'").fetchone():
                known=db.execute('SELECT 1 FROM review_node_attempts WHERE task_id=?',(task,)).fetchone()
            if not known:
                raise Problem(404, 'TASK_NOT_FOUND')

    def intake(self, body):
        if set(body) != {'repository','number'} or type(body['number']) is not int or not 1 <= body['number'] <= 2147483647:
            raise Problem(400,'INVALID_ITEM')
        try:repo=triage.repository(body['repository'])
        except (ValueError,TypeError):raise Problem(400,'INVALID_ITEM') from None
        # Only repositories already enrolled in this adapter; a browser cannot expand credential scope.
        with self.read_db() as db:
            if not db.execute('SELECT 1 FROM items WHERE repo=? LIMIT 1',(repo,)).fetchone():raise Problem(403,'REPOSITORY_NOT_REGISTERED')
            ignored=triage.ignored_review_ids(type('ReadStore',(),{'db':db})())
        github=triage.GitHub(self.github_factory(),ignored)
        issue=github.get(f"/repos/{repo}/issues/{body['number']}")
        snapshot=github.snapshot(repo,issue)
        with contextlib.closing(triage.Store(self.database)) as store:
            queued=store.enqueue(snapshot)
            event=store.db.execute('SELECT id,state FROM events WHERE repo=? AND number=? ORDER BY id DESC LIMIT 1',(repo,body['number'])).fetchone()
        return {'accepted':True,'new_snapshot':queued,'event_id':event['id'],'state':event['state'],'dispatch':'scheduled'}

    def action(self, event_id, action, body=None):
        # Existing nonblocking inbox lock serializes against CLI and scheduler mutations.
        with contextlib.closing(triage.Store(self.database)) as store:
            row = store.db.execute('SELECT * FROM events WHERE id=?', (event_id,)).fetchone()
            if not row:
                raise Problem(404, 'EVENT_NOT_FOUND')
            if action in ('supplement','stop'):
                import operator_actions
                try:
                    if action=='supplement':return operator_actions.supplement(store,row,body)
                    binding=json.loads(store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()[0])
                    return operator_actions.stop(triage.Processor(store,self.api,binding['capability'],binding['version']),row,body)
                except ValueError:raise Problem(400,'INVALID_OPERATOR_INPUT') from None
                except triage.AdapterError as error:raise Problem(409,error.code) from None
            if action == 'retry':
                body=body or {}
                if set(body)!={'key'} or not isinstance(body['key'],str):raise Problem(400,'INVALID_RETRY')
                latest=store.db.execute('SELECT MAX(id) FROM events WHERE repo=? AND number=?',(row['repo'],row['number'])).fetchone()[0]
                if latest!=event_id:raise Problem(409,'EVENT_SUPERSEDED')
                if row['state']!='RECOVERY_BLOCKED':raise Problem(409,'RECOVERY_NOT_BLOCKED')
                import recovery
                binding=json.loads(store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()[0])
                return recovery.resume(triage.Processor(store,self.api,binding['capability'],binding['version']),row['repo'],row['number'],body['key'],event_id=event_id)
            if action == 'usage':
                task_ids=triage.event_task_ids(store,event_id)
                if not task_ids:raise Problem(409,'TASK_NOT_READY')
                for task_id in sorted(task_ids):
                    value=self.api.request('GET',integration.task_path(store,task_id)+'/usage')
                    triage.validate_usage(value,task_id)
                    with store.db:store.db.execute('INSERT OR REPLACE INTO task_usage VALUES(?,?)',(task_id,triage.encoded(value)))
                return value
            if action == 'answer':
                body = body or {}
                if set(body) != {'text', 'key', 'attention_id'} or not all(isinstance(value, str) for value in body.values()):
                    raise Problem(400, 'INVALID_ANSWER')
                binding = json.loads(store.db.execute('SELECT value FROM binding WHERE id=1').fetchone()[0])
                return triage.Processor(store, self.api, binding['capability'], binding['version']).operator(row['repo'], row['number'], 'answer', body['text'], body['key'], body['attention_id'])
            latest = store.db.execute('SELECT MAX(id) FROM events WHERE repo=? AND number=?', (row['repo'], row['number'])).fetchone()[0]
            if latest != event_id:
                raise Problem(409, 'EVENT_SUPERSEDED')
            return reviews.Publisher(store, self.github_factory(),tools=__import__('delivery_tools').Tools(store,self.api)).publish(row['repo'], row['number'])


def handler(application):
    app = application

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def setup(self):
            super().setup()
            self.connection.settimeout(25)

        def log_message(self, *unused):
            pass  # Request logs must never include cookie, key, model text or arbitrary exceptions.

        def reply(self, status, body, content='application/json; charset=utf-8', cookie=None):
            data = body if isinstance(body, bytes) else triage.encoded(body).encode()
            self.send_response(status)
            self.send_header('Content-Type', content)
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.send_header('X-Content-Type-Options', 'nosniff')
            self.send_header('X-Frame-Options', 'DENY')
            self.send_header('Referrer-Policy', 'no-referrer')
            self.send_header('Content-Security-Policy', "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
            if cookie:
                self.send_header('Set-Cookie', cookie)
            self.end_headers()
            self.wfile.write(data)

        def cookie(self, token, age=3600):
            return f'{COOKIE}={token}; Path=/reviews; HttpOnly; SameSite=Strict; Max-Age={age}' + ('; Secure' if app.origin.startswith('https:') else '')

        def dispatch(self):
            try:
                self.route()
            except Problem as error:
                self.reply(error.status, {'code': error.code})
            except BlockingIOError:
                self.reply(409, {'code': 'ADAPTER_BUSY'})
            except triage.RemoteError as error:
                if error.status==403 and error.code in ('DELIVERY_TOOL_NOT_AUTHORIZED','DELIVERY_TOOL_AUTHORITY_REVOKED','DELIVERY_TOOL_UNREGISTERED','DELIVERY_TOOL_CONTRACT_CHANGED','SCOPE_DENIED'):
                    return self.reply(403,{'code':'DELIVERY_TOOL_NOT_AUTHORIZED'})
                self.reply(502 if error.status != 429 else 429, {'code': 'UPSTREAM_REJECTED', 'upstream_status': error.status})
            except (BrokenPipeError, ConnectionResetError, TimeoutError):
                self.close_connection = True
            except (ValueError, RuntimeError, sqlite3.Error, OSError):
                self.reply(503, {'code': 'OPERATOR_CHECK_REQUIRED'})

        def do_GET(self):
            self.dispatch()

        def do_POST(self):
            self.dispatch()

        def route(self):
            path = urllib.parse.urlsplit(self.path).path
            if path in ('/metrics', PREFIX+'/metrics'):
                raise Problem(404, 'NOT_FOUND')
            if self.command == 'GET' and path in (PREFIX, PREFIX+'/'):
                return self.reply(200, (app.assets/'index.html').read_bytes(), 'text/html; charset=utf-8')
            if self.command == 'GET' and path in (PREFIX+'/assets/app.js', PREFIX+'/assets/analytics.js', PREFIX+'/assets/answer.js', PREFIX+'/assets/style.css'):
                name = path.rsplit('/', 1)[1]
                return self.reply(200, (app.assets/name).read_bytes(), 'text/javascript; charset=utf-8' if name.endswith('.js') else 'text/css; charset=utf-8')
            body = None
            if self.command == 'POST':
                if self.headers.get('Origin') != app.origin:
                    raise Problem(403, 'INVALID_ORIGIN')
                if self.headers.get('Content-Type', '').split(';')[0] != 'application/json':
                    raise Problem(415, 'JSON_REQUIRED')
                try:
                    size = int(self.headers.get('Content-Length', '0'))
                    if not 0 < size <= 8192 or self.headers.get('Transfer-Encoding'):
                        raise ValueError()
                    body = json.loads(self.rfile.read(size))
                    if not isinstance(body, dict):
                        raise ValueError()
                except (ValueError, TypeError):
                    self.close_connection = True
                    raise Problem(400, 'INVALID_BODY') from None
                if path == PREFIX+'/api/login':
                    token, csrf = app.login(body.get('password', body.get('key')))
                    return self.reply(200, {'csrf': csrf}, cookie=self.cookie(token))
            bridge = app.auth.get('workspace_bridge_key')
            if self.command == 'GET' and path == PREFIX+'/api/session' and isinstance(bridge,str) and re.fullmatch(r'[A-Za-z0-9_-]{43,100}',bridge) and hmac.compare_digest(self.headers.get('X-Workspace-Bridge',''),bridge):
                try:
                    _, csrf = app.session(self.headers.get('Cookie', ''))
                    return self.reply(200, {'csrf': csrf})
                except Problem:
                    token, csrf = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
                    with app.session_db() as db:
                        db.execute('DELETE FROM sessions WHERE expires<=?', (time.time(),))
                        db.execute('INSERT INTO sessions VALUES(?,?,?)', (triage.digest(token), csrf, time.time()+3600))
                    return self.reply(200, {'csrf': csrf}, cookie=self.cookie(token))
            token, csrf = app.session(self.headers.get('Cookie', ''))
            if self.command == 'POST' and not hmac.compare_digest(self.headers.get('X-CSRF-Token', '').encode(), csrf.encode()):
                raise Problem(403, 'INVALID_CSRF')
            if self.command == 'GET' and path == PREFIX+'/api/session':
                return self.reply(200, {'csrf': csrf})
            if self.command == 'POST' and path == PREFIX+'/api/logout':
                with app.session_db() as db:
                    db.execute('DELETE FROM sessions WHERE hash=?', (triage.digest(token),))
                return self.reply(200, {'ok': True}, cookie=self.cookie('', 0))
            if self.command == 'POST' and path == PREFIX+'/api/intake':
                return self.reply(200,app.intake(body))
            if self.command == 'GET' and path == PREFIX+'/api/items':
                return self.reply(200, {'items': app.data(), 'automatic_reviews': app.auto_publish})
            if self.command == 'GET' and path == PREFIX+'/api/analytics':
                values=urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
                if set(values)-{'repository'} or len(values.get('repository',[]))>1:raise Problem(400,'INVALID_QUERY')
                try:value=app.analytics(values.get('repository',[None])[0])
                except ValueError:raise Problem(400,'INVALID_QUERY') from None
                return self.reply(200,value)
            item_match = re.fullmatch(PREFIX+r'/api/items/([1-9][0-9]*)', path)
            if self.command == 'GET' and item_match:
                return self.reply(200, app.data(int(item_match[1])))
            match = re.fullmatch(PREFIX+r'/api/events/([1-9][0-9]*)/(usage|publish|answer|retry|supplement|stop)', path)
            if self.command == 'POST' and match:
                return self.reply(200, app.action(int(match[1]), match[2], body))
            timing = re.fullmatch(PREFIX+r'/api/tasks/([^/]+)/observations', path)
            if self.command == 'POST' and timing:
                app.known_task(timing[1])
                with app.read_db() as db:task_path=integration.task_path(db,timing[1])
                return self.reply(200, app.api.request('POST', task_path+'/observations', body, body.get('observation_id')))
            match = re.fullmatch(PREFIX+r'/api/tasks/([^/]+)/events', path)
            if self.command == 'GET' and match:
                return self.stream(match[1])
            raise Problem(404, 'NOT_FOUND')

        def stream(self, task):
            app.known_task(task)
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
            if len(query.get('cursor', [])) > 1:
                raise Problem(400, 'INVALID_CURSOR')
            cursor = self.headers.get('Last-Event-ID') or query.get('cursor', [None])[0]
            if cursor and not re.fullmatch(re.escape(task)+r':[1-9][0-9]*', cursor):
                raise Problem(400, 'INVALID_CURSOR')
            if not app.streams.acquire(blocking=False):
                raise Problem(429, 'STREAM_LIMIT')
            try:
                headers = {**app.api.headers, 'Accept': 'text/event-stream'}
                if cursor:
                    headers['Last-Event-ID'] = cursor
                with app.read_db() as db:task_path=integration.task_path(db,task)
                request = urllib.request.Request(app.api.origin+task_path+'/events?preview=true', headers=headers)
                with app.api.opener.open(request, timeout=20) as upstream:
                    self.send_response(200)
                    self.send_header('Content-Type', 'text/event-stream')
                    self.send_header('Cache-Control', 'no-store')
                    self.send_header('X-Accel-Buffering', 'no')
                    self.send_header('Connection', 'close')
                    self.end_headers()
                    self.close_connection = True
                    try:
                        for event, event_id, value in watch.frames(upstream, time.monotonic()+25):
                            if not re.fullmatch(r'[a-z][a-z.]{0,63}', event) or event_id and not re.fullmatch(re.escape(task)+r':[1-9][0-9]*', event_id):
                                raise ValueError('Invalid upstream event identity')
                            text = 'event: '+event+'\n'+('id: '+event_id+'\n' if event_id else '')+'data: '+triage.encoded(value)+'\n\n'
                            self.wfile.write(text.encode());self.wfile.flush()
                            data = value.get('data', value)
                            if event in ('task.completed', 'task.failed', 'task.cancelled', 'task.expired') or event == 'task.snapshot' and (data.get('task') or data).get('status') in TERMINAL:
                                break
                    except (TimeoutError, ValueError, OSError):
                        return  # Reconnect uses the durable original Task cursor, never creates another Task.
            except urllib.error.HTTPError as error:
                raise Problem(502, 'UPSTREAM_STREAM_REJECTED') from None
            finally:
                app.streams.release()

    return Handler


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 32

    def __init__(self, address, application, handler_factory=handler):
        self.slots = threading.BoundedSemaphore(32)
        super().__init__(address, handler_factory(application))

    def handle_error(self, request, client_address):
        pass  # Never emit arbitrary upstream/credential-bearing exception text.

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            request.close()
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


class MetricsServer(Server):
    def __init__(self,address,snapshot):
        super().__init__(address,snapshot,handler_factory=gate_metrics.handler)


@contextlib.contextmanager
def metrics_listener(database,host=None,port=18083):
    if host is None:
        yield
        return
    with MetricsServer((host,port),gate_metrics.Snapshot(database)) as server:
        thread=threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:yield server
        finally:
            server.shutdown()
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', default='data/repo-triage/inbox.sqlite')
    parser.add_argument('--env-file', required=True)
    parser.add_argument('--auth-file', required=True, help='Private JSON with a generated access_key, never sent to the browser')
    parser.add_argument('--origin', required=True)
    parser.add_argument('--port', type=int, default=18082)
    parser.add_argument('--host', choices=('127.0.0.1','0.0.0.0'), default='127.0.0.1')
    parser.add_argument('--metrics-host', choices=('127.0.0.1','0.0.0.0'), help='Enable a separate metrics-only listener on this address (disabled by default)')
    parser.add_argument('--metrics-port', type=int, default=18083)
    parser.add_argument('--publish-reviews', action='store_true', help='Display automatic submission mode; must match the scheduler publication setting')
    args = parser.parse_args()
    triage.load_environment(args.env_file)
    app = Application(args.db, args.auth_file, triage.api_from_env(), args.origin, auto_publish=args.publish_reviews)
    with Server((args.host, args.port), app) as server, metrics_listener(args.db,args.metrics_host,args.metrics_port):
        print('Repository review console listening', flush=True)
        server.serve_forever()


if __name__ == '__main__':
    main()
