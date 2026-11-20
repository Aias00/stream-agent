/** Navigation metadata only. Registration never creates an execution or grants access.
 * Each module mounts its existing identity gate and owns its API/CSRF adapter. */
export type WorkspaceModule = {
  id: string; label: string; href: string; group: 'personal' | 'business' | 'platform';
  identity: 'account' | 'admin' | 'business'; description: string;
};
export const workspaceModules: readonly WorkspaceModule[] = [
  {id:'conversation',label:'对话',href:'/',group:'personal',identity:'account',description:'与 Agent 协作，接续已有对话'},
  {id:'tasks',label:'我的任务',href:'/?workspace=tasks',group:'personal',identity:'account',description:'长期目标与每次执行'},
  {id:'reviews',label:'PR 与 Issue 审阅',href:'/admin/?section=workbench&view=business',group:'business',identity:'business',description:'仓库事项、人工待办与交付回执'},
  {id:'mail',label:'邮箱与发送',href:'/settings/mail',group:'personal',identity:'account',description:'发件地址与发送记录'},
  {id:'admin',label:'平台管理',href:'/admin/?section=workbench&view=monitor',group:'platform',identity:'admin',description:'应用、执行、组织与权限'},
];
export const adminSections = ['workbench','capability-gaps','alerts','integrations','agent','organization','accounts','users','quota','audit'] as const;
export type AdminSection = typeof adminSections[number];
export function adminSection(url: URL): AdminSection {
  const value = url.searchParams.get('section') || url.hash.replace('#admin-','');
  return adminSections.includes(value as AdminSection) ? value as AdminSection : 'workbench';
}
export function workspaceModule(url: URL, modules:readonly WorkspaceModule[]=workspaceModules): string {
  if (/^\/settings\/mail\/?$/.test(url.pathname)) return 'mail';
  if (/^\/reviews\/?$/.test(url.pathname)) return 'reviews';
  if (/^\/admin\/?$/.test(url.pathname)) return adminSection(url)==='workbench' && (url.searchParams.get('view') || 'business')==='business' ? 'reviews' : 'admin';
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
