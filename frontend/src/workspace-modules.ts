/** Navigation metadata only. Registration never creates an execution or grants access.
 * Each module mounts its existing identity gate and owns its API/CSRF adapter. */
export type WorkspaceModule = {
  id: string; label: string; href: string; group: 'personal' | 'business' | 'platform';
  identity: 'account' | 'admin' | 'business'; description: string;
};
export const workspaceModules: readonly WorkspaceModule[] = [
  {id:'conversation',label:'对话',href:'/',group:'personal',identity:'account',description:'与 Agent 协作，接续已有对话'},
  {id:'tasks',label:'我的任务',href:'/?workspace=tasks',group:'personal',identity:'account',description:'长期目标与每次执行'},
  {id:'business-center',label:'业务中心',href:'/business',group:'business',identity:'account',description:'浏览业务模块'},
  {id:'mail',label:'邮箱与发送',href:'/settings/mail',group:'personal',identity:'account',description:'发件地址与发送记录'},
  {id:'admin-agent',label:'Agent 定义',href:'/admin/?section=agent',group:'platform',identity:'admin',description:'Agent 定义'},
  {id:'admin-capability-gaps',label:'能力需求',href:'/admin/?section=capability-gaps',group:'platform',identity:'admin',description:'能力需求'},
  {id:'admin-alerts',label:'告警与自愈记录',href:'/admin/?section=alerts',group:'platform',identity:'admin',description:'告警与自愈记录'},
  {id:'admin-monitor',label:'执行监控',href:'/admin/?section=monitor',group:'platform',identity:'admin',description:'持续事项与执行追踪'},
  {id:'admin-incidents',label:'问题处理',href:'/admin/?section=incidents',group:'platform',identity:'admin',description:'问题记录与人工处理'},
  {id:'admin-schedules',label:'周期任务',href:'/admin/?section=schedules',group:'platform',identity:'admin',description:'周期配置与运行记录'},
  {id:'admin-integrations',label:'应用接入',href:'/admin/?section=integrations',group:'platform',identity:'admin',description:'应用接入'},
  {id:'admin-organization',label:'组织与权限组',href:'/admin/?section=organization',group:'platform',identity:'admin',description:'组织与权限组'},
  {id:'admin-accounts',label:'登录账号',href:'/admin/?section=accounts',group:'platform',identity:'admin',description:'登录账号'},
  {id:'admin-users',label:'用户权限',href:'/admin/?section=users',group:'platform',identity:'admin',description:'用户权限'},
  {id:'admin-quota',label:'资源与配额',href:'/admin/?section=quota',group:'platform',identity:'admin',description:'资源与配额'},
  {id:'admin-audit',label:'操作审计',href:'/admin/?section=audit',group:'platform',identity:'admin',description:'操作审计'},
];
export const adminSections = ['monitor','incidents','schedules','capability-gaps','alerts','integrations','agent','organization','accounts','users','quota','audit'] as const;
export type AdminSection = typeof adminSections[number];

const legacyAdminSections: Record<string, AdminSection> = {
  roles: 'agent',
  workbench: 'monitor',
};

export function adminSection(url: URL): AdminSection {
  const section = url.searchParams.get('section') || url.hash.replace(/^#admin-(?:nav-)?/, '');
  const view = url.searchParams.get('view');
  if (section === 'workbench' && view === 'incidents') return 'incidents';
  if (section === 'workbench' && view === 'schedules') return 'schedules';
  if (section === 'workbench' && view === 'roles') return 'agent';
  if (section === 'workbench' && view === 'monitor') return 'monitor';
  if (Object.prototype.hasOwnProperty.call(legacyAdminSections, section)) return legacyAdminSections[section];
  return adminSections.includes(section as AdminSection) ? section as AdminSection : 'monitor';
}

/** Canonicalize bookmarks before mounting page adapters; old workbench business links now open the existing business center. */
export function canonicalWorkspaceUrl(url: URL): URL {
  const next = new URL(url);
  if (/^\/reviews\/?$/.test(next.pathname)) {
    next.pathname = '/business/reviews';
    return next;
  }
  if (!/^\/admin\/?$/.test(next.pathname)) return next;

  const rawSection = next.searchParams.get('section') || next.hash.replace(/^#admin-(?:nav-)?/, '');
  const view = next.searchParams.get('view');
  if (rawSection === 'business' || rawSection === 'workbench' && view === 'business') {
    next.pathname = '/business';
    next.searchParams.delete('section');
    next.searchParams.delete('view');
    next.hash = '';
    return next;
  }

  next.searchParams.set('section', adminSection(next));
  next.searchParams.delete('view');
  next.hash = '';
  return next;
}

export function workspaceModule(url: URL, modules:readonly WorkspaceModule[]=workspaceModules): string {
  if (/^\/settings\/mail\/?$/.test(url.pathname)) return 'mail';
  if (/^\/business(?:\/|$)/.test(url.pathname) || /^\/reviews\/?$/.test(url.pathname)) return 'business-center';
  if (/^\/admin\/?$/.test(url.pathname)) return 'admin';
  const requested=url.searchParams.get('workspace');
  const registered=modules.find(item=>{const target=new URL(item.href,url.origin);return target.pathname===url.pathname && target.searchParams.get('workspace')===requested;});
  return registered?.id || 'conversation';
}
export function registerWorkspaceModule(modules: readonly WorkspaceModule[], module: WorkspaceModule): readonly WorkspaceModule[] {
  if (!/^[a-z][a-z0-9-]*$/.test(module.id) || modules.some(item=>item.id===module.id)) throw Error('Module id must be unique');
  const target = new URL(module.href, 'https://workspace.invalid');
  if (!module.href.startsWith('/') || module.href.startsWith('//') || target.origin !== 'https://workspace.invalid') throw Error('Module navigation must stay within the workspace');
  return [...modules, {...module}];
}
