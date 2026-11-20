"""Explicit controller-route facades. Business JSON schemas remain application-owned."""
import re
from .client import StreamAgentError


def _uuid(value):
    if not isinstance(value, str) or not re.fullmatch(r'[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}', value):
        raise StreamAgentError('INVALID_REQUEST')
    return value


def _identifier(value, maximum):
    if not isinstance(value, str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,%d}' % (maximum-1), value):
        raise StreamAgentError('INVALID_REQUEST')
    return value


def _cursor(id, cursor):
    if cursor is not None:
        if not isinstance(cursor, str) or not re.fullmatch(re.escape(_uuid(id)) + r':[1-9][0-9]{0,18}', cursor) or int(cursor.split(':')[1]) > 9223372036854775807:
            raise StreamAgentError('INVALID_CURSOR')
    return cursor


class _Group:
    def __init__(self, client):
        self.client = client

    def _call(self, method, path, body=None, key=None, *, require_body=False, require_key=False):
        if require_body and not isinstance(body, dict) or require_key and key is None:
            raise StreamAgentError('INVALID_REQUEST')
        if path.startswith('/api/v1/conversations') and self.client.identity is None:
            raise StreamAgentError('INVALID_IDENTITY')
        return self.client._request(method, path, body, key)


class ContextResources(_Group):
    def upload(self, body, key):
        return self._call('POST', f'/api/v1/context-resources', body, key, require_body=True, require_key=True)

    def get(self, id):
        return self._call('GET', f'/api/v1/context-resources/{_uuid(id)}', None, None, require_body=False, require_key=False)

    def content(self, id):
        return self._call('GET', f'/api/v1/context-resources/{_uuid(id)}/content', None, None, require_body=False, require_key=False)

    def release(self, id):
        return self._call('POST', f'/api/v1/context-resources/{_uuid(id)}/release', None, None, require_body=False, require_key=False)

    def delete(self, id):
        return self._call('DELETE', f'/api/v1/context-resources/{_uuid(id)}', None, None, require_body=False, require_key=False)

    def forget(self, id):
        return self._call('DELETE', f'/api/v1/context-resources/{_uuid(id)}/history', None, None, require_body=False, require_key=False)

    def usage(self):
        return self._call('GET', f'/api/v1/context-resources/usage', None, None, require_body=False, require_key=False)



class V2Tasks(_Group):
    def capabilities(self):
        return self._call('GET', f'/api/v2/capabilities', None, None, require_body=False, require_key=False)

    def capability(self, id, version):
        return self._call('GET', f'/api/v2/capabilities/{_identifier(id, 100)}?version={_identifier(version, 32)}', None, None, require_body=False, require_key=False)

    def submit(self, body, key):
        return self._call('POST', f'/api/v2/tasks', body, key, require_body=True, require_key=True)

    def get(self, id):
        return self._call('GET', f'/api/v2/tasks/{_uuid(id)}', None, None, require_body=False, require_key=False)

    def execution(self, id):
        return self._call('GET', f'/api/v2/tasks/{_uuid(id)}/execution', None, None, require_body=False, require_key=False)

    def usage(self, id):
        return self._call('GET', f'/api/v2/tasks/{_uuid(id)}/usage', None, None, require_body=False, require_key=False)

    def result(self, id):
        return self._call('GET', f'/api/v2/tasks/{_uuid(id)}/result', None, None, require_body=False, require_key=False)

    def cancel(self, id, body, key):
        return self._call('POST', f'/api/v2/tasks/{_uuid(id)}/cancel', body, key, require_body=True, require_key=True)

    def events(self, id, cursor=None, preview=False, consumer=None):
        _uuid(id)
        _cursor(id, cursor)
        if type(preview) is not bool or consumer is not None and (not isinstance(consumer, str) or not re.fullmatch(r'[a-z0-9][a-z0-9_-]{0,63}', consumer)):
            raise StreamAgentError('INVALID_REQUEST')
        return self.client._events('/api/v2/tasks/' + id + '/events?preview=' + str(preview).lower() + ('' if consumer is None else '&consumer=' + consumer), cursor)


class WorkItems(_Group):
    def create(self, body, key):
        return self._call('POST', f'/api/v1/work-items', body, key, require_body=True, require_key=True)

    def get(self, id):
        return self._call('GET', f'/api/v1/work-items/{_uuid(id)}', None, None, require_body=False, require_key=False)

    def input(self, id, input):
        return self._call('GET', f'/api/v1/work-items/{_uuid(id)}/inputs/{_uuid(input)}', None, None, require_body=False, require_key=False)

    def append(self, id, body, key):
        return self._call('POST', f'/api/v1/work-items/{_uuid(id)}/inputs', body, key, require_body=True, require_key=True)

    def execute(self, id, input, body):
        return self._call('POST', f'/api/v1/work-items/{_uuid(id)}/inputs/{_uuid(input)}/execute', body, None, require_body=True, require_key=False)

    def recovery(self, id, body, key):
        return self._call('POST', f'/api/v1/work-items/{_uuid(id)}/recovery', body, key, require_body=True, require_key=True)

    def retry(self, id, input, body, key):
        return self._call('POST', f'/api/v1/work-items/{_uuid(id)}/inputs/{_uuid(input)}/retry', body, key, require_body=True, require_key=True)

    def transition(self, id, body, key):
        return self._call('POST', f'/api/v1/work-items/{_uuid(id)}/transitions', body, key, require_body=True, require_key=True)

    def list(self, cursor=None, limit=50):
        if type(limit) is not int or not 1 <= limit <= 100:
            raise StreamAgentError('INVALID_REQUEST')
        return self._call('GET', '/api/v1/work-items?' + ('' if cursor is None else 'cursor=' + _uuid(cursor) + '&') + 'limit=' + str(limit))


class TaskDeliveryTools(_Group):
    def __init__(self, client, protocol=2):
        super().__init__(client)
        if type(protocol) is not int or protocol not in (1, 2):
            raise StreamAgentError('INVALID_REQUEST')
        self.protocol = protocol

    def prepare(self, task, body, key):
        return self._call('POST', f'/api/v{self.protocol}/tasks/{_uuid(task)}/delivery-tools', body, key, require_body=True, require_key=True)

    def start(self, task, operation):
        return self._call('POST', f'/api/v{self.protocol}/tasks/{_uuid(task)}/delivery-tools/{_uuid(operation)}/start', None, None, require_body=False, require_key=False)

    def receipt(self, task, operation, body):
        return self._call('POST', f'/api/v{self.protocol}/tasks/{_uuid(task)}/delivery-tools/{_uuid(operation)}/receipt', body, None, require_body=True, require_key=False)

    def get(self, task, operation):
        return self._call('GET', f'/api/v{self.protocol}/tasks/{_uuid(task)}/delivery-tools/{_uuid(operation)}', None, None, require_body=False, require_key=False)



class ApplicationConversations(_Group):
    def create(self, body, key):
        return self._call('POST', f'/api/v1/conversations', body, key, require_body=True, require_key=True)

    def get(self, id):
        return self._call('GET', f'/api/v1/conversations/{_uuid(id)}', None, None, require_body=False, require_key=False)

    def turn(self, id, body, key):
        text = body.get('text') if isinstance(body, dict) else None
        if not isinstance(text, str) or not text.strip() or len(text.encode('utf-16-le', errors='surrogatepass')) // 2 > 4000:
            raise StreamAgentError('INVALID_REQUEST')
        return self._call('POST', f'/api/v1/conversations/{_uuid(id)}/turns', body, key, require_body=True, require_key=True)

    def get_turn(self, id, turn):
        return self._call('GET', f'/api/v1/conversations/{_uuid(id)}/turns/{_uuid(turn)}', None, None, require_body=False, require_key=False)

    def cancel_turn(self, id, turn):
        return self._call('POST', f'/api/v1/conversations/{_uuid(id)}/turns/{_uuid(turn)}/cancel', None, None, require_body=False, require_key=False)

    def close(self, id):
        return self._call('POST', f'/api/v1/conversations/{_uuid(id)}/close', None, None, require_body=False, require_key=False)

    def input(self, id, input):
        return self._call('GET', f'/api/v1/conversations/{_uuid(id)}/inputs/{_uuid(input)}', None, None, require_body=False, require_key=False)

    def submit_input(self, id, input, key):
        return self._call('POST', f'/api/v1/conversations/{_uuid(id)}/inputs/{_uuid(input)}/submit', None, key, require_body=False, require_key=True)

    def deliveries(self, id):
        return self._call('GET', f'/api/v1/conversations/{_uuid(id)}/deliveries', None, None, require_body=False, require_key=False)

    def ack(self, id, delivery):
        return self._call('POST', f'/api/v1/conversations/{_uuid(id)}/deliveries/{_uuid(delivery)}/ack', None, None, require_body=False, require_key=False)

    def events(self, id, cursor=None):
        _uuid(id)
        _cursor(id, cursor)
        if self.client.identity is None:
            raise StreamAgentError('INVALID_IDENTITY')
        return self.client._events('/api/v1/conversations/' + id + '/events', cursor)
