import {useEffect,useRef,useState,useSyncExternalStore,type MouseEvent,type ReactNode} from 'react';
import {Activity,ClipboardList,Mail,MessageSquare,ShieldCheck,Waves,PanelLeft} from 'lucide-react';
import {SideSheet} from '@douyinfe/semi-ui';
import {UiButton} from './ui';
import {workspaceModules,workspaceModule,type WorkspaceModule} from './workspace-modules';
import './workspace-shell.css';
function subscribeNavigation(change:()=>void){window.addEventListener('popstate',change);window.addEventListener('hashchange',change);return()=>{window.removeEventListener('popstate',change);window.removeEventListener('hashchange',change);};}
const icons: Record<string,typeof Activity> = {conversation:MessageSquare,tasks:ClipboardList,reviews:Activity,mail:Mail,admin:ShieldCheck};
export function WorkspaceBrand(){return <a className="workspace-brand" href="/" aria-label="Stream Agent 工作空间"><Waves size={24}/><span>Stream Agent<small>工作空间</small></span></a>;}
export function WorkspaceNavigation({active,adminAuthenticated=false,onNavigate,modules=workspaceModules}:{active?:string;adminAuthenticated?:boolean;onNavigate?:(id:string)=>void;modules?:readonly WorkspaceModule[]}) {
  const current=useSyncExternalStore(subscribeNavigation,()=>workspaceModule(new URL(location.href)),()=>"conversation");
  function navigate(event:MouseEvent<HTMLAnchorElement>,id:string){
    if(onNavigate && ['conversation','tasks'].includes(id) && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey && event.button===0){event.preventDefault();onNavigate(id);}
  }
  return <nav className="workspace-primary-nav" aria-label="工作空间功能">
    {(['personal','business','platform'] as const).map(group=><div className="workspace-nav-group" key={group}>
      <span className="workspace-nav-caption">{{personal:'个人空间',business:'业务',platform:'管理'}[group]}</span>
      {modules.filter(item=>item.group===group).map(item=>{const Icon=icons[item.id]||Activity;return <a key={item.id} href={item.href} data-module={item.id} title={item.description} aria-label={item.label} aria-current={(active||current)===item.id?'page':undefined} onClick={event=>navigate(event,item.id)}><Icon size={17}/><span>{item.label}</span>{item.identity!=='account'&&<small>{item.identity==='business'?'业务':'ADMIN'}</small>}</a>;})}
      {group==='platform'&&!adminAuthenticated&&<span className="workspace-nav-access">管理功能需独立验证身份</span>}
    </div>)}
  </nav>;
}
/** Public shell reads identity status only. It never acquires a chat writer or copies CSRF between identities. */
export function WorkspaceShell({children,title,active}:{children:ReactNode;title:string;active:string}){
  const [open,setOpen]=useState(false),[account,setAccount]=useState('正在验证账号…'),[admin,setAdmin]=useState(false);
  const trigger=useRef<HTMLDivElement>(null);
  useEffect(()=>{const abort=new AbortController();
    void fetch('/api/login/session',{credentials:'same-origin',cache:'no-store',signal:abort.signal}).then(r=>r.ok?r.json():null).then(v=>{if(!abort.signal.aborted)setAccount(v?(v.authenticated?(v.displayName||'当前账号'):'账号未登录'):'身份状态暂不可用');}).catch(()=>{if(!abort.signal.aborted)setAccount('身份状态暂不可用');});
    void fetch('/api/admin/console/session/status',{credentials:'same-origin',cache:'no-store',signal:abort.signal}).then(r=>r.ok?r.json():null).then(v=>{if(!abort.signal.aborted)setAdmin(v?.authenticated===true);}).catch(()=>{});
    return()=>abort.abort();
  },[]);
  const navigation=<><WorkspaceBrand/><WorkspaceNavigation active={active} adminAuthenticated={admin}/><div className="workspace-identity"><span className="workspace-avatar">{account.slice(0,1)}</span><div><strong>{account}</strong><small>{admin?'管理会话已验证':'个人账号 · 独立管理身份'}</small></div></div></>;
  return <div className="workspace-shell"><a href="#workspace-content" className="workspace-skip">跳到内容</a><aside className="workspace-shell-sidebar" aria-label="工作空间导航">{navigation}</aside>
    <SideSheet title="工作空间" aria-label="工作空间菜单" placement="left" width="min(300px,90vw)" visible={open} onCancel={()=>setOpen(false)} closeOnEsc afterVisibleChange={visible=>{if(!visible)trigger.current?.querySelector('button')?.focus();}}>{navigation}</SideSheet>
    <div className="workspace-shell-main"><header className="workspace-shell-header"><div ref={trigger}><UiButton className="workspace-menu-toggle" aria-label="打开导航" aria-expanded={open} onClick={()=>setOpen(true)}><PanelLeft size={18}/></UiButton></div><span>工作空间 <span className="workspace-breadcrumb">/</span> <strong>{title}</strong></span><small>{active==='admin'?'管理身份':'账号设置'}</small></header><div id="workspace-content" className="workspace-shell-content" tabIndex={-1}>{children}</div></div>
  </div>;
}
