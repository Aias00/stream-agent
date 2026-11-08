"""Reusable pressure policy over host-owned durable state and serialized calls.

load/save callbacks must preserve state and be protected by the host's writer
lock. This client gate is not a distributed lease or the server's quota ledger.
"""
from dataclasses import dataclass
import re
import time

@dataclass(frozen=True)
class PressurePolicy:
    intake_high:int=64
    intake_low:int=32
    dispatch_high:int=4
    dispatch_low:int=2
    retry_limit:int=1
    cooldown_seconds:int=30
    def __post_init__(self):
        values=(self.intake_high,self.intake_low,self.dispatch_high,self.dispatch_low,self.retry_limit,self.cooldown_seconds)
        if any(type(n) is not int for n in values) or not 0<=self.intake_low<self.intake_high or not 0<=self.dispatch_low<self.dispatch_high or self.retry_limit<1 or not 1<=self.cooldown_seconds<=300:raise ValueError('INVALID_PRESSURE_POLICY')

class PressureGate:
    def __init__(self,load,save,policy=PressurePolicy(),clock=time.time):self.load=load;self.save=save;self.policy=policy;self.clock=clock
    def intake(self,pending):
        self.count(pending)
        state=self.load();p=self.policy
        paused=pending>p.intake_low if state.get('intake_paused',False) else pending>=p.intake_high
        state.update(intake_paused=paused,pending=pending,backlog_high=p.intake_high,backlog_low=p.intake_low);self.save(state)
        return not paused
    @staticmethod
    def count(value):
        if type(value) is not int or value<0:raise ValueError('INVALID_PRESSURE_COUNT')
    def allow(self,occupied,retries=0,retry=False,pending=None):
        self.count(occupied);self.count(retries)
        if pending is not None:self.count(pending)
        state=self.load();p=self.policy
        paused=occupied>p.dispatch_low if state.get('dispatch_paused',False) else occupied>=p.dispatch_high
        state.update(dispatch_paused=paused,inflight=occupied,retry_inflight=retries,dispatch_high=p.dispatch_high,dispatch_low=p.dispatch_low,retry_limit=p.retry_limit)
        if pending is not None:state['pending']=pending
        self.save(state)
        return not paused and self.clock()>=state.get('capacity_retry_at',0) and (not retry or retries<p.retry_limit)
    def known_rejection(self,key):return key in self.load().get('rejected_keys',[])
    def rejected(self,status,reason='CAPACITY_UNAVAILABLE',retry_after=None,key=None):
        if status not in (429,503):return
        if not isinstance(reason,str) or not re.fullmatch(r'[A-Z_]{1,100}',reason):reason='CAPACITY_UNAVAILABLE'
        state=self.load();failures=min(8,state.get('capacity_rejections',0)+1)
        delay=max(min(300,self.policy.cooldown_seconds*2**(failures-1)),min(3600,retry_after) if type(retry_after) is int and retry_after>=0 else 0)
        if key:state['rejected_keys']=list(dict.fromkeys(state.get('rejected_keys',[])+[key]))[-128:]
        state.update(capacity_retry_at=max(state.get('capacity_retry_at',0),self.clock()+delay),capacity_rejections=failures,capacity_reason=reason);self.save(state)
    def accepted(self,key=None):
        state=self.load();state.update(capacity_rejections=0,capacity_reason=None,capacity_retry_at=0)
        if key:state['rejected_keys']=[k for k in state.get('rejected_keys',[]) if k!=key]
        self.save(state)
