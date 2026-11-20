import {createServer} from 'node:http';
import {readFile,stat} from 'node:fs/promises';
import {resolve,extname,sep} from 'node:path';
import {previewResponse} from '../test-fixtures/read-only-api.mjs';
/** Serves compiled assets only. API requests never leave loopback and unknown reads fail. */
export async function startBuiltFixture({production=false,root:customRoot}={}){
 const root=resolve(customRoot||(production?'dist':'dist-fixture'));
 const server=createServer(async(req,res)=>{try{
 const url=new URL(req.url,'http://fixture'),p=decodeURIComponent(url.pathname);
 if(p.startsWith('/api/')||p.startsWith('/business-apps/')){const data=req.method==='GET'?previewResponse(p):null;res.writeHead(data?200:req.method==='GET'?501:409,{'Content-Type':'application/json','Cache-Control':'no-store'});return res.end(JSON.stringify(data||{error:'unlisted_fixture_request'}));}
 let name=p==='/'||!extname(p)?production?'index.html':'fixture-main.html':p.slice(1);
 if(p.startsWith('/__account-surfaces'))name='fixture-surfaces.html';
 if(p==='/__recovery-test')name='fixture-recovery.html';
 const file=resolve(root,name);if(!file.startsWith(root+sep)){res.writeHead(403);return res.end();}
 const body=await readFile(file);const types={'.js':'text/javascript','.css':'text/css','.html':'text/html','.json':'application/json','.svg':'image/svg+xml','.map':'application/json'};
 res.writeHead(200,{'Content-Type':types[extname(file)]||'application/octet-stream','Cache-Control':'no-store','X-Offline-Fixture':'true',...(name==='invite.html'?{'Referrer-Policy':'no-referrer','X-Frame-Options':'DENY','Content-Security-Policy':"default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"}:{})});res.end(body);
 }catch(e){res.writeHead(404);res.end('Fixture asset missing');}});
 await new Promise(r=>server.listen(0,'127.0.0.1',r));return {server:{close:()=>new Promise((r,j)=>server.close(e=>e?j(e):r()))},origin:`http://127.0.0.1:${server.address().port}`};
}
