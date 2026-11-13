"""Isolated OTLP queue crash/recovery test; requires LANGFUSE_AUTH, never calls a model."""
import argparse
import pathlib,subprocess,os,json,time,uuid,urllib.request,urllib.parse,re,tempfile
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--docker-context')
parser.add_argument('--network',required=True,help='Docker network containing the Langfuse web service')
parser.add_argument('--export-endpoint',default='http://web:3000/api/public/otel')
parser.add_argument('--langfuse-url',default='http://127.0.0.1:3100')
parser.add_argument('--http-port',type=int,default=14318)
parser.add_argument('--metrics-port',type=int,default=18889)
parser.add_argument('--output',type=pathlib.Path)
args=parser.parse_args()
if not os.environ.get('LANGFUSE_AUTH'):parser.error('Set LANGFUSE_AUTH in the environment')
root=pathlib.Path(__file__).resolve().parents[2]
workspace=tempfile.TemporaryDirectory(prefix='.collector-queue-probe-',dir=pathlib.Path.cwd())
directory=pathlib.Path(workspace.name)
env=os.environ.copy();docker=['docker']+(['--context',args.docker_context] if args.docker_context else [])
tag=uuid.uuid4().hex[:12];container='sa-ci-collector-queue-'+tag;volume=container+'-data';http=urllib.request.build_opener(urllib.request.ProxyHandler({}))
config=root/'deploy/observability/collector.langfuse-local.yml'
original=config.read_text().replace('http://web:3000/api/public/otel',args.export_endpoint).replace('send_batch_size: 128','send_batch_size: 1\n    send_batch_max_size: 1').replace('num_consumers: 2','num_consumers: 1');path=directory/'config.yml'
trace=uuid.uuid4().hex;now=time.time_ns();spans=[{'traceId':trace,'spanId':uuid.uuid4().hex[:16],'name':'agent.queue.synthetic','kind':1,'startTimeUnixNano':str(now),'endTimeUnixNano':str(now+1000000),'attributes':[{'key':'test.synthetic','value':{'boolValue':True}}],'status':{'code':2}} for _ in range(4)]
def run(args):return subprocess.run(docker+args,env=env,check=True,capture_output=True,text=True)
def start():
 run(['run','--pull=never','-d','--name',container,'--network',args.network,'-v',str(path)+':/etc/otelcol/config.yml:ro','-v',volume+':/var/lib/otelcol','-e','LANGFUSE_AUTH','-e','LANGFUSE_DECISION_WAIT=1s','-p',f'127.0.0.1:{args.http_port}:4318','-p',f'127.0.0.1:{args.metrics_port}:8888','otel/opentelemetry-collector-contrib:0.123.0','--config=/etc/otelcol/config.yml'])
 for _ in range(30):
  try:
   with http.open(f'http://127.0.0.1:{args.metrics_port}/metrics',timeout=2) as r:return r.read().decode()
  except OSError:time.sleep(.5)
 raise RuntimeError('Probe collector not ready')
try:
 run(['volume','create',volume]);run(['run','--pull=never','--rm','--name',container+'-init','--user','0:0','-v',volume+':/var/lib/otelcol','busybox:1.37','sh','-c','mkdir -p /var/lib/otelcol/queue && chown -R 10001:10001 /var/lib/otelcol'])
 path.write_text(original.replace(args.export_endpoint,'http://127.0.0.1:1/api/public/otel'));path.chmod(0o644);start()
 body={'resourceSpans':[{'resource':{'attributes':[{'key':'service.name','value':{'stringValue':'stream-agent'}}]},'scopeSpans':[{'scope':{'name':'queue-crash-verification'},'spans':spans}]}]}
 with http.open(urllib.request.Request(f'http://127.0.0.1:{args.http_port}/v1/traces',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'}),timeout=10) as r:assert r.status==200
 for _ in range(20):
  with http.open(f'http://127.0.0.1:{args.metrics_port}/metrics',timeout=5) as r:metrics=r.read().decode()
  queued=[float(line.rsplit(' ',1)[1]) for line in metrics.splitlines() if line.startswith('otelcol_exporter_queue_size{')]
  if queued and max(queued)>0:break
  time.sleep(.5)
 else:raise RuntimeError('Persistent queue did not retain test spans')
 run(['kill','--signal','KILL',container]);run(['rm',container]);print('Collector killed with queued spans; restarting same persistent volume',flush=True)
 path.write_text(original);start()
 query=urllib.parse.urlencode({'limit':100,'fields':'core,basic','filter':json.dumps([{'type':'string','column':'traceId','operator':'=','value':trace}])})
 for _ in range(40):
  with http.open(urllib.request.Request(args.langfuse_url.rstrip('/')+'/api/public/v2/observations?'+query,headers={'Authorization':'Basic '+env['LANGFUSE_AUTH']}),timeout=15) as r:values=json.load(r)['data']
  if {v['id'] for v in values}=={s['spanId'] for s in spans}:break
  time.sleep(1)
 else:raise RuntimeError('Queued spans not recovered after crash')
 result={'status':'PASSED','submitted':4,'recovered_after_sigkill':len(values),'persistent_queue':True,'fsync':True,'retry_forever':True,'isolated_test_container':True,'model_calls':0,'github_writes':0}
 if args.output:
  args.output.write_text(json.dumps(result,indent=2)+'\n');args.output.chmod(0o600)
 print(json.dumps(result))
finally:
 subprocess.run(docker+['rm','-f',container,container+'-init'],capture_output=True)
 subprocess.run(docker+['volume','rm',volume],capture_output=True)

 workspace.cleanup()
