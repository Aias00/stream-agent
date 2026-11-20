import {logoutUnified} from './unified-session';
import {WorkspaceBrand} from './WorkspaceBrand';
import './generated/arco-workspace.css';
/* Layout follows the pinned Nacos Arco console / Arco Design Pro. See frontend/THIRD_PARTY_NOTICES.md. */
import {useState,useRef,useSyncExternalStore,type ReactNode} from 'react';
import {Alert,Avatar,Breadcrumb,Button,Drawer,Layout,Menu,Space,Tooltip,Typography} from '@arco-design/web-react';
import {IconApps,IconList,IconEmail,IconMessage,IconSafe,IconThunderbolt,IconMenuFold,IconMenuUnfold,IconMoon,IconSun,IconUser} from '@arco-design/web-react/icon';
import {workspaceModules,workspaceModule,adminSection,type WorkspaceModule} from './workspace-modules';
import {businessAllowed,platformAllowed,useBrowserSession} from './browser-session';
import {useAppearance} from './AppProviders';
import './workspace-shell.css';
function subscribeNarrow(change:()=>void){const m=window.matchMedia('(max-width:760px)');m.addEventListener('change',change);return()=>m.removeEventListener('change',change);}
function subscribeNavigation(change:()=>void){window.addEventListener('popstate',change);window.addEventListener('hashchange',change);return()=>{window.removeEventListener('popstate',change);window.removeEventListener('hashchange',change);};}
const icons:Record<string,ReactNode>={conversation:<IconMessage/>,tasks:<IconList/>,'business-center':<IconThunderbolt/>,mail:<IconEmail/>,admin:<IconSafe/>};
export {WorkspaceBrand} from './WorkspaceBrand';
export function WorkspaceNavigation({active,onNavigate,modules=workspaceModules}:{active?:string;adminAuthenticated?:boolean;onNavigate?:(id:string)=>void;modules?:readonly WorkspaceModule[]}){
 const current=useSyncExternalStore(subscribeNavigation,()=>workspaceModule(new URL(location.href)),()=> 'conversation');
 const {session}=useBrowserSession();
 const selected=(active==='admin'||current==='admin')?`admin-${adminSection(new URL(location.href))}`:active||current;
 return <nav aria-label="工作空间功能" className="workspace-primary-nav"><Menu selectedKeys={[selected]} onClickMenuItem={key=>{if(onNavigate&&['conversation','tasks'].includes(key))onNavigate(key);}}>{(['personal','business','platform'] as const).map(group=>{
 const items=modules.filter(item=>item.group===group&&(item.identity!=='admin'||platformAllowed(session))&&(item.identity!=='business'||businessAllowed(session)));
 return items.length?<Menu.ItemGroup key={group} title={{personal:'个人空间',business:'业务',platform:'管理'}[group]}>{items.map(item=><Menu.Item key={item.id}><a href={item.href} data-module={item.id} aria-current={selected===item.id?'page':undefined} onClick={e=>{if(onNavigate&&['conversation','tasks'].includes(item.id)&&!e.metaKey&&!e.ctrlKey){e.preventDefault();e.stopPropagation();onNavigate(item.id);}}}>{item.label}</a></Menu.Item>)}</Menu.ItemGroup>:null;
 })}</Menu></nav>;
}
export function WorkspaceShell({children,title,active,sidebarExtra,headerExtra,onNavigate,chat=false,breadcrumbParent}:{children:ReactNode;title:string;active:string;breadcrumbParent?:{label:string;href:string};sidebarExtra?:ReactNode;headerExtra?:ReactNode;onNavigate?:(id:string)=>void;chat?:boolean}){
 const [logoutBusy,setLogoutBusy]=useState(false),[logoutFailure,setLogoutFailure]=useState('');
 async function logout(){setLogoutBusy(true);setLogoutFailure('');try{await logoutUnified();location.assign('/');}catch{setLogoutFailure('退出尚未得到服务器确认，请重试。');}finally{setLogoutBusy(false);}}
 const [open,setOpen]=useState(false),[collapsed,setCollapsed]=useState(false);const menuTrigger=useRef<HTMLButtonElement>(null);
 const narrow=useSyncExternalStore(subscribeNarrow,()=>window.matchMedia('(max-width:760px)').matches,()=>false);
 const {session,status}=useBrowserSession();const {appearance,setAppearance}=useAppearance();
 const navigation=<><WorkspaceNavigation active={active} onNavigate={onNavigate?id=>{onNavigate(id);setOpen(false);}:undefined}/>{sidebarExtra}</>;
 return <Layout className={`console-layout${chat?' console-chat':''}`} data-collapsed={collapsed}>
 <a href="#workspace-content" className="workspace-skip">跳到内容</a>
 <Layout.Header className="console-navbar"><Space><Button ref={menuTrigger} aria-expanded={open} className="workspace-menu-toggle" type="text" aria-label="打开导航" onClick={()=>setOpen(true)} icon={<IconMenuUnfold/>}/><WorkspaceBrand/><Breadcrumb className="shell-breadcrumb"><Breadcrumb.Item>工作空间</Breadcrumb.Item>{breadcrumbParent&&<Breadcrumb.Item><a href={breadcrumbParent.href}>{breadcrumbParent.label}</a></Breadcrumb.Item>}<Breadcrumb.Item>{title}</Breadcrumb.Item></Breadcrumb></Space><Space className="navbar-actions" size={12}>{headerExtra}{!chat&&!headerExtra&&session?.authenticated&&<Button type="text" loading={logoutBusy} onClick={()=>void logout()}>退出登录</Button>}<Tooltip content={appearance==='dark'?'浅色模式':'深色模式'}><Button type="text" shape="circle" aria-label={appearance==='dark'?'切换亮色模式':'切换暗色模式'} icon={appearance==='dark'?<IconSun/>:<IconMoon/>} onClick={()=>setAppearance(appearance==='dark'?'light':'dark')}/></Tooltip><Avatar size={28}><IconUser/></Avatar><Typography.Text className="navbar-identity">{status==='loading'?'正在验证账号…':session?.authenticated?session.displayName||'当前账号':status==='error'?'身份状态暂不可用':'未登录'}</Typography.Text></Space></Layout.Header>
 {!narrow&&<Layout.Sider className="console-sider" width={220} collapsedWidth={48} collapsed={collapsed} trigger={null} collapsible>{navigation}<Button className="sider-toggle" type="text" aria-label={collapsed?'展开导航':'收起导航'} icon={collapsed?<IconMenuUnfold/>:<IconMenuFold/>} onClick={()=>setCollapsed(!collapsed)}/></Layout.Sider>}
 <Drawer {...{role:'dialog','aria-modal':true,'aria-label':'工作空间',tabIndex:-1}} afterClose={()=>menuTrigger.current?.focus()} title="工作空间" placement="left" width="min(320px,90vw)" visible={open} onCancel={()=>setOpen(false)} footer={null} mountOnEnter={false} focusLock autoFocus escToExit>{narrow?navigation:null}</Drawer>
 <Layout className="console-body"><Layout.Content id="workspace-content" className="console-content" tabIndex={-1}>{logoutFailure&&<Alert type="error" content={logoutFailure}/>} {children}</Layout.Content></Layout>
 </Layout>;
}
