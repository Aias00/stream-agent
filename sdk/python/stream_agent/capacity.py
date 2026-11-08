"""Common advisory capacity admission. request is an authenticated host HTTP callback.

No business entities, database, sleeping, submission or automatic retries here.
The server remains authoritative; a snapshot is not a distributed reservation.
"""
def validate_capacity(value):
    def integer(n):return type(n) is int and 0<=n<=2147483647
    if not isinstance(value,dict) or value.get('protocol_version')!='1' or value.get('advisory') is not True:raise ValueError('INVALID_CAPACITY')
    for name in ('tasks','executions'):
        item=value.get(name)
        if not isinstance(item,dict) or item.get('resource')!=name or not all(integer(item.get(k)) for k in ('active','limit','available')):raise ValueError('INVALID_CAPACITY')
        if item['limit']<1 or item['available']!=max(0,item['limit']-item['active']) or item.get('can_submit') is not (item['available']>0):raise ValueError('INVALID_CAPACITY')
    if not integer(value.get('max_running')) or value['max_running']<1 or not integer(value.get('dispatch_available')) or value['dispatch_available']>value['max_running']:raise ValueError('INVALID_CAPACITY')
    return value

class CapacityGate:
    def __init__(self,request):self.request=request;self.snapshot=None;self.consumed=0
    def allow(self,kind='tasks',units=1):
        if kind not in ('tasks','executions') or type(units) is not int or units<1:raise ValueError('INVALID_CAPACITY_REQUEST')
        if self.snapshot is None:self.snapshot=validate_capacity(self.request('GET','/api/v1/capacity'))
        return self.snapshot[kind]['can_submit'] and self.snapshot['dispatch_available']-self.consumed>=units
    def reserve(self,units=1):
        if type(units) is not int or units<1:raise ValueError('INVALID_CAPACITY_REQUEST')
        self.consumed+=units
