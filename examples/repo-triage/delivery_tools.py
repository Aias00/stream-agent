"""Task-bound delivery-tool permission. No local allow switch or raw gh fallback.

The platform freezes permissions at task acceptance and rechecks them at START.
Business GitHub guards and uncertain-receipt reconciliation remain mandatory.
"""
import json
import triage
import integration

class Tools:
    def __init__(self,store,api):
        self.store=store;self.api=api
        with store.db:store.db.execute('CREATE TABLE IF NOT EXISTS delivery_tool_bindings(event_id INTEGER NOT NULL,action TEXT NOT NULL,operation_path TEXT NOT NULL,PRIMARY KEY(event_id,action))')
    def prepare(self,row,action,parameters):
        path=integration.task_path(self.store,row['task_id'])+'/delivery-tools'
        key='review-delivery.'+triage.digest([row['event_key'],action,parameters])
        body={'tool':'github_review_submit','version':'1','operation':action,'resource':row['repo'],'parameters':parameters}
        value=self.api.request('POST',path,body,key)
        if value.get('status') not in ('PREPARED','STARTED','COMPLETED') or not isinstance(value.get('operation_id'),str) or not triage.re.fullmatch(r'[A-Za-z0-9_-]{1,128}',value['operation_id']):raise triage.AdapterError('DELIVERY_AUTHORIZATION_INVALID')
        operation_path=path+'/'+value['operation_id']
        with self.store.db:
            prior=self.store.db.execute('SELECT operation_path FROM delivery_tool_bindings WHERE event_id=? AND action=?',(row['id'],action)).fetchone()
            if prior and prior[0]!=operation_path:raise triage.AdapterError('DELIVERY_OPERATION_IDENTITY_CONFLICT')
            self.store.db.execute('INSERT OR IGNORE INTO delivery_tool_bindings VALUES(?,?,?)',(row['id'],action,operation_path))
        return operation_path,value
    def start(self,path):
        value=self.api.request('POST',path+'/start',{})
        if value.get('execute_once') is not True or value.get('status')!='STARTED':raise triage.AdapterError('DELIVERY_AUTHORIZATION_INVALID')
    def receipt(self,path,review):return self.api.request('POST',path+'/receipt',{'external_id':str(review['id'])})

    def reconciled(self,event,action,review):
        prior=self.store.db.execute('SELECT operation_path FROM delivery_tool_bindings WHERE event_id=? AND action=?',(event,action)).fetchone()
        if prior:self.receipt(prior[0],review)

class Denied:
    def reconciled(self,*args):return None
    def prepare(self,*args):raise triage.AdapterError('DELIVERY_TOOL_NOT_AUTHORIZED')
