import {accountLoginHref} from './unified-session';
import {Button,Result,Spin} from '@arco-design/web-react';
import {WorkspaceShell} from './WorkspaceShell';
import {useBrowserSession,refreshBrowserSession} from './browser-session';
import {businessCatalog} from './business-catalog';
import './business-center.css';
export default function BusinessPage(){
 const {session,status}=useBrowserSession();
 const path=location.pathname.replace(/\/$/,'') || '/business';
 const visible=businessCatalog.filter(item=>item.visible(session));
 const module=businessCatalog.find(item=>item.href===path)||(path==='/business'&&visible.length===1?visible[0]:undefined);
 const View=module?.view;
 let content;
 if(status==='loading') content=<div className="business-state"><Spin tip="正在验证账号…"/></div>;
 else if(status==='error') content=<Result status="error" title="身份服务暂不可用" extra={<Button onClick={()=>void refreshBrowserSession()}>重试</Button>}/>;
 else if(!session?.authenticated) content=<Result status="403" title="请先登录工作空间" extra={<Button href={accountLoginHref()}>前往登录</Button>}/>;
 else if(path==='/business'&&!module) content=<section className="business-center"><h1>业务中心</h1><p>选择业务模块进入工作空间。</p>{visible.length?<div className="business-catalog">{visible.map(item=><a className="business-card" href={item.href} key={item.id}><h2>{item.label}</h2><p>{item.description}</p><span>进入业务 →</span></a>)}</div>:<Result status="info" title="当前账号暂无可用业务"/>}</section>;
 else if(!module) content=<Result status="404" title="业务不存在" extra={<Button href="/business">返回业务中心</Button>}/>;
 else if(!module.visible(session)) content=<Result status="403" title="当前账号暂无此业务的访问入口" extra={<Button href="/business">返回业务中心</Button>}/>;
 else content=View?<View/>:null;
 return <WorkspaceShell title={module?.label||'业务中心'} active="business-center" breadcrumbParent={module&&visible.length>1?{label:'业务中心',href:'/business'}:undefined}>{content}</WorkspaceShell>;
}
