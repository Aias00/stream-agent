import {lazy,type ComponentType} from 'react';
import {businessAllowed,type BrowserSession} from './browser-session';

/** Navigation metadata and independently loaded views. Visibility is not API authorization. */
export type BusinessModule = {
 id:string; label:string; description:string; href:`/business/${string}`;
 visible:(session:BrowserSession|null)=>boolean; view:ComponentType;
};
export function registerBusinessModule(catalog:readonly BusinessModule[], module:BusinessModule):readonly BusinessModule[]{
 if(!/^[a-z][a-z0-9-]*$/.test(module.id)||catalog.some(item=>item.id===module.id||item.href===module.href)||!/^\/business\/[a-z][a-z0-9-]*$/.test(module.href)) throw Error('Business module id and route must be unique and valid');
 return [...catalog,module];
}
export const businessCatalog:readonly BusinessModule[]=[{
 id:'reviews',label:'PR 与 Issue 审阅',description:'仓库事项、人工待办与交付回执',href:'/business/reviews',visible:businessAllowed,view:lazy(()=>import('./ReviewBusiness')),
}];
