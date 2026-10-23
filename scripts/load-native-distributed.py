#!/usr/bin/env python3
# Owns only random agent_test_capacity_* databases and processes it starts. POSIX, Python 3.9+, Node 22+.
from pathlib import Path
import subprocess,os,json,uuid,socket,time,urllib.request,threading,hashlib,resource,tempfile,sys,signal
import argparse,shutil,stat
parser=argparse.ArgumentParser(description='Isolated, loopback-only six-process fake Agent capacity / Redis fault fixture')
parser.add_argument('--config',required=True,help='Private JSON: javaHome, jar, redisBinary, mysqlBinary, mysql {host,port,user,password}')
parser.add_argument('--connections',type=int,default=1000)
parser.add_argument('--idle-ms',type=int,default=10000)
parser.add_argument('--active-runs',type=int,default=32,help='Tasks per phase; uniform concurrency 16, hot-cold uses two pools of 16')
parser.add_argument('--activity-distribution',choices=['uniform','hot-cold'],default='uniform')
parser.add_argument('--activity-rounds',type=int,default=1,help='Sequential task batches per phase, bounded 1..100')
parser.add_argument('--phase-hold-ms',type=int,default=1000)
parser.add_argument('--timeout-seconds',type=int,default=900)
parser.add_argument('--report-parent',default=tempfile.gettempdir())
args=parser.parse_args()
if not 1<=args.connections<=20000 or not 1000<=args.idle_ms<=3600000 or not 0<=args.active_runs<=args.connections or not 0<=args.phase_hold_ms<=300000:parser.error('invalid bounded fixture load')
if not 60<=args.timeout_seconds<=7200 or args.idle_ms+3*args.phase_hold_ms>=args.timeout_seconds*1000-10000:parser.error('fixture timeout must cover idle and three phase holds, with a ten-second margin')
if not 1<=args.activity_rounds<=100:parser.error('activity-rounds must be between 1 and 100')
if args.activity_distribution=='hot-cold' and (args.active_runs<=16 or (args.connections+49)//50<args.active_runs-16+1):parser.error('hot-cold needs 16 hot sessions and distinct quiet tenants; increase connections or reduce active-runs')
nofile_hard=resource.getrlimit(resource.RLIMIT_NOFILE)[1]
try:nofile_target=int(os.environ.get('AGENT_NOFILE_LIMIT','65535'))
except ValueError:parser.error('AGENT_NOFILE_LIMIT must be a positive integer')
if nofile_target<1 or (nofile_hard!=resource.RLIM_INFINITY and nofile_target>nofile_hard):parser.error('requested AGENT_NOFILE_LIMIT exceeds the shell hard limit or is not positive')
resource.setrlimit(resource.RLIMIT_NOFILE,(nofile_target,nofile_hard))
configuration=Path(args.config);info=configuration.lstat()
if not stat.S_ISREG(info.st_mode) or info.st_uid!=os.getuid() or info.st_mode&0o077 or info.st_size>65536:parser.error('configuration must be a private regular file owned by this user')
config=json.loads(configuration.read_text());database=config['mysql']
if database['host'] not in ['127.0.0.1','localhost','::1'] or type(database['port']) is not int or not 1<=database['port']<=65535:parser.error('MySQL must use a loopback TCP address and valid port')
if not all(isinstance(database.get(key),str) and database[key] and not any(c in database[key] for c in '\r\n\0') for key in ['user','password']):parser.error('invalid private test credentials')
java=Path(config['javaHome'])/'bin/java';redisbin=Path(config['redisBinary']);mysql=Path(config['mysqlBinary']);source_jar=Path(config['jar'])
if not all(p.is_file() for p in [java,redisbin,redisbin.with_name('redis-cli'),mysql,source_jar]):parser.error('configured tool or JAR is unavailable')
workspace=Path(__file__).resolve().parents[1]
root=Path(tempfile.mkdtemp(prefix='native-capacity-',dir=args.report_parent));root.chmod(0o700);print(json.dumps({'stage':'fixture-created','evidenceDirectory':str(root)}),flush=True)
runner_snapshot=root/'load-native-distributed.py';runner_snapshot.write_bytes(Path(__file__).read_bytes());runner_snapshot.chmod(0o400)
jar=root/'application.jar';before=source_jar.stat();shutil.copyfile(source_jar,jar);after=source_jar.stat()
if (before.st_ino,before.st_size,before.st_mtime_ns)!=(after.st_ino,after.st_size,after.st_mtime_ns):raise RuntimeError('JAR changed during fixture snapshot')
jar.chmod(0o400);harness=root/'harness.mjs';harness.write_bytes((workspace/'scripts/load-connections.mjs').read_bytes());harness.chmod(0o400)
def ini(value):return '"'+str(value).replace('\\','\\\\').replace('"','\\"')+'"'
client_file=root/'mysql-client.cnf';client_file.write_text('[client]\nprotocol=tcp\nhost='+ini(database['host'])+'\nport='+str(database['port'])+'\nuser='+ini(database['user'])+'\npassword='+ini(database['password'])+'\n');client_file.chmod(0o600)
client=[str(mysql),'--defaults-file='+str(client_file),'--batch','--raw','--skip-column-names']
count=args.connections;idle=args.idle_ms;active=args.active_runs;tenants=max(1,(count+49)//50);hold=args.phase_hold_ms
source='agent_test_capacity_'+uuid.uuid4().hex;prefix='capacity-'+uuid.uuid4().hex
children=[];ports=set();logs=[];redis=None;load=None;stop_sampling=threading.Event();sampler=None;database_created=False

def interrupted(signum,frame):
 signal.signal(signal.SIGTERM,signal.SIG_IGN);signal.signal(signal.SIGINT,signal.SIG_IGN);raise SystemExit(128+signum)
signal.signal(signal.SIGTERM,interrupted);signal.signal(signal.SIGINT,interrupted)
def evidence(name,value):
 path=root/(name+'.tmp');path.write_text(json.dumps(value,indent=2));path.chmod(0o600);path.replace(root/name)
def manifest():
 evidence('resources.json',{'database':source,'databaseCreated':database_created,'redisPort':redisport,'redisPid':redis.pid if redis else None,'applicationPids':[p.pid for p in children],'loadPid':load.pid if load else None})
def port():
 while True:
  with socket.socket() as s:s.bind(('127.0.0.1',0));p=s.getsockname()[1]
  if p not in ports:ports.add(p);return p
def sql(query):return subprocess.run(client+['--execute',query],check=True,text=True,capture_output=True,timeout=20).stdout.strip()
def get(url):
 with urllib.request.urlopen(url,timeout=3) as r:return r.read().decode()
def wait(check,timeout=60):
 end=time.monotonic()+timeout
 while time.monotonic()<end:
  if any(child.poll() is not None for child in children):raise RuntimeError('fixture service exited; inspect private application logs')
  try:
   if check():return
  except Exception:pass
  time.sleep(.1)
 raise RuntimeError('fixture readiness deadline')
def stop(p):
 if p is not None and p.poll() is None:
  p.terminate()
  try:p.wait(timeout=20)
  except subprocess.TimeoutExpired:p.kill();p.wait(timeout=5)
def log(name):
 path=root/(name+'.log');f=path.open('wb');path.chmod(0o600);logs.append(f);return f
def redis_start():
 p=subprocess.Popen([str(redisbin),'--bind','127.0.0.1','--port',str(redisport),'--save','','--appendonly','no','--dir',str(root)],stdout=log('redis-'+uuid.uuid4().hex[:6]),stderr=subprocess.STDOUT)
 try:wait(lambda:redis_ping(),10)
 except Exception:stop(p);raise
 return p
def redis_ping():
 p=subprocess.run([str(redisbin.with_name('redis-cli')),'-p',str(redisport),'ping'],capture_output=True,text=True,timeout=2);return p.returncode==0 and p.stdout.strip()=='PONG'
def tcp_open(p):
 with socket.socket() as s:s.settimeout(.3);return s.connect_ex(('127.0.0.1',p))==0
native_env={k:v for k,v in os.environ.items() if not k.startswith(('AGENT_','SPRING_','SERVER_','MANAGEMENT_'))}
native_env['TZ']='UTC'
secret=uuid.uuid4().hex+uuid.uuid4().hex;admin=uuid.uuid4().hex+uuid.uuid4().hex;service=uuid.uuid4().hex+uuid.uuid4().hex
redisport=port();origins=[];metrics=[];roles=[];fault_evidence=[]
def launch(role,index,target=None):
 http,manage=port(),port();env=native_env.copy();env.update({'JAVA_HOME':str(java.parent.parent),'SERVER_PORT':str(http),'SERVER_ADDRESS':'127.0.0.1','MANAGEMENT_SERVER_PORT':str(manage),'MANAGEMENT_SERVER_ADDRESS':'127.0.0.1','SPRING_DATASOURCE_URL':'jdbc:mysql://'+('['+database['host']+']' if ':' in database['host'] else database['host'])+':'+str(database['port'])+'/'+source+'?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true','SPRING_DATASOURCE_USERNAME':database['user'],'SPRING_DATASOURCE_PASSWORD':database['password'],'AGENT_DEPLOYMENT_ROLE':role,'AGENT_MODELS_MODE':'fake','AGENT_MODELS_TTS_ENABLED':'false','AGENT_KAFKA_ENABLED':'false','AGENT_AUTH_ENABLED':'true','AGENT_ORGANIZATION_REQUIRE_MANAGED':'true','AGENT_AUTH_ISSUER':'current-capacity-fixture','AGENT_AUTH_AUDIENCE':'current-capacity-test','AGENT_AUTH_JWT_SECRET':secret,'AGENT_ADMIN_KEY':admin,'AGENT_GRPC_SERVICE_KEY':service,'AGENT_GRPC_TLS_ENABLED':'false','AGENT_REDIS_ENABLED':'true','AGENT_REDIS_PORT':str(redisport),'AGENT_REDIS_PREFIX':prefix,'AGENT_TRANSPORT_MAX_CONNECTIONS':'11000','AGENT_DB_POOL_MAX_SIZE':'14' if role=='runtime' else '8','AGENT_DB_POOL_MIN_IDLE':'2','AGENT_RUNTIME_MAINTENANCE_CONCURRENCY':'2','AGENT_TRACING_EXPORT_ENABLED':'false','AGENT_ADMIN_COOKIE_SECURE':'false','AGENT_ADMIN_CONSOLE_ENABLED':'true' if role=='gateway' and index==0 else 'false','AGENT_ADMIN_PUBLIC_ORIGIN':'http://127.0.0.1:'+str(http),'AGENT_WORKER_ID':role+'-'+str(index)})
 if target:env['AGENT_GRPC_TARGET']='127.0.0.1:'+str(target)
 grpc=port() if role=='runtime' else 0;args=[str(java)]+(['-XX:-MaxFDLimit'] if sys.platform=='darwin' else [])+['-Xms256m','-Xmx1536m' if role=='runtime' else '-Xmx512m','-jar',str(jar),'--agent.grpc.port='+str(grpc),'--agent.output.blob-dir='+str(root/'audio')]
 p=subprocess.Popen(args,env=env,stdout=log(role+'-'+str(index)),stderr=subprocess.STDOUT);children.append(p);metrics.append('http://127.0.0.1:'+str(manage)+'/actuator/prometheus');roles.append({'role':role,'index':index,'pid':p.pid,'origin':'http://127.0.0.1:'+str(http),'management':manage});manifest()
 if role=='gateway':origins.append('http://127.0.0.1:'+str(http))
 return grpc,manage

def sample():
 with (root/'samples.jsonl').open('w') as f:
  os.chmod(root/'samples.jsonl',0o600)
  while not stop_sampling.is_set():
   row={'at':time.time(),'metrics':[]}
   pids=[str(p.pid) for p in children]+([str(load.pid)] if load else [])
   row['rssKiB']=subprocess.check_output(['ps','-o','pid=,rss=','-p',','.join(pids)],text=True).strip()
   try:
    row['mysql']={k:int(v) for k,v in (line.split('\t') for line in sql("SHOW GLOBAL STATUS WHERE Variable_name IN ('Com_select','Com_insert','Com_update','Com_delete','Threads_connected')").splitlines())}
    for url in metrics:
     lines=get(url).splitlines();row['metrics'].append([s for s in lines if s.startswith(('agent_runtime_connections ','agent_runtime_connection_slots_inuse ','agent_runtime_maintenance_active ','agent_runtime_heartbeat_maintenance_active ','agent_runtime_release_','agent_database_http_','agent_database_unavailable_responses_total','hikaricp_','agent_output_cache_open','agent_output_fallback_inflight ','agent_output_fallback_requests_total','agent_output_projection_budget_total','jvm_memory_used_bytes{','jvm_threads_live_threads ','process_cpu_usage '))])
   except Exception as ex:row['sampleError']=type(ex).__name__
   f.write(json.dumps(row)+'\n');f.flush();stop_sampling.wait(2)
try:
 manifest();sql('CREATE DATABASE `'+source+'`');database_created=True;manifest();redis=redis_start();manifest()
 r0,m0=launch('runtime',0);r1,m1=launch('runtime',1)
 wait(lambda:json.loads(get('http://127.0.0.1:'+str(m0)+'/actuator/health/readiness'))['status']=='UP')
 wait(lambda:json.loads(get('http://127.0.0.1:'+str(m1)+'/actuator/health/readiness'))['status']=='UP')
 launch('gateway',0,r0);launch('gateway',1,r1);launch('worker',0);launch('worker',1)
 for role in roles:wait(lambda role=role:json.loads(get('http://127.0.0.1:'+str(role['management'])+'/actuator/health/readiness'))['status']=='UP')
 print(json.dumps({'stage':'services-ready','connections':count,'roles':6,'evidenceDirectory':str(root)}),flush=True)
 control=root/'control';control.mkdir(mode=0o700);env=native_env.copy();env.update({'AGENT_LOAD_ACTIVITY_ROUNDS':str(args.activity_rounds),'AGENT_LOAD_ACTIVITY_DISTRIBUTION':args.activity_distribution,'AGENT_LOAD_ORIGINS':json.dumps(origins),'AGENT_LOAD_METRICS_URLS':json.dumps(metrics),'AGENT_LOAD_ADMIN_KEY':admin,'AGENT_LOAD_JWT_SECRET':secret,'AGENT_LOAD_ISSUER':'current-capacity-fixture','AGENT_LOAD_AUDIENCE':'current-capacity-test','AGENT_LOAD_CONNECTIONS':str(count),'AGENT_LOAD_TENANTS':str(tenants),'AGENT_LOAD_IDLE_MS':str(idle),'AGENT_LOAD_ACTIVE_RUNS':str(active),'AGENT_LOAD_ACTIVITY_HOLD_MS':str(hold),'AGENT_LOAD_RECONNECT':str(min(100,count)),'AGENT_LOAD_REPORT':str(root/'load-result.json'),'AGENT_LOAD_ACTIVITY_PHASES':'healthy,redis-down,recovered','AGENT_LOAD_CONTROL_DIR':str(control),'AGENT_LOAD_DEADLINE_MS':'60000','AGENT_LOAD_CONTROL_TIMEOUT_MS':'60000'})
 loadlog=log('load');load=subprocess.Popen(['node',str(harness)],env=env,stdout=loadlog,stderr=subprocess.STDOUT);manifest()
 sampler=threading.Thread(target=sample,daemon=True);sampler.start();deadline=time.monotonic()+args.timeout_seconds
 for index,phase in enumerate(['healthy','redis-down','recovered']):
  ready=control/('ready-'+str(index)+'.json')
  while not ready.exists():
   if load.poll() is not None:raise RuntimeError('load stopped before phase '+phase)
   if any(child.poll() is not None for child in children):raise RuntimeError('fixture service exited during phase control')
   if time.monotonic()>deadline:raise RuntimeError('load deadline')
   time.sleep(.1)
  message=json.loads(ready.read_text());assert message['phase']==phase
  if phase=='redis-down':stop(redis);assert not tcp_open(redisport)
  elif phase=='recovered':redis=redis_start();manifest()
  available=redis_ping() if phase!='redis-down' else False;assert available==(phase!='redis-down')
  fault_evidence.append({'phase':phase,'at':time.time(),'redisAvailable':available,'ownedRedisPid':redis.pid})
  temporary=control/('release-'+str(index)+'.tmp');temporary.write_text(json.dumps(message));temporary.chmod(0o600);temporary.rename(control/('release-'+str(index)+'.json'))
  print(json.dumps({'stage':'released','phase':phase,'redisAvailable':available}),flush=True)
 while load.poll() is None:
  if any(child.poll() is not None for child in children):raise RuntimeError('fixture service exited during load')
  if time.monotonic()>deadline:raise RuntimeError('load deadline')
  time.sleep(.2)
 if load.returncode:raise RuntimeError('load invariants failed')
 def connection_slots():
  values=[]
  for url in metrics[:2]:
   lines=[line for line in get(url).splitlines() if line.startswith('agent_runtime_connection_slots_inuse ')]
   if len(lines)!=1:raise RuntimeError('Runtime connection slot gauge is required')
   values.append(float(lines[0].split()[-1]))
  return values
 slotsAtEnd=connection_slots();slotDrainAt=time.monotonic();wait(lambda:sum(connection_slots())==0,60);slotDrainMs=round((time.monotonic()-slotDrainAt)*1000)
 remainingAtEnd=int(sql('SELECT COUNT(*) FROM `'+source+'`.agent_output_active'));drainAt=time.monotonic();wait(lambda:int(sql('SELECT COUNT(*) FROM `'+source+'`.agent_output_active'))==0,60);drainMs=round((time.monotonic()-drainAt)*1000)
 leasesAtEnd=int(sql('SELECT COUNT(*) FROM `'+source+'`.agent_session WHERE connection_lease_until<>0'));releaseAt=time.monotonic()
 wait(lambda:int(sql('SELECT COUNT(*) FROM `'+source+'`.agent_session WHERE connection_lease_until<>0'))==0,60)
 releaseDrainMs=round((time.monotonic()-releaseAt)*1000)
 releaseMetrics=[[line for line in get(url).splitlines() if line.startswith('agent_runtime_release_') or line.startswith('agent_operations_total{') and 'operation="runtime.connection_release"' in line] for url in metrics]
 result=json.loads((root/'load-result.json').read_text());assert result['completed']==active*3*args.activity_rounds and result['unexpectedClose']==0 and result['protocolErrors']==0
 resultmeta={'status':'passed','runnerSha256':hashlib.sha256(runner_snapshot.read_bytes()).hexdigest(),'artifactSha256':hashlib.sha256(jar.read_bytes()).hexdigest(),'harnessSha256':hashlib.sha256(harness.read_bytes()).hexdigest(),'connections':count,'tenants':tenants,'idleMs':idle,'phaseHoldMs':hold,'activityRounds':args.activity_rounds,'pendingAtLoadEnd':remainingAtEnd,'queueDrainMs':drainMs,'runtimePoolMax':14,'otherPoolMax':8,'runtimeHeapMiB':1536,'otherHeapMiB':512,'runtimeMaintenanceConcurrency':2,'roles':[{k:v for k,v in r.items() if k not in ('pid','management','origin')} for r in roles],'faultEvidence':fault_evidence,'report':str(root/'load-result.json'),'boundary':'single-host loopback fake models; no production capacity claim'}
 if args.activity_distribution=='hot-cold':
  # Every selected session submits once per batch; phases contain activity_rounds batches. Database timestamps prove actual
  # quiet completion while accepted hot work was still waiting, independent of WS lag.
  rows=sql('SELECT hot,phase,created_at,started_at,finished_at,status FROM (SELECT (s.tenant_id=(SELECT MIN(tenant_id) FROM `'+source+'`.agent_session)) hot,ROW_NUMBER() OVER(PARTITION BY r.session_id ORDER BY r.created_at,r.run_id) phase,r.created_at,r.started_at,r.finished_at,r.status FROM `'+source+'`.agent_run r JOIN `'+source+'`.agent_session s ON s.session_id=r.session_id) timeline')
  timeline=[line.split('\t') for line in rows.splitlines()];fairness=[]
  for phase in range(1,3*args.activity_rounds+1):
   hot=[list(map(int,row[2:5])) for row in timeline if row[0]=='1' and int(row[1])==phase]
   quiet=[list(map(int,row[2:5])) for row in timeline if row[0]=='0' and int(row[1])==phase]
   assert len(hot)==16 and len(quiet)==active-16 and all(row[5]=='COMPLETED' for row in timeline)
   events=sorted([(start,1) for _,start,end in hot]+[(end,-1) for _,start,end in hot]);running=peak=0
   for _,delta in events:running+=delta;peak=max(peak,running)
   quietWithHotQueued=sum(any(created<=end<start for created,start,_ in hot) for _,_,end in quiet)
   assert peak<=2 and quietWithHotQueued>0,'hot-cold database fairness invariant failed'
   fairness.append({'phase':(phase-1)//args.activity_rounds+1,'round':(phase-1)%args.activity_rounds+1,'hotRuns':len(hot),'quietRuns':len(quiet),'hotPeakRunning':peak,'quietCompletedWithAcceptedHotQueued':quietWithHotQueued})
  resultmeta['databaseFairness']=fairness
 resultmeta['activityDistribution']=args.activity_distribution
 resultmeta.update(connectionLeasesAtLoadEnd=leasesAtEnd,connectionReleaseDrainMs=releaseDrainMs,connectionReleaseMetrics=releaseMetrics)
 resultmeta.update(connectionSlotsAtLoadEnd=slotsAtEnd,connectionSlotDrainMs=slotDrainMs,connectionSlotsAtEnd=connection_slots())
 (root/'result.json').write_text(json.dumps(resultmeta,indent=2));(root/'result.json').chmod(0o600);print(json.dumps(resultmeta),flush=True)
finally:
 stop(load);stop_sampling.set()
 if sampler:sampler.join(timeout=45)
 for p in reversed(children):stop(p)
 stop(redis)
 for f in logs:f.close()
 try:
  if database_created:sql('DROP DATABASE IF EXISTS `'+source+'`');database_created=False
 finally:
  client_file.unlink(missing_ok=True)
  evidence('cleanup.json',{'processesExited':all(p.poll() is not None for p in children) and (load is None or load.poll() is not None) and (redis is None or redis.poll() is not None),'databaseDropped':not database_created,'credentialsRemoved':not client_file.exists()})
