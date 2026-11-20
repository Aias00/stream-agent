"""Bounded standard-library transport. No implicit retries or remote cancellation."""
import email.utils
import http.client
import json
import re
import time
from dataclasses import dataclass
from urllib.parse import urlsplit


class StreamAgentError(Exception):
    def __init__(self, code, *, status=None, reason=None, retryable=False, retry_after_seconds=0):
        super().__init__('stream-agent: ' + code)
        self.code = code
        self.status = status
        self.reason = reason
        self.retryable = retryable
        self.retry_after_seconds = retry_after_seconds


@dataclass(frozen=True)
class Identity:
    tenant: str
    subject: str

    def __post_init__(self):
        for value in (self.tenant, self.subject):
            if not isinstance(value, str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}', value):
                raise StreamAgentError('INVALID_IDENTITY')


@dataclass(frozen=True)
class SseFrame:
    event: str
    id: str
    data: str


def _pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate key')
        result[key] = value
    return result


def _invalid_constant(_):
    raise ValueError('invalid constant')


def _json(raw):
    try:
        value = json.loads(raw.decode('utf-8'), object_pairs_hook=_pairs, parse_constant=_invalid_constant)
        if not isinstance(value, dict):
            raise ValueError('not object')
        return value
    except (ValueError, UnicodeError, RecursionError):
        raise StreamAgentError('INVALID_JSON') from None


class Client:
    """Application HTTP client. Identity=None explicitly selects application-only scope."""
    def __init__(self, origin, api_key, identity=None, *, allow_insecure_loopback=False,
                 timeout=15, max_response_bytes=1048576, max_request_bytes=1048576,
                 max_stream_bytes=8 * 1024 * 1024, max_frame_bytes=131072,
                 max_frames=8192, max_stream_seconds=180):
        try:
            parsed = urlsplit(origin)
            port = parsed.port
            if (not isinstance(origin, str) or re.search(r'[\x00-\x20\x7f\\]', origin)
                    or parsed.username is not None or parsed.password is not None
                    or parsed.path not in ('', '/') or parsed.query or parsed.fragment
                    or not parsed.hostname or '?' in origin or '#' in origin
                    or not (parsed.scheme == 'https' or parsed.scheme == 'http'
                            and allow_insecure_loopback and parsed.hostname in ('localhost', '127.0.0.1', '::1'))):
                raise ValueError()
        except (ValueError, TypeError, AttributeError):
            raise StreamAgentError('INVALID_ORIGIN') from None
        if not isinstance(api_key, str) or not re.fullmatch(r'[\x21-\x7e]{1,8192}', api_key):
            raise StreamAgentError('INVALID_CREDENTIAL')
        if identity is not None and not isinstance(identity, Identity):
            raise StreamAgentError('INVALID_IDENTITY')
        for value, ceiling in ((timeout, 600), (max_response_bytes, 8 * 1024 * 1024),
                               (max_request_bytes, 1048576), (max_stream_bytes, 64 * 1024 * 1024),
                               (max_frame_bytes, 1048576), (max_frames, 65536), (max_stream_seconds, 600)):
            if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= ceiling:
                raise StreamAgentError('INVALID_CONFIGURATION')
        self.origin = origin.rstrip('/')
        self.identity = identity
        self._key = api_key
        self._parsed, self._port = parsed, port
        self.timeout, self.max_response_bytes, self.max_request_bytes = timeout, max_response_bytes, max_request_bytes
        self.max_stream_bytes, self.max_frame_bytes = max_stream_bytes, max_frame_bytes
        self.max_frames, self.max_stream_seconds = max_frames, max_stream_seconds
        from .platform import ContextResources, V2Tasks, WorkItems, TaskDeliveryTools, ApplicationConversations
        self.context_resources = ContextResources(self)
        self.tasks = V2Tasks(self)
        self.work_items = WorkItems(self)
        self.delivery_tools = TaskDeliveryTools(self, 2)
        self.conversations = ApplicationConversations(self)

    def _headers(self, accept, key=None):
        headers = {'X-API-Key': self._key, 'Accept': accept}
        if self.identity is not None:
            headers.update({'X-Agent-Tenant': self.identity.tenant, 'X-Agent-Subject': self.identity.subject})
        if key is not None:
            if not isinstance(key, str) or not re.fullmatch(r'[A-Za-z0-9_.:-]{1,128}', key):
                raise StreamAgentError('INVALID_REQUEST')
            headers['Idempotency-Key'] = key
        return headers

    def _open(self, method, path, body=None, key=None, *, cursor=None, events=False):
        # Callers are SDK route builders, never untrusted target URLs.
        headers = self._headers('text/event-stream' if events else 'application/json', key)
        if cursor is not None:
            headers['Last-Event-ID'] = cursor
        data = None
        if body is not None:
            if not isinstance(body, dict):
                raise StreamAgentError('INVALID_REQUEST')
            try:
                data = json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(',', ':')).encode('utf-8')
            except (ValueError, TypeError, UnicodeError, RecursionError):
                raise StreamAgentError('INVALID_REQUEST') from None
            if len(data) > self.max_request_bytes:
                raise StreamAgentError('REQUEST_BUDGET')
            headers['Content-Type'] = 'application/json'
        connection_type = http.client.HTTPSConnection if self._parsed.scheme == 'https' else http.client.HTTPConnection
        conn = connection_type(self._parsed.hostname, self._port, timeout=self.timeout)
        try:
            conn.connect()
            conn._stream_agent_socket = conn.sock
            conn.request(method, path, body=data, headers=headers)
            response = conn.getresponse()
            return conn, response
        except (OSError, http.client.HTTPException):
            conn.close()
            raise StreamAgentError('TRANSPORT_INTERRUPTED', retryable=True) from None

    @staticmethod
    def _remaining(conn, deadline):
        seconds = deadline - time.monotonic()
        if seconds <= 0:
            raise StreamAgentError('TIMEOUT', retryable=True)
        active_socket = conn.sock or getattr(conn, '_stream_agent_socket', None)
        if active_socket is not None and active_socket.fileno() >= 0:
            active_socket.settimeout(seconds)

    def _read(self, conn, response, deadline, limit):
        chunks, size = [], 0
        while True:
            self._remaining(conn, deadline)
            chunk = response.read1(min(8192, limit - size + 1))
            if not chunk:
                return b''.join(chunks)
            size += len(chunk)
            if size > limit:
                raise StreamAgentError('RESPONSE_TOO_LARGE')
            chunks.append(chunk)

    def _problem(self, response, raw):
        delay, reason = 1, None
        retryable = response.status in (429, 502, 503, 504)
        header = response.getheader('Retry-After')
        try:
            delay = int(header) if re.fullmatch(r'[0-9]+', header or '') else email.utils.parsedate_to_datetime(header).timestamp() - time.time()
        except (ValueError, TypeError, OverflowError):
            pass
        if len(raw) <= 8192:
            try:
                value = _json(raw)
                code = value.get('code')
                if isinstance(code, str) and re.fullmatch(r'[A-Z_]{1,100}', code):
                    reason = code
                if value.get('retryable') is False:
                    retryable = False
                seconds = value.get('retry_after_seconds')
                if header is None and type(seconds) is int and seconds >= 0:
                    delay = seconds
            except StreamAgentError:
                pass
        raise StreamAgentError('HTTP_ERROR', status=response.status, reason=reason,
                               retryable=retryable, retry_after_seconds=max(0, min(3600, delay)))

    def _request(self, method, path, body=None, key=None):
        deadline = time.monotonic() + self.timeout
        conn, response = self._open(method, path, body, key)
        try:
            raw = self._read(conn, response, deadline, self.max_response_bytes)
            if not 200 <= response.status < 300:
                self._problem(response, raw)
            if response.getheader('Content-Type', '').split(';', 1)[0].strip().lower() != 'application/json':
                raise StreamAgentError('INVALID_JSON')
            return _json(raw)
        except (OSError, http.client.HTTPException):
            raise StreamAgentError('TRANSPORT_INTERRUPTED', retryable=True) from None
        finally:
            response.close()
            conn.close()

    def _events(self, path, cursor=None):
        """Yield complete bounded frames. Generator.close() only closes local observation."""
        deadline = time.monotonic() + self.max_stream_seconds
        conn, response = self._open('GET', path, cursor=cursor, events=True)
        try:
            if response.status != 200:
                self._problem(response, self._read(conn, response, deadline, self.max_response_bytes))
            if response.getheader('Content-Type', '').split(';', 1)[0].strip().lower() != 'text/event-stream':
                raise StreamAgentError('INVALID_CONTENT_TYPE')
            line, data, event, event_id = bytearray(), [], 'message', None
            total = frame_bytes = frames = 0
            first, cr = True, False
            while True:
                self._remaining(conn, deadline)
                chunk = response.read1(8192)
                if not chunk:
                    # Validate UTF-8 even in an incomplete final line, but never deliver it.
                    line.decode('utf-8', errors='strict')
                    break
                total += len(chunk)
                if total > self.max_stream_bytes:
                    raise StreamAgentError('READ_BUDGET')
                for byte in chunk:
                    frame_bytes += 1
                    if frame_bytes > self.max_frame_bytes:
                        raise StreamAgentError('READ_BUDGET')
                    if cr:
                        cr = False
                        if byte == 10:
                            continue
                    if byte not in (10, 13):
                        line.append(byte)
                        continue
                    cr = byte == 13
                    text = line.decode('utf-8', errors='strict')
                    line.clear()
                    if first:
                        first = False
                        text = text.lstrip('\ufeff') if text.startswith('\ufeff') else text
                    if not text:
                        frames += 1
                        if frames > self.max_frames:
                            raise StreamAgentError('READ_BUDGET')
                        if data:
                            yield SseFrame(event, event_id, '\n'.join(data))
                        data, event, event_id, frame_bytes = [], 'message', None, 0
                    elif not text.startswith(':'):
                        field, _, value = text.partition(':')
                        if value.startswith(' '):
                            value = value[1:]
                        if field == 'data':
                            data.append(value)
                        elif field == 'event':
                            event = value
                        elif field == 'id':
                            if '\0' in value:
                                raise StreamAgentError('INVALID_CURSOR')
                            event_id = value
        except UnicodeError:
            raise StreamAgentError('INVALID_UTF8') from None
        except (OSError, http.client.HTTPException):
            raise StreamAgentError('TRANSPORT_INTERRUPTED', retryable=True) from None
        finally:
            response.close()
            conn.close()
