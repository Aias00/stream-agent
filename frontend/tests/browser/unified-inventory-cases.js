import {choose} from '../arco-select.mjs';
// Every nested platform inventory row has a route, real opening action and visible assertion.
// These fixtures are synthetic and refuse all mutations; publication/delivery is never clicked.
export const adminInventoryCases=[
 ['A37','accounts','账号角色与仓库授权'],
 ['A38','accounts','授权变更预览','authority-preview'],
 ['A39','accounts','授权变更预览','repository-preview'],
 ['A01','workbench&view=monitor','持续事项','monitor'],
 ['A02','workbench&view=incidents','问题处理','incidents'],
 ['A03','workbench&view=schedules','周期任务','schedule-history'],
 ['A04','workbench&view=roles','自动分派与执行预检','routing'],
 ['A05','agent','通用助手'],
 ['A06','agent','Provider 选择'],
 ['A07','agent','执行处理器','processors'],
 ['A08','agent','资源授权（ACL）','acl'],
 ['A09','capability-gaps','能力需求'],
 ['A10','alerts','告警与自愈记录'],
 ['A11','integrations','接入新业务','onboarding'],
 ['A12','integrations','接入应用','client'],
 ['A13','integrations','API Key · 审阅业务 · Fixture','client'],
 ['A14','integrations','业务租户与用户配额 · 审阅业务 · Fixture','business-policy'],
 ['A15','integrations','自动任务路由 · fixture','client'],
 ['A16','integrations','持续工作与人工待办','work-items'],
 ['A17','integrations','应用知识库与检索策略 · fixture','app-knowledge'],
 ['A18','integrations','活动执行绑定 · fixture','client'],
 ['A19','integrations','委派与连接 · 审阅业务 · Fixture','delegation'],
 ['A20','integrations','后台试运行 · 审阅业务 · Fixture','trial'],
 ['A21','integrations','调用记录与累计用量','client'],
 ['A22','integrations','发布统一执行版本','definition'],
 ['A23','integrations','持久执行草稿'],
 ['A24','integrations','Provider 与执行配置','catalog'],
 ['A25','integrations','发布 Sandbox 能力版本','sandbox'],
 ['A26','integrations','基础能力（v1/v2）'],
 ['A27','organization','组织策略'],
 ['A28','organization','组织协作权限','tenant-grant'],
 ['A29','accounts','企业身份绑定','account'],
 ['A30','users','权限设置'],
 ['A31','organization','共享知识库','knowledge'],
 ['A32','quota','执行与用量上限'],
 ['A33','audit','每次变更，有迹可循'],
 ['A34','accounts','邀请用户设置初始密码','invite'],
 ['A35','agent','创建新的 Agent','new-agent'],
 ['A36','capability-gaps','先关联实际配置，再验证解决。此流程不会授予权限或发送业务消息。','process-gap'],
];
export async function openAdminInventory(page,action){
 if(['client','business-policy','work-items','app-knowledge','delegation','trial'].includes(action))await page.getByRole('button',{name:'审阅业务 · Fixture · 启用',exact:true}).click();
 if(action==='invite')await page.getByRole('button',{name:'邀请新账号',exact:true}).click();
 if(action==='new-agent')await page.getByRole('button',{name:'新建 Agent',exact:true}).click();
 if(action==='process-gap')await page.getByRole('button',{name:'处理此需求',exact:true}).click();
 if(action==='monitor')await page.getByRole('button',{name:/整理审阅证据与后续待办/}).click();
 if(action==='schedule-history')await page.getByRole('button',{name:'执行记录',exact:true}).click();
 if(action==='sandbox')await page.getByRole('button',{name:'发布 Sandbox 基础能力',exact:true}).click();
 if(action==='incidents')await page.getByRole('button',{name:'查看处理链路',exact:true}).click();
 if(action==='routing')await page.getByText('自动分派与执行预检',{exact:true}).click();
 if(action==='processors')await page.getByText('高级设置 · 执行处理器',{exact:true}).click();
 if(action==='acl')await page.getByRole('button',{name:'读取 Agent 权限',exact:true}).click();
 if(['authority-preview','repository-preview'].includes(action)){await choose(page.getByRole('combobox',{name:'当前组织账号',exact:true}),'alice');await page.getByRole('textbox',{name:'授权依据',exact:true}).fill('合成授权来源');if(action==='repository-preview')await choose(page.getByRole('combobox',{name:'已有仓库范围',exact:true}),'fixture-scope|fixture/repository');await page.getByRole('button',{name:action==='authority-preview'?'预览管理员角色变更':'预览仓库授权变更',exact:true}).click();}
 if(action==='onboarding')await page.getByRole('button',{name:'开始接入新业务',exact:true}).click();
 if(action==='business-policy')await page.getByRole('button',{name:'管理业务租户配额',exact:true}).click();
 if(action==='work-items'){await page.getByRole('button',{name:'查看持续工作',exact:true}).click();await page.getByRole('button',{name:/整理审阅证据与后续待办/}).click();}
 if(action==='app-knowledge'){await page.getByRole('button',{name:/工程手册 · APPLICATION/}).click();await page.getByRole('button',{name:'查看该范围资料',exact:true}).click();}
 if(action==='delegation')await page.getByRole('button',{name:'管理委派与连接',exact:true}).click();
 if(action==='trial')await choose(page.getByRole('combobox',{name:'试运行凭证 Key ID',exact:true}),'fixture-key-metadata');
 if(action==='definition')await page.getByText('兼容入口：直接发布统一执行版本',{exact:true}).click();
 if(action==='catalog')await page.getByRole('button',{name:'标准执行 · 启用',exact:true}).click();
 if(action==='tenant-grant'){await page.locator('input[name=administratorUser]').fill('alice');await page.getByRole('button',{name:'读取协作权限',exact:true}).click();}
 if(action==='account')await page.getByRole('button',{name:/林溪 · alice/}).click();
 if(action==='knowledge')await choose(page.getByRole('combobox',{name:'选择知识库',exact:true}),'handbook');
}
