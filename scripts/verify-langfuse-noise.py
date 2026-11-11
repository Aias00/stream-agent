#!/usr/bin/env python3
"""Verify Langfuse-only noise filtering using labelled synthetic OTLP spans, no model/tool execution.
Requires LANGFUSE_AUTH (base64 public:secret) and optional OTLP_URL / LANGFUSE_URL.
"""
import json, os, time, uuid, urllib.request, urllib.parse

def main():
    auth=os.environ['LANGFUSE_AUTH'];trace=uuid.uuid4().hex;now=time.time_ns()
    http=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def attrs(values):return [{'key':k,'value':{'stringValue':v}} for k,v in values.items()]
    def span(name,values,status=1):return {'traceId':trace,'spanId':uuid.uuid4().hex[:16],'name':name,'kind':1,'startTimeUnixNano':str(now),'endTimeUnixNano':str(now+1000000),'attributes':attrs(values|{'test.synthetic':'true'}),'status':{'code':status}}
    normal={'outcome':'SUCCESS','exception':'none'}
    dropped=[('stream-agent',span('http get /api/v1/tasks/{id}',normal)),('stream-agent',span('http get /actuator/prometheus',normal)),('stream-agent',span('http post /api/account/conversations/{id}/channels/{channel}/devices/{device}/ack',normal)),('stream-agent',span('task workflow-coordinator.wake',normal))]
    retained=[('stream-agent',span('agent.filter.synthetic',normal)),('stream-agent',span('http post /api/v3/tasks',normal)),('stream-agent',span('http get /api/v1/tasks/{id}',{'outcome':'SERVER_ERROR','exception':'none'},2)),('stream-agent',span('http get /api/v1/tasks/{id}',normal|{'exception':'IOException'})),('another-service',span('http get /api/v1/tasks/{id}',normal)),('stream-agent',span('task unknown-maintenance',normal))]
    cases=dropped+retained
    body={'resourceSpans':[{'resource':{'attributes':attrs({'service.name':service})},'scopeSpans':[{'scope':{'name':'stream-agent-noise-filter-verification'},'spans':[value]}]} for service,value in cases]}
    req=urllib.request.Request(os.environ.get('OTLP_URL','http://127.0.0.1:4318')+'/v1/traces',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'})
    with http.open(req,timeout=10) as response:assert response.status==200
    query=urllib.parse.urlencode({'limit':100,'fields':'core,basic','filter':json.dumps([{'type':'string','column':'traceId','operator':'=','value':trace}])})
    expected={value['spanId'] for _,value in retained};found=set()
    for _ in range(40):
        req=urllib.request.Request(os.environ.get('LANGFUSE_URL','http://127.0.0.1:3100')+'/api/public/v2/observations?'+query,headers={'Authorization':'Basic '+auth})
        with http.open(req,timeout=15) as response:found={item['id'] for item in json.load(response)['data']}
        if found==expected:break
        time.sleep(1)
    if found!=expected:raise RuntimeError('Noise filter verification failed: retained=%d expected=%d'%(len(found),len(expected)))
    print(json.dumps({'status':'PASSED','submitted':len(cases),'dropped':len(dropped),'retained':len(found),'trace_id':trace,'model_calls_created':0,'tool_calls_created':0}))
if __name__=='__main__':main()
