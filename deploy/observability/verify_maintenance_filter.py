"""Verify the real maintenance filter against an isolated Collector debug sink.
No model calls, production trace ingestion, credentials or database access.
"""
import argparse,json,pathlib,subprocess,tempfile,time,urllib.request,uuid,socket
p=argparse.ArgumentParser();p.add_argument('--docker-context',default='colima-otel');args=p.parse_args()
docker=['docker','--context',args.docker_context]
root=pathlib.Path(__file__).resolve().parent
config=(root/'collector.langfuse-local.yml').read_text();start=config.index('  filter/langfuse_maintenance:');end=config.index('  batch:',start)
image=subprocess.check_output(docker+['inspect','stream-agent-langfuse-collector-1','--format','{{.Config.Image}}'],text=True).strip()
with socket.socket() as s:s.bind(('127.0.0.1',0));port=s.getsockname()[1]
name='stream-agent-maintenance-probe-'+uuid.uuid4().hex[:10]
with tempfile.TemporaryDirectory(prefix='.filter-probe-',dir=root) as directory:
 file=pathlib.Path(directory)/'config.yml'
 file.write_text('receivers:\n  otlp:\n    protocols:\n      http:\n        endpoint: 0.0.0.0:4318\nprocessors:\n'+config[start:end]+'exporters:\n  debug:\n    verbosity: detailed\nservice:\n  pipelines:\n    traces:\n      receivers: [otlp]\n      processors: [filter/langfuse_maintenance]\n      exporters: [debug]\n');file.chmod(0o644)
 try:
  subprocess.run(docker+['run','-d','--name',name,'-v',str(file)+':/etc/otelcol/config.yml:ro','-p',f'127.0.0.1:{port}:4318',image,'--config=/etc/otelcol/config.yml'],check=True,capture_output=True)
  now=time.time_ns()
  def span(label,error=False):
   return {'traceId':uuid.uuid4().hex,'spanId':uuid.uuid4().hex[:16],'name':label,'kind':1,'startTimeUnixNano':str(now),'endTimeUnixNano':str(now+1000000),'attributes':[{'key':'outcome','value':{'stringValue':'ERROR' if error else 'SUCCESS'}},{'key':'exception','value':{'stringValue':'failure' if error else 'none'}}],'status':{'code':2 if error else 1}}
  dropped=['task workflow-coordinator.wake','task workflow-notifications.reconnect','task task-metrics.collect','task context-history-maintenance.cleanup']
  kept=['agent.run','agent.model.request','agent.tool.call']
  body={'resourceSpans':[{'resource':{'attributes':[{'key':'service.name','value':{'stringValue':'stream-agent'}}]},'scopeSpans':[{'spans':[span(n) for n in dropped+kept]+[span('task workflow-coordinator.wake',True)]}]}]}
  http=urllib.request.build_opener(urllib.request.ProxyHandler({}))
  for _ in range(30):
   try:
    with http.open(urllib.request.Request(f'http://127.0.0.1:{port}/v1/traces',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'}),timeout=2) as response:assert response.status==200
    break
   except OSError:time.sleep(.3)
  else:raise RuntimeError('Probe collector unavailable')
  for _ in range(20):
   logs=subprocess.check_output(docker+['logs',name],stderr=subprocess.STDOUT,text=True)
   if all('Name           : '+n in logs for n in kept):break
   time.sleep(.2)
  assert all('Name           : '+n in logs for n in kept), 'Agent spans missing'
  assert logs.count('Name           : task workflow-coordinator.wake')==1, 'Successful wrapper leaked or error was dropped'
  assert all('Name           : '+n not in logs for n in dropped[1:]), 'Maintenance wrapper leaked'
  print(json.dumps({'status':'PASSED','successful_maintenance_dropped':len(dropped),'error_preserved':True,'agent_spans_preserved':len(kept)}))
 finally:subprocess.run(docker+['rm','-f',name],capture_output=True)
