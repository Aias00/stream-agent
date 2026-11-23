#!/usr/bin/env python3
"""Build full deployed-role source assemblies offline. Never reads a deployed JAR.

No product .class file enters the build from caches or sibling worktrees. Audited active
role differences are explicit source inputs; no-parameters/Java25 special compilations
reproduce reflection and verifier metadata from the original compilation boundaries.
"""
import argparse,datetime,hashlib,json,os,shutil,subprocess,sys,zipfile
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def save(p,value):p.write_text(json.dumps(value,indent=2)+'\n')
def validate_canonical_sources(sources):
 """Reject retired engine/policy overlays and missing current transitive sources."""
 for rel in ['worker/engine/PiProcessEngine.java','worker/engine/PiAcpProtocol.java','infrastructure/persistence/PiObservationQueries.java','infrastructure/transport/LoginOriginPolicy.java']:
  rel='org/streamagent/'+rel
  assert (sources/rel).is_file() and sha(sources/rel)==sha(ROOT/'src/main/java'/rel), 'Required canonical assembly input changed: '+rel
def build(role,out,cache,jdk21,jdk25,mvn,npm):
 spec=json.loads((ROOT/'build/deployed-roles.json').read_text())['roles'][role]
 assert not out.exists(),f'Use a fresh output directory: {out}'
 out.mkdir(parents=True);sources=out/'sources';sources.mkdir();commands=[];inputs={}
 def copy_tree(folder,dest):
  for p in sorted(folder.rglob('*')):
   assert not p.is_symlink(),f'Symlink build input refused: {p}'
   if p.is_file():
    rel=p.relative_to(folder);d=dest/rel;d.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,d);inputs[str(p.relative_to(ROOT))]=sha(p)
 copy_tree(ROOT/'src/main/java',sources)
 for rel in spec['excluded_sources']:(sources/rel).unlink()
 if 'common_source_overrides' in spec:copy_tree(ROOT/spec['common_source_overrides'],sources)
 if 'source_overrides' in spec:copy_tree(ROOT/spec['source_overrides'],sources)
 validate_canonical_sources(sources)
 for folder in ['src/main/proto','src/main/resources']:
  for p in (ROOT/folder).rglob('*'):
   if p.is_file():inputs[str(p.relative_to(ROOT))]=sha(p)
 for p in [ROOT/'pom.xml',ROOT/'build/deployed-roles.json',ROOT/'build/deployed-dependencies.lock.json',ROOT/'build/legacy-frontend-sources.json',ROOT/'scripts/build-legacy-frontend-resources.py',Path(__file__)]:inputs[str(p.relative_to(ROOT))]=sha(p)
 env={**os.environ,'JAVA_HOME':str(jdk21/'libexec/openjdk.jdk/Contents/Home'),'PATH':str(jdk21/'bin')+os.pathsep+os.environ['PATH']}
 for n in ['MYSQL_TEST_URL','MYSQL_TEST_USER','MYSQL_TEST_PASSWORD']:env.pop(n,None)
 def run(argv,name):
  begin=datetime.datetime.now(datetime.timezone.utc).isoformat();log=out/(name+'.log')
  with log.open('wb') as f:r=subprocess.run(list(map(str,argv)),cwd=ROOT,env=env,stdout=f,stderr=subprocess.STDOUT)
  commands.append({'argv':list(map(str,argv)),'cwd':str(ROOT),'started_at':begin,'finished_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'exit_code':r.returncode,'log':str(log),'log_sha256':sha(log)})
  save(out/'commands.json',commands)
  if r.returncode:raise RuntimeError(f'{name} failed: {log}')
 legacy=out/'legacy-frontend'
 run([sys.executable,ROOT/'scripts/build-legacy-frontend-resources.py','--output',legacy,'--npm',npm],'rebuild-qualified-legacy-frontend')
 legacy_receipt=json.loads((legacy/'receipt.json').read_text());inputs.update(legacy_receipt['source_inputs'])
 props=['-o','-B','-ntp','-Dmaven.repo.local='+str(cache),'-Dfrontend.skip=true','-Dbaseline.sourceDirectory='+str(sources),'-Dbaseline.buildDirectory='+str(out/'build')]
 run([mvn,*props,'compile','dependency:build-classpath','-Dmdep.includeScope=runtime','-Dmdep.outputFile='+str(out/'runtime-classpath.txt')],'full-compile')
 classes=out/'build/classes';cp=str(classes)+os.pathsep+(out/'runtime-classpath.txt').read_text().strip()
 for rel in spec['no_parameters']:
  run([jdk21/'bin/javac','--release','21','-g','-implicit:none','-sourcepath','','-cp',cp,'-d',classes,sources/rel],'no-parameters-'+Path(rel).stem)
 for rel,flags in spec['compiler_overrides'].items():
  jdk=jdk25 if flags['java_feature']==25 else jdk21
  run([jdk/'bin/javac','--release',str(flags['release']),*(['-g'] if flags.get('debug')!='default' else []),'-implicit:none','-sourcepath','','-cp',cp,'-d',classes,*(['-parameters'] if flags['parameters'] else []),sources/rel],'compiler-boundary-'+Path(rel).stem)
 # Maven's default standalone build embeds the current frontend. The deployed
 # role embeds its immutable historical resource set. Replace ONLY this fresh
 # build's static output; source/current frontend and live static paths stay intact.
 static=classes/'static'
 if static.exists():shutil.rmtree(static)
 copy_tree(ROOT/'src/main/resources/static',static)
 for folder in spec['resource_overrides']:copy_tree(ROOT/folder,classes)
 for entry,pin in legacy_receipt['outputs'].items():
  src=Path(pin['path']);assert sha(src)==pin['sha256'];dst=classes/entry.removeprefix('BOOT-INF/classes/');dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
 run([mvn,*props,'jar:jar','spring-boot:repackage'],'package')
 for p,h in inputs.items():assert sha(ROOT/p)==h,f'Build input drift: {p}'
 jars={str(p):sha(p) for p in sorted((out/'build').glob('*.jar'))}
 deps={p:sha(p) for p in (out/'runtime-classpath.txt').read_text().strip().split(os.pathsep)}
 lock=json.loads((ROOT/'build/deployed-dependencies.lock.json').read_text())
 assert {str(Path(p).relative_to(cache)):h for p,h in deps.items()}==lock['resolved_assembly_compile_and_test_support_classpath'], 'Resolved classpath differs from pinned dependency lock'
 for artifact in jars:
  with zipfile.ZipFile(artifact) as z:
   packaged={n.removeprefix('BOOT-INF/lib/'):hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if n.startswith('BOOT-INF/lib/') and not n.endswith('/')}
   assert packaged==lock['packaged_runtime_libraries'], 'Packaged runtime libraries differ from dependency lock'
 save(out/'build-receipt.json',{'format':1,'role':role,'inputs':inputs,'commands':commands,'artifacts':jars,'dependency_jars':deps,'compiler_hashes':{'java21':sha(jdk21/'bin/javac'),'java25':sha(jdk25/'bin/javac')},'full_source_compile':True,'uses_deployed_product_bytecode':False,'uses_sibling_target_classes':False,'source_directory':str(sources),'classes_directory':str(classes),'legacy_frontend_receipt':str(legacy/'receipt.json'),'legacy_frontend_receipt_sha256':sha(legacy/'receipt.json'),'legacy_reconstructed_resources':len(legacy_receipt['outputs']),'unresolved_legacy_source_resources':legacy_receipt['unresolved_resources'],'complete':True})
 print(json.dumps({'role':role,'artifacts':jars,'output':str(out)}),flush=True)
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--role',choices=['java','runtime'],required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--maven-cache',type=Path,required=True);p.add_argument('--jdk21',type=Path,required=True);p.add_argument('--jdk25',type=Path,required=True);p.add_argument('--mvn',default='mvn');p.add_argument('--npm',default='npm');a=p.parse_args();out=a.output.resolve()
 assert out.is_relative_to(ROOT/'target'), 'Outputs must be isolated in this worktree target/'
 build(a.role,out,a.maven_cache,a.jdk21,a.jdk25,a.mvn,a.npm)
