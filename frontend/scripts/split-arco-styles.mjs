// Partition unmodified official selectors into auth and lazy workspace CSS.
// Values and selector ordering within each partition are never redesigned.
import fs from 'node:fs';import path from 'node:path';import postcss from 'postcss';import {createHash} from 'node:crypto';
const root=path.resolve(import.meta.dirname,'..'),out=path.join(root,'src/generated');fs.mkdirSync(out,{recursive:true});
const auth=[],workspace=[],provenance=[];
const allowed=new Set(['btn','input','textarea','form','alert','card','spin','typography','icon','link','checkbox','radio']);
for(const file of ['@arco-design/web-react/dist/css/arco.css','@arco-themes/react-arco-pro/css/arco.css']){
 const source=fs.readFileSync(path.join(root,'node_modules',file),'utf8');provenance.push({file,sha256:createHash('sha256').update(source).digest('hex')});
 const ast=postcss.parse(source);
 for(const node of ast.nodes){const text=node.toString();const classes=[...text.matchAll(/\.arco-([a-z]+)/g)].map(m=>m[1]);(classes.every(c=>allowed.has(c))?auth:workspace).push(text);}
}
fs.writeFileSync(path.join(out,'arco-auth.css'),'/* Generated from unmodified official Arco and Pro CSS. See arco-style-provenance.json. */\n'+auth.join('\n'));
fs.writeFileSync(path.join(out,'arco-workspace.css'),'/* Lazy official workspace component selectors. */\n'+workspace.join('\n'));
fs.writeFileSync(path.join(out,'arco-style-provenance.json'),JSON.stringify(provenance,null,2)+'\n');
