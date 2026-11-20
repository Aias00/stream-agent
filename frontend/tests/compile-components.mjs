import {mkdtemp,readFile,writeFile,mkdir} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {transformWithOxc} from 'vite';
export async function compileComponents(entry){
 await mkdir(resolve('target'),{recursive:true});const directory=await mkdtemp(resolve('target/arco-ssr-')),seen=new Set();
 async function compile(name){if(seen.has(name))return;seen.add(name);let source,ext;for(const candidate of ['tsx','ts'])try{source=await readFile(resolve('src',name+'.'+candidate),'utf8');ext=candidate;break;}catch{}if(!source)throw Error('Missing component '+name);
 const {code}=await transformWithOxc(source,name+'.'+ext);
 const dependencies=[];let result=code.replace(/(["'])\.\/contracts\/([\w-]+)\.json\1/g,(_,q,name)=>`"${pathToFileURL(resolve('src/contracts',name+'.json')).href}" with {type:"json"}`).replace(/^import ["']\.\/[^"']+\.css["'];?\s*$/gm,'').replace(/(["'])\.\/([\w-]+)\1/g,(_,q,dep)=>{dependencies.push(dep);return `"./${dep}.mjs"`;});
 for(const dep of dependencies)await compile(dep);await writeFile(join(directory,name+'.mjs'),result);
 }
 await compile(entry);return {directory,module:await import(pathToFileURL(join(directory,entry+'.mjs')).href)};
}
