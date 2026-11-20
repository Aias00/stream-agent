import {WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {UiSelect,UiButton,UiInput,UiTextarea} from "./ui";
import { useId, useState } from "react";
import { ArrowDown, ArrowUp, Plus, RefreshCw, Trash2 } from "./icons";
import type { ExecutionProcessor, ProcessorBinding, ProcessorPlan } from "./admin-api";
import { defaultProcessorConfig, processorAvailable, processorKey, processorKinds } from "./processor-plan";

export function ProcessorPlanEditor({ value, catalog, loading, catalogError, disabled, onChange, onInvalid, reload }: {
  value?: ProcessorPlan | null;
  catalog: ExecutionProcessor[];
  loading: boolean;
  catalogError: boolean;
  disabled: boolean;
  onChange: (plan: ProcessorPlan | null) => void;
  onInvalid: (message: string | null) => void;
  reload: () => void;
}) {
  const instance = useId();
  const [selected, setSelected] = useState("");
  const [raw, setRaw] = useState<Record<string, string>>({});
  const [invalid, setInvalid] = useState<Record<string, string>>({});
  const bindings = value?.bindings ?? [];
  const available = catalog.filter(item => !bindings.some(binding => processorKey(binding) === processorKey(item)));
  const replace = (next: ProcessorBinding[]) => onChange(next.length ? { bindings: next } : null);
  function config(index: number, values: Record<string, unknown>) {
    replace(bindings.map((binding, at) => at === index ? { ...binding, config: values } : binding));
  }
  function errorFor(key: string, message?: string) {
    const errors = { ...invalid }; if (message) errors[key] = message; else delete errors[key];
    setInvalid(errors); onInvalid(Object.values(errors)[0] ?? null);
  }
  function jsonConfig(index: number, text: string) {
    const key = processorKey(bindings[index]); setRaw(current => ({ ...current, [key]: text }));
    try {
      const parsed: unknown = JSON.parse(text);
      if (!parsed || Array.isArray(parsed) || typeof parsed !== "object") throw new Error("object required");
      config(index, parsed as Record<string, unknown>); errorFor(key);
    } catch { errorFor(key, `${key} 的配置必须是有效 JSON 对象；草稿已保留。`); }
  }
  function remove(index: number) {
    const key = processorKey(bindings[index]); errorFor(key);
    setRaw(current => { const next = { ...current }; delete next[key]; return next; });
    replace(bindings.filter((_, at) => at !== index));
  }
  function move(index: number, direction: number) {
    const next = [...bindings]; [next[index], next[index + direction]] = [next[index + direction], next[index]]; replace(next);
  }
  function add() {
    const item = available.find(item => processorKey(item) === selected);
    if (!item || bindings.length >= 16) return;
    replace([...bindings, { id: item.id, version: item.version, kind: item.kind, config: defaultProcessorConfig(item) }]); setSelected("");
  }
  return <WorkspaceSection className="admin-processors" aria-label="执行处理器配置">
    <p className="admin-footnote">同一阶段按列表顺序执行，阶段之间的先后顺序由执行引擎决定。保存不会发布能力或执行任务。</p>
    {loading ? <WorkspaceState role="status" className="admin-muted" kind="loading">正在读取已部署的处理器…</WorkspaceState> : catalogError ? <div className="admin-notice" role="status">
      <span>处理器目录读取失败。已有配置仍保留；无处理器的 Agent 可继续编辑。</span>
      <UiButton intent="secondary" type="button" className="admin-button secondary" onClick={reload} disabled={disabled}><RefreshCw size={14} />重试读取目录</UiButton>
    </div> : null}
    <WorkspaceList ordered className="admin-processor-list">
      {bindings.map((binding, index) => {
        const key = processorKey(binding), labelId = `${instance}-${key}`, supported = !loading && !catalogError && processorAvailable(binding, catalog);
        const descriptor = catalog.find(item => processorKey(item) === key && item.kind === binding.kind);
        const values = binding.config;
        return <li key={key} data-processor-key={key} className={`admin-processor${supported ? "" : " unavailable"}`}>
          <div className="admin-processor-heading">
            <div><strong>{index + 1}. {processorKinds[binding.kind] ?? binding.kind}</strong><code>{key}</code></div>
            <div className="admin-processor-actions">
              <UiButton intent="ghost" type="button" className="admin-icon-button" aria-label={`上移 ${key}`} disabled={disabled || index === 0} onClick={() => move(index, -1)}><ArrowUp size={16} /></UiButton>
              <UiButton intent="ghost" type="button" className="admin-icon-button" aria-label={`下移 ${key}`} disabled={disabled || index === bindings.length - 1} onClick={() => move(index, 1)}><ArrowDown size={16} /></UiButton>
              <UiButton intent="ghost" type="button" className="admin-icon-button" aria-label={`删除 ${key}`} disabled={disabled} onClick={() => remove(index)}><Trash2 size={16} /></UiButton>
            </div>
          </div>
          {descriptor?.description && <p className="admin-footnote">{descriptor.description}</p>}
          {!supported ? <>
            <p className="admin-processor-warning">{loading || catalogError ? "尚未确认此版本是否可用。" : "此处理器版本当前不可用。"}原配置已保留；可显式删除，或仅关闭“接收新任务”。</p>
            <label className="admin-field"><span id={labelId} className="admin-field-label">保留的配置 · {key}</span><UiTextarea rows={4} readOnly aria-labelledby={labelId} value={raw[key] ?? JSON.stringify(values, null, 2)} /></label>
          </> : key === "context.static@1" ? <label className="admin-field">
            <span id={labelId} className="admin-field-label">补充上下文</span>
            <UiTextarea rows={4} required maxLength={4000} disabled={disabled} aria-labelledby={labelId} aria-describedby={`${labelId}-hint`} value={typeof values.text === "string" ? values.text : ""} onChange={event => config(index, { ...values, text: event.target.value })} />
            <span id={`${labelId}-hint`} className="admin-field-hint">作为参考内容加入上下文，不覆盖系统权限与预算。</span>
          </label> : key === "model.output-limit@1" ? <label className="admin-field">
            <span id={labelId} className="admin-field-label">模型输出字符上限</span>
            <UiInput type="number" min={1} max={16000} step={1} required disabled={disabled} aria-labelledby={labelId} value={typeof values.max_characters === "number" ? values.max_characters : ""} onChange={event => config(index, { ...values, max_characters: event.target.value === "" ? null : event.target.valueAsNumber })} />
          </label> : key === "tool.deny@1" || key === "result.required-fields@1" ? (() => {
            const field = key === "tool.deny@1" ? "tools" : "fields";
            return <label className="admin-field"><span id={labelId} className="admin-field-label">{field === "tools" ? "禁止调用的工具" : "结果必需字段"}</span>
              <UiTextarea rows={3} required maxLength={5000} disabled={disabled} aria-labelledby={labelId} aria-describedby={`${labelId}-hint`} value={raw[key] ?? (Array.isArray(values[field]) ? (values[field] as unknown[]).join("\n") : "")} onChange={event => {
                const text = event.target.value; setRaw(current => ({ ...current, [key]: text }));
                config(index, { ...values, [field]: text.split(/[\n,]/).map(item => item.trim()).filter(Boolean) });
              }} /><span id={`${labelId}-hint`} className="admin-field-hint">每行一个名称，也可用英文逗号分隔。{field === "fields" && "验收结果必须为包含这些字段的 JSON 对象，字段值不能为 null。"}</span></label>;
          })() : <>
            <label className="admin-field"><span id={labelId} className="admin-field-label">处理器 JSON 配置 · {key}</span><UiTextarea rows={6} required maxLength={16000} spellCheck={false} disabled={disabled} aria-labelledby={labelId} aria-invalid={Boolean(invalid[key])} value={raw[key] ?? JSON.stringify(values, null, 2)} onChange={event => jsonConfig(index, event.target.value)} /></label>
            {descriptor?.configSchema && <details><summary>查看配置约束</summary><pre>{JSON.stringify(descriptor.configSchema, null, 2)}</pre></details>}
            <p className="admin-field-hint">使用部署方提供的配置格式，保存前由服务端预检。</p>
          </>}
          {invalid[key] && <WorkspaceState className="admin-processor-warning" role="alert">{invalid[key]}</WorkspaceState>}
        </li>;
      })}
    </WorkspaceList>
    {!bindings.length && <p className="admin-muted">尚未配置执行处理器，继续使用现有执行流程。</p>}
    <div className="admin-processor-add">
      <label className="admin-field"><span id={`${instance}-add`} className="admin-field-label">添加已部署处理器</span><UiSelect value={selected} aria-labelledby={`${instance}-add`} disabled={disabled || loading || catalogError || bindings.length >= 16} onChange={event => setSelected(event.target.value)}>
        <option value="">选择处理器与版本</option>{available.map(item => <option key={processorKey(item)} value={processorKey(item)}>{processorKinds[item.kind]} · {processorKey(item)}</option>)}
      </UiSelect></label>
      <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={disabled || !selected || loading || catalogError || bindings.length >= 16} onClick={add}><Plus size={16} />添加处理器</UiButton>
      {!catalogError && <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={disabled || loading} onClick={reload}><RefreshCw size={14} />刷新目录</UiButton>}
    </div>
    {bindings.length >= 16 && <p className="admin-muted">最多配置 16 个处理器。</p>}
  </WorkspaceSection>;
}
