import {WorkspaceRecord} from './WorkspaceContent';
import {WorkspaceState} from './WorkspaceContent';
import {UiButton} from "./ui";
import type {AdminApi,AgentConfiguration} from "./admin-api";
import {adminError} from "./admin-api";
import {useResource} from "./admin-resource";

export type Preset={id:string;name:string;modelTier:string;recommendedSkills:string[];unavailableTools:string[];capabilityNote:string;configuration:AgentConfiguration};
const descriptions:Record<string,string>={triage:"判断请求类型，澄清信息与建议分派",research:"检索资料、阅读代码、汇总证据",coding:"通用开发、缺陷定位与修改方案",backend:"接口、持久化、事务与恢复",frontend:"页面交互、响应式与可访问性",review:"正确性、安全与兼容性审查",qa:"回归、边界、并发与恢复验证",docs:"使用指南、接口与配置文档",data:"数据质量、统计与可复核报告",ops:"日志、健康、连接与性能诊断"};
export function AgentPresetCatalog({api,installed,onChoose,onSelect}:{api:AdminApi;installed:string[];onChoose:(draft:AgentConfiguration)=>void;onSelect:(id:string)=>void}){
 const resource=useResource<{items:Preset[];source:string}>(api,"/agent-presets");
 return <details className="agent-presets"><summary>通用角色预设 · 10 种</summary><p className="admin-muted">职责、工具与工作方法的起点。模型默认继承部署配置；已有业务 Agent 保持独立。</p>
 {resource.busy&&<p>正在读取角色预设…</p>}{resource.error!=null&&<WorkspaceState role="alert">{adminError(resource.error)} <UiButton intent="secondary" type="button" onClick={resource.reload}>重试</UiButton></WorkspaceState>}
 <div className="agent-preset-grid">{resource.data?.items.map(preset=><WorkspaceRecord key={preset.id}><header><strong>{preset.name}</strong><code>{preset.id}</code></header><p>{descriptions[preset.id]}</p><small>{preset.modelTier==="fast"?"建议快速路由":"建议强推理路由"} · 当前继承默认模型</small><p className="admin-muted">{preset.configuration.tools?.length||0} 个可用只读工具{preset.unavailableTools.length?` · ${preset.unavailableTools.length} 个建议工具未就绪`:""}</p><details><summary>能力与建议工作方法</summary><p>{preset.capabilityNote}</p><p>建议技能（未自动安装）：{preset.recommendedSkills.join("、")}</p></details><UiButton intent="secondary" type="button" className="admin-button secondary" onClick={()=>installed.includes(preset.id)?onSelect(preset.id):onChoose(preset.configuration)}>{installed.includes(preset.id)?"查看角色":"使用预设"}</UiButton></WorkspaceRecord>)}</div>
 <p className="admin-muted">创建和编辑使用原 Agent 管理、审计和权限流程，不自动授予用户访问权或资源权限。<a href="https://github.com/thefullgc/opensuperagent/tree/main/seed/definitions" target="_blank" rel="noopener noreferrer">角色划分参考 OpenSuperAgent ↗</a></p></details>;
}
