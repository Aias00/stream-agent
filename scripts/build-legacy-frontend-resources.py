#!/usr/bin/env python3
"""Rebuild qualified inherited static resources from versioned source profiles.

Source inputs are Git ancestors or committed overlays. No old worktree, released
JAR, minified-resource overlay, browser snapshot or cached product output is read.
Unresolved resources are reported and cannot qualify a full-source baseline.
"""
import argparse,datetime,hashlib,json,os,shutil,subprocess
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def save(p,x):p.write_text(json.dumps(x,indent=2)+'\n')
def build(output,npm='npm'):
 output=output.resolve();assert output.is_relative_to(ROOT/'target') and not output.exists(),'Fresh owned target output required';output.mkdir(parents=True)
 manifest=ROOT/'build/legacy-frontend-sources.json';spec=json.loads(manifest.read_text());commands=[];cache={};outputs={};source_inputs={str(manifest.relative_to(ROOT)):sha(manifest),str(Path(__file__).relative_to(ROOT)):sha(Path(__file__))}
 env=dict(os.environ)
 for n in list(env):
  if n.startswith(('VITE_','AGENT_','MYSQL_','SPRING_','OTEL_')) or n in {'NODE_OPTIONS','NODE_PATH'}:env.pop(n,None)
 def run(argv,cwd,name):
  log=output/(name+'.log');start=datetime.datetime.now(datetime.timezone.utc).isoformat()
  with log.open('wb') as f:r=subprocess.run(list(map(str,argv)),cwd=cwd,env=env,stdout=f,stderr=subprocess.STDOUT)
  commands.append({'argv':list(map(str,argv)),'cwd':str(cwd),'started_at':start,'finished_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'exit_code':r.returncode,'log':str(log),'log_sha256':sha(log)});save(output/'commands.json',commands)
  assert r.returncode==0,'Legacy source build failed: '+str(log)
 for name,recipe in spec['recipes'].items():
  work=output/name;work.mkdir()
  for rel,pin in recipe['inputs'].items():
   p=Path(rel);assert not p.is_absolute() and '..' not in p.parts,'Unsafe source path'
   dst=work/p;dst.parent.mkdir(parents=True,exist_ok=True)
   if 'git_base_path' in pin:
    body=subprocess.check_output(['git','-C',str(ROOT),'show',spec['git_base_commit']+':'+pin['git_base_path']]);assert hashlib.sha256(body).hexdigest()==pin['sha256'];dst.write_bytes(body)
   else:
    src=ROOT/pin['overlay'];assert src.is_file() and not src.is_symlink() and sha(src)==pin['sha256'];shutil.copyfile(src,dst);source_inputs[pin['overlay']]=sha(src)
   assert sha(dst)==pin['sha256']
  lock=recipe['root_lock_sha256'];assert sha(work/'package-lock.json')==lock
  if lock not in cache:
   packages=output/('node-cache-'+lock[:12]);packages.mkdir();shutil.copyfile(work/'package.json',packages/'package.json');shutil.copyfile(work/'package-lock.json',packages/'package-lock.json')
   run([npm,'ci','--offline','--ignore-scripts','--include=dev','--logs-dir',env.get('npm_config_logs_dir',output/'npm-logs')],packages,'npm-ci-'+lock[:12]);cache[lock]=packages/'node_modules'
  (work/'node_modules').symlink_to(cache[lock],target_is_directory=True)
  run([npm,'run','build:web'],work,name+'-build')
  for entry,pin in recipe['qualified_outputs'].items():
   src=work/'target/frontend-dist'/pin['generated'];assert src.is_file() and sha(src)==pin['sha256'],'Regenerated legacy resource differs: '+entry
   relative=entry.removeprefix('BOOT-INF/classes/');dst=output/'resources'/relative;dst.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(src,dst)
   outputs[entry]={'path':str(dst),'sha256':sha(dst),'recipe':name,'generated_name':pin['generated'],'packaging_rename':Path(entry).name!=Path(pin['generated']).name}
 for p,h in source_inputs.items():assert sha(ROOT/p)==h,'Legacy source input changed during build'
 save(output/'receipt.json',{'format':1,'source_manifest_sha256':sha(manifest),'source_inputs':source_inputs,'commands':commands,'outputs':outputs,'unresolved_resources':spec['unresolved_resources'],'full_source_qualified':not spec['unresolved_resources'],'node_version':subprocess.check_output(['node','--version'],env=env,text=True).strip(),'node_executable_sha256':sha(Path(shutil.which('node',path=env['PATH'])).resolve()),'no_sibling_or_released_artifact_input':True})
 print(json.dumps({'rebuilt_resources':len(outputs),'unresolved_resources':len(spec['unresolved_resources']),'receipt':str(output/'receipt.json')}),flush=True)
 return output/'resources'
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--output',type=Path,required=True);p.add_argument('--npm',default='npm');a=p.parse_args();build(a.output,a.npm)
