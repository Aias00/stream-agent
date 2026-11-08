"""Explicit, versioned business integration contracts. No platform business policy."""
import copy
import json
import os
import re
from pathlib import Path

DEFAULT=Path(__file__).with_name('integration.json')

def document(path=None):
    source=Path(path or os.environ.get('REPO_TRIAGE_INTEGRATION_CONFIG') or DEFAULT).resolve()
    if source.stat().st_size>262144:raise ValueError('Integration manifest too large')
    def unique(pairs):
        result={}
        for key,value in pairs:
            if key in result:raise ValueError('Duplicate manifest field')
            result[key]=value
        return result
    value=json.loads(source.read_text(),object_pairs_hook=unique)
    if not isinstance(value,dict) or set(value)!={'schema_version','profiles'} or type(value['schema_version']) is not int or value['schema_version']!=1 or not isinstance(value['profiles'],dict):raise ValueError('Invalid integration manifest')
    return source,value

def profile(version,path=None):
    _,manifest=document(path)
    if version not in manifest['profiles']:raise ValueError('Capability version requires an explicit integration profile')
    value=copy.deepcopy(manifest['profiles'][version])
    allowed={'evidence','partitioned','evidence_characters','retry_delays','publication','files','prompts','review_mode'}
    if not isinstance(value,dict) or set(value)-allowed:raise ValueError('Unknown integration option')
    for flag in ('evidence','partitioned'):
        if type(value.get(flag)) is not bool:raise ValueError('Invalid integration feature')
    if value['partitioned'] and not value['evidence']:raise ValueError('Partitioned review requires evidence')
    if type(value.get('evidence_characters')) is not int or not 1000<=value['evidence_characters']<=48000:raise ValueError('Invalid evidence capacity')
    delays=value.get('retry_delays')
    if not isinstance(delays,list) or len(delays)>8 or any(type(x) is not int or not 1<=x<=86400 for x in delays):raise ValueError('Invalid retry delays')
    if value.get('publication') not in ('auto','comment_only'):raise ValueError('Invalid publication policy')
    prompts=value.get('prompts',{})
    if not isinstance(prompts,dict) or set(prompts)-{'partition','synthesis'} or any(not isinstance(x,str) or not x.strip() or len(x)>1000 for x in prompts.values()):raise ValueError('Invalid review prompt')
    if value.get('review_mode','partitioned' if value['partitioned'] else 'legacy') not in ('single','partitioned','legacy'):raise ValueError('Invalid review mode')
    if value.get('review_mode')=='single' and (not value['evidence'] or value['partitioned']):raise ValueError('Single review requires evidence without partitioning')
    files=value.get('files',{})
    if not isinstance(files,dict) or set(files)-{'agent','capability','client','tenant_policy','execution_profile','tool_policy'}:raise ValueError('Invalid integration file mapping')
    return value

def frozen(processor,row):
    db=processor.store.db
    with db:db.execute('CREATE TABLE IF NOT EXISTS review_integration_policy(event_id INTEGER PRIMARY KEY,document TEXT NOT NULL)')
    old=db.execute('SELECT document FROM review_integration_policy WHERE event_id=?',(row['id'],)).fetchone()
    if old:return json.loads(old['document'])
    # Existing submissions keep bundled compatibility policy; configuration changes
    # apply only before the first business execution boundary.
    accepted=bool(row['task_id'] or row['input_id'])
    if db.execute("SELECT 1 FROM sqlite_master WHERE name='review_plans'").fetchone():accepted=accepted or bool(db.execute('SELECT 1 FROM review_plans WHERE event_id=?',(row['id'],)).fetchone())
    policy=profile(processor.version,DEFAULT) if accepted else processor.policy
    policy=copy.deepcopy(policy);policy['_execution_version']=processor.version
    with db:db.execute('INSERT INTO review_integration_policy VALUES(?,?)',(row['id'],json.dumps(policy,sort_keys=True)))
    return copy.deepcopy(policy)

def node_protocol(node):
    protocol=node.get('protocol_version',1)
    if type(protocol) is not int or protocol not in (1,2):raise ValueError('Unsupported workflow leaf protocol')
    task=node.get('task_id')
    if not isinstance(task,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,128}',task):raise ValueError('Invalid workflow task identity')
    return '/api/v'+str(protocol)+'/tasks/'+task

def remember_protocol(store,task,protocol):
    node_protocol({'task_id':task,'protocol_version':protocol})
    with store.db:
        store.db.execute('CREATE TABLE IF NOT EXISTS review_task_protocol(task_id TEXT PRIMARY KEY,protocol INTEGER NOT NULL)')
        prior=store.db.execute('SELECT protocol FROM review_task_protocol WHERE task_id=?',(task,)).fetchone()
        if prior and prior[0]!=protocol:raise ValueError('Task protocol changed')
        store.db.execute('INSERT OR IGNORE INTO review_task_protocol VALUES(?,?)',(task,protocol))

def task_path(store,task):
    db=getattr(store,'db',store)
    protocol=1
    if db.execute("SELECT 1 FROM sqlite_master WHERE name='review_task_protocol'").fetchone():
        row=db.execute('SELECT protocol FROM review_task_protocol WHERE task_id=?',(task,)).fetchone()
        if row:protocol=row[0]
    return node_protocol({'task_id':task,'protocol_version':protocol})
