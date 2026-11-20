import { fileURLToPath, URL } from 'node:url';
import { defineConfig } from 'vite';
import {readFileSync} from 'node:fs';
import react from '@vitejs/plugin-react';
const backend=process.env.AGENT_WEB_BACKEND||'http://127.0.0.1:8080';
export default defineConfig({
 root:fileURLToPath(new URL('.',import.meta.url)),plugins:[react(),{name:'frontend-browser-compatibility-entries',generateBundle(_options,bundle){
  for(const item of Object.values(bundle)){if(item.type!=='chunk'||!item.isEntry||!item.facadeModuleId)continue;const match=item.facadeModuleId.match(/\/src\/browser\/([a-z-]+\.js)$/);if(match)this.emitFile({type:'asset',fileName:match[1],source:`export * from './${item.fileName}';\n`});}
  this.emitFile({type:'asset',fileName:'chat-controller.d.ts',source:readFileSync(fileURLToPath(new URL('src/browser/chat-controller.d.ts',import.meta.url)),'utf8')});
 }}],cacheDir:'.vite-cache',
 resolve:{alias:{'/chat-controller.js':fileURLToPath(new URL('src/browser/chat-controller.js',import.meta.url))}},
 build:{outDir:'dist',emptyOutDir:true,manifest:true,sourcemap:true,rollupOptions:{input:{main:fileURLToPath(new URL('index.html',import.meta.url)),invite:fileURLToPath(new URL('invite.html',import.meta.url)),...Object.fromEntries(['chat-controller','durable-client','channel-transport','client-ownership','account-storage'].map(name=>[name,fileURLToPath(new URL('src/browser/'+name+'.js',import.meta.url))]))}}},
 server:{host:'127.0.0.1',proxy:Object.fromEntries(['/api','/ws','/business-apps'].map(path=>[path,{target:backend,ws:path==='/ws'}]))},
});
