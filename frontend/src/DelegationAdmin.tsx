import {WorkspaceFieldGroup} from './WorkspaceContent';
import {WorkspaceForm, WorkspaceSection, WorkspaceState, WorkspaceToolbar} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiSelect,UiButton,UiInput} from "./ui";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { AdminApiError, adminError, type AdminApi } from "./admin-api";
import { useResource } from "./admin-resource";

type Client = { id: string; name: string; enabled: boolean };
type Policy = { clientId: string; enabled: boolean; revision: number; maxTtlSeconds: number; capabilities: string[]; scopes: string[]; resources: string[]; connectionIds: string[] };
type Connection = { clientId: string; id: string; name: string; enabled: boolean; revision: number; connectorRef: string; credentialRef: string; operations: string[]; resources: string[] };
type Connector = { id: string; operations: string[]; credentialRefs: string[] };
type ConnectionPage = { items: Connection[] };
const root = "/integrations";
const values = (text: string) => [...new Set(text.split(",").map(value => value.trim()).filter(Boolean))];
const toggle = (items: string[], value: string, checked: boolean) => checked ? [...new Set([...items, value])] : items.filter(item => item !== value);
function conflict(reason: unknown) { return reason instanceof AdminApiError && reason.status === 409; }
function unknownOutcome(reason: unknown) { return !(reason instanceof AdminApiError) || reason.status >= 500 || reason.status === 408; }
function saveError(reason: unknown) {
  if (conflict(reason)) return "配置已被其他管理员更新，当前草稿已保留。请重新加载配置后核对再保存。";
  if (unknownOutcome(reason)) return "保存结果未知，当前草稿已保留。请重新加载配置核对结果后再保存。";
  return adminError(reason);
}

/** This panel manages the trusted backend's authority, never a browser-held delegation credential. */
export function DelegationAdmin({ api, client }: { api: AdminApi; client: Client }) {
  const [open, setOpen] = useState(false);
  return <WorkspaceSection className="admin-card">
    <WorkspacePageHeader compact level={2} title={<> 委派与连接 · {client.name} </>}/>
    <p className="admin-footnote">受信业务后端先验证用户登录与资源权限，再使用应用 API Key 申请限时委派。委派 ID 只在该应用内有效；用户读取权限仍由业务后端控制。</p>
    <UiButton intent="secondary" type="button" className="admin-button secondary" aria-expanded={open} onClick={() => setOpen(value => !value)}>{open ? "收起委派与连接" : "管理委派与连接"}</UiButton>
    {open && <DelegationConfiguration key={client.id} api={api} client={client} />}
  </WorkspaceSection>;
}

function DelegationConfiguration({ api, client }: { api: AdminApi; client: Client }) {
  const base = `${root}/clients/${encodeURIComponent(client.id)}`;
  const policy = useResource<Policy>(api, `${base}/delegation-policy`);
  const connections = useResource<ConnectionPage>(api, `${base}/connections`);
  const connectors = useResource<{ items: Connector[] }>(api, `${root}/connection-connectors`);
  const [selected, setSelected] = useState<Connection | null>(null), [selection, setSelection] = useState(0);
  const [reloadBusy, setReloadBusy] = useState(false), [reloadError, setReloadError] = useState("");
  const generation = useRef(0), active = useRef(true);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  function select(value: Connection | null) { generation.current++; setSelection(generation.current); setSelected(value); setReloadError(""); setReloadBusy(false); }
  function saved(value: Connection, version: number) {
    if (!active.current) return;
    connections.reload();
    if (generation.current === version) select(value);
  }
  async function reloadSelected(id: string) {
    const version = generation.current;
    if (reloadBusy) return;
    setReloadBusy(true); setReloadError("");
    try {
      const page = await api<ConnectionPage>(`${base}/connections`);
      if (!active.current) return;
      connections.setData(page);
      if (generation.current === version) select(page.items.find(item => item.id === id) ?? null);
    } catch (reason) { if (active.current && generation.current === version) setReloadError(adminError(reason)); }
    finally { if (active.current && generation.current === version) setReloadBusy(false); }
  }
  return <>
    <WorkspacePageHeader compact level={3} title={<> 委派签发策略 </>}/>
    <p className="admin-footnote">首次启用即授权此应用后台声明其用户身份。能力、资源和连接均采用精确允许列表；更改策略会使引用旧版本的委派失效。应用与 Key 还需显式授予 delegations:create、delegations:read、delegations:revoke，签发任务及人工回答仍需对应 tasks scope。</p>
    {policy.error != null && <WorkspaceState role="alert">{adminError(policy.error)}</WorkspaceState>}
    {policy.busy && <WorkspaceState role="status" kind="loading">正在加载委派策略…</WorkspaceState>}
    {policy.data && <PolicyEditor key={`policy-${client.id}-${policy.data.revision}`} api={api} path={`${base}/delegation-policy`} initial={policy.data} connections={connections.data?.items ?? []} connectionsReady={!connections.busy && connections.error == null && connections.data != null} reload={policy.reload} />}
    {!policy.data && !policy.busy && <UiButton intent="secondary" type="button" className="admin-button secondary" onClick={policy.reload}>重新加载委派策略</UiButton>}

    <WorkspacePageHeader compact level={3} title={<> 应用连接 </>}/>
    <p className="admin-footnote">连接只能引用部署方预置的只读连接器与凭据。此处不接收地址或密钥，连接配置不会直接开放业务写入。保存新版本或停用连接会使引用旧版本的委派失效。</p>
    {(connections.error != null || connectors.error != null) && <WorkspaceState role="alert">{adminError(connections.error ?? connectors.error)}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions">
      <UiButton intent="secondary" type="button" className="admin-button secondary" onClick={() => select(null)}>新建应用连接</UiButton>
      <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={connections.busy || connectors.busy} onClick={() => { connections.reload(); connectors.reload(); }}>刷新连接目录</UiButton>
      {connections.data?.items.map(connection => <UiButton intent="secondary" type="button" className="admin-button secondary" key={connection.id} onClick={() => select(connection)}>{connection.name} · {connection.enabled ? "启用" : "停用"}</UiButton>)}
    </WorkspaceToolbar>
    {!connectors.busy && connectors.error == null && !connectors.data?.items.length && <p className="admin-footnote">尚未预置连接器。请由部署方配置连接器与凭据引用后再新建连接；已有连接仍可停用。</p>}
    {reloadError && <WorkspaceState role="alert">{reloadError}</WorkspaceState>}
    <ConnectionEditor key={`connection-${client.id}-${selection}`} api={api} base={base} clientId={client.id} initial={selected} connectors={connectors.data?.items ?? []} catalogReady={!connectors.busy && connectors.error == null && connectors.data != null} reloadBusy={reloadBusy} reload={id => void reloadSelected(id)} done={value => saved(value, selection)} />
  </>;
}

function PolicyEditor({ api, path, initial, connections, connectionsReady, reload }: { api: AdminApi; path: string; initial: Policy; connections: Connection[]; connectionsReady: boolean; reload: () => void }) {
  const [draft, setDraft] = useState(initial), [capabilities, setCapabilities] = useState(initial.capabilities.join(",")), [resources, setResources] = useState(initial.resources.join(","));
  const [busy, setBusy] = useState(false), [blocked, setBlocked] = useState(false), [error, setError] = useState(""), [saved, setSaved] = useState(false);
  const active = useRef(true), pending = useRef(false);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  const missingConnections = draft.connectionIds.filter(id => !connections.some(connection => connection.id === id && connection.enabled));
  const invalidEnabled = draft.enabled && (!draft.scopes.includes("tasks:create") || values(capabilities).length === 0 || draft.connectionIds.length > 0 && (!connectionsReady || missingConnections.length > 0));
  async function save(event: FormEvent) {
    event.preventDefault(); if (busy || pending.current || blocked || invalidEnabled) return;
    pending.current = true; setBusy(true); setError(""); setSaved(false);
    try {
      const value = await api<Policy>(path, { method: "PUT", body: JSON.stringify({ ...draft, capabilities: values(capabilities), resources: values(resources) }) });
      if (active.current) { setDraft(value); setCapabilities(value.capabilities.join(",")); setResources(value.resources.join(",")); setSaved(true); }
    } catch (reason) { if (active.current) { setBlocked(conflict(reason) || unknownOutcome(reason)); setError(saveError(reason)); } }
    finally { pending.current = false; if (active.current) setBusy(false); }
  }
  const listedConnections = [...connections, ...draft.connectionIds.filter(id => !connections.some(connection => connection.id === id)).map(id => ({ id, name: id, enabled: false }))];
  return <WorkspaceForm onSubmit={event => void save(event)} onChange={() => setSaved(false)} aria-label="委派签发策略">
    <WorkspaceFieldGroup className="admin-field-grid" disabled={busy || blocked}>
      <label className="admin-field"><span>信任应用后台签发用户委派</span><UiInput type="checkbox" checked={draft.enabled} onChange={event => { setDraft({ ...draft, enabled: event.target.checked }); setSaved(false); }} /></label>
      <label className="admin-field"><span>委派最长有效期（秒）</span><UiInput type="number" required min={1} max={604800} value={draft.maxTtlSeconds} onChange={event => setDraft({ ...draft, maxTtlSeconds: Number(event.target.value) })} /></label>
      <label className="admin-field"><span>可委派执行能力（id@version，逗号分隔）</span><UiInput required={draft.enabled} maxLength={9000} value={capabilities} onChange={event => setCapabilities(event.target.value)} /></label>
      <label className="admin-field"><span>可委派资源（如 household:42，逗号分隔）</span><UiInput maxLength={17000} value={resources} onChange={event => setResources(event.target.value)} /></label>
      {([['tasks:create', '允许委派创建任务'], ['tasks:respond', '允许委派回答人工输入']] as const).map(([scope, label]) => <label className="admin-field" key={scope}><span>{label}</span><UiInput type="checkbox" checked={draft.scopes.includes(scope)} onChange={event => setDraft({ ...draft, scopes: toggle(draft.scopes, scope, event.target.checked) })} /></label>)}
      <div className="admin-field"><span>可委派连接</span>{listedConnections.map(connection => <label key={connection.id}><UiInput type="checkbox" checked={draft.connectionIds.includes(connection.id)} disabled={!connection.enabled && !draft.connectionIds.includes(connection.id)} onChange={event => setDraft({ ...draft, connectionIds: toggle(draft.connectionIds, connection.id, event.target.checked) })} />{connection.id}{connection.enabled ? "" : "（不可用）"}</label>)}{!listedConnections.length && <span className="admin-muted">无连接授权</span>}</div>
    </WorkspaceFieldGroup>
    {draft.enabled && !draft.scopes.includes("tasks:create") && <p className="admin-footnote">启用委派策略必须允许创建任务，人工回答只能作为附加权限。</p>}
    {missingConnections.length > 0 && <p className="admin-footnote">已选连接不可用：{missingConnections.join("、")}。启用策略前请恢复连接或移除对应授权。</p>}
    {error && <WorkspaceState role="alert">{error}</WorkspaceState>}{saved && <WorkspaceState role="status">委派策略已保存。</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy || blocked || invalidEnabled}>保存委派策略</UiButton><UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy} onClick={reload}>重新加载委派策略（丢弃草稿）</UiButton></WorkspaceToolbar>
  </WorkspaceForm>;
}

function ConnectionEditor({ api, base, clientId, initial, connectors, catalogReady, reloadBusy, reload, done }: { api: AdminApi; base: string; clientId: string; initial: Connection | null; connectors: Connector[]; catalogReady: boolean; reloadBusy: boolean; reload: (id: string) => void; done: (connection: Connection) => void }) {
  const [draft, setDraft] = useState<Connection>(initial ?? { clientId, id: "", name: "", enabled: false, revision: 0, connectorRef: "", credentialRef: "", operations: [], resources: [] });
  const [resources, setResources] = useState(initial?.resources.join(",") ?? ""), [busy, setBusy] = useState(false), [blocked, setBlocked] = useState(false), [error, setError] = useState("");
  const active = useRef(true), pending = useRef(false);
  useEffect(() => { active.current = true; return () => { active.current = false; }; }, []);
  const connector = connectors.find(item => item.id === draft.connectorRef);
  const credentialAvailable = connector?.credentialRefs.includes(draft.credentialRef) ?? false;
  const operationsAvailable = draft.operations.length > 0 && draft.operations.every(operation => connector?.operations.includes(operation));
  const unavailable = !catalogReady || !connector || !credentialAvailable || !operationsAvailable;
  const invalid = (draft.enabled || draft.revision === 0) && unavailable;
  function changeConnector(id: string) { const selected = connectors.find(item => item.id === id); setDraft({ ...draft, connectorRef: id, credentialRef: selected?.credentialRefs[0] ?? "", operations: [] }); }
  async function save(event: FormEvent) {
    event.preventDefault(); if (busy || pending.current || blocked || invalid || reloadBusy) return;
    pending.current = true; setBusy(true); setError("");
    try {
      const value = await api<Connection>(`${base}/connections/${encodeURIComponent(draft.id)}`, { method: "PUT", body: JSON.stringify({ ...draft, resources: values(resources) }) });
      done(value);
    } catch (reason) { if (active.current) { setBlocked(conflict(reason) || unknownOutcome(reason)); setError(saveError(reason)); } }
    finally { pending.current = false; if (active.current) setBusy(false); }
  }
  const operations = [...new Set([...(connector?.operations ?? []), ...draft.operations])];
  return <WorkspaceForm onSubmit={event => void save(event)} aria-label="应用连接配置">
    <WorkspaceFieldGroup className="admin-field-grid" disabled={busy || blocked || reloadBusy}>
      <label className="admin-field"><span>连接 ID</span><UiInput required maxLength={64} pattern={"[a-z][a-z0-9_.\\-]*"} readOnly={draft.revision > 0} value={draft.id} onChange={event => setDraft({ ...draft, id: event.target.value })} /></label>
      <label className="admin-field"><span>连接名称</span><UiInput required maxLength={100} value={draft.name} onChange={event => setDraft({ ...draft, name: event.target.value })} /></label>
      <label className="admin-field"><span>预置连接器</span><UiSelect aria-label="预置连接器" required value={draft.connectorRef} onChange={event => changeConnector(event.target.value)}><option value="" disabled>请选择连接器</option>{draft.connectorRef && !connector && <option value={draft.connectorRef}>{draft.connectorRef}（不可用）</option>}{connectors.map(item => <option key={item.id} value={item.id}>{item.id}</option>)}</UiSelect></label>
      <label className="admin-field"><span>预置凭据引用</span><UiSelect aria-label="预置凭据引用" required value={draft.credentialRef} onChange={event => setDraft({ ...draft, credentialRef: event.target.value })}><option value="" disabled>请选择凭据引用</option>{draft.credentialRef && !credentialAvailable && <option value={draft.credentialRef}>{draft.credentialRef}（不可用）</option>}{connector?.credentialRefs.map(ref => <option key={ref} value={ref}>{ref}</option>)}</UiSelect></label>
      <div className="admin-field"><span>允许的只读操作</span>{operations.map(operation => <label key={operation}><UiInput type="checkbox" checked={draft.operations.includes(operation)} disabled={!connector?.operations.includes(operation) && !draft.operations.includes(operation)} onChange={event => setDraft({ ...draft, operations: toggle(draft.operations, operation, event.target.checked) })} />{operation}{connector?.operations.includes(operation) ? "" : "（不可用）"}</label>)}</div>
      <label className="admin-field"><span>连接资源范围（精确引用，逗号分隔）</span><UiInput maxLength={17000} value={resources} onChange={event => setResources(event.target.value)} /></label>
      <label className="admin-field"><span>允许使用此连接</span><UiInput type="checkbox" checked={draft.enabled} onChange={event => setDraft({ ...draft, enabled: event.target.checked })} /></label>
    </WorkspaceFieldGroup>
    {initial && unavailable && <p className="admin-footnote">连接器、凭据引用或操作已不可用。可关闭“允许使用此连接”并保存以停用，或选择有效配置。</p>}
    {error && <WorkspaceState role="alert">{error}</WorkspaceState>}
    <WorkspaceToolbar className="admin-row-actions"><UiButton intent="secondary" className="admin-button" disabled={busy || blocked || invalid || reloadBusy}>保存应用连接</UiButton>{draft.id && <UiButton intent="secondary" type="button" className="admin-button secondary" disabled={busy || reloadBusy} onClick={() => reload(draft.id)}>重新加载当前连接（丢弃草稿）</UiButton>}</WorkspaceToolbar>
  </WorkspaceForm>;
}
