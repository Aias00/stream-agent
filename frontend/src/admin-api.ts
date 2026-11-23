export interface AdminSession {
  authenticated: true;
  csrfToken: string;
  expiresAt: number | string;
  authenticationEnabled: boolean;
}

export interface AgentToolBinding { ref: string }
export function agentTools(agent: AgentConfiguration): AgentToolBinding[] {
  return agent.tools ?? (agent.allowedTools ?? []).map(name=>({ref:`${name}@1`}));
}
export function modelToolNames(agent: AgentConfiguration): string[] {
  return agentTools(agent).map(binding=>binding.ref.slice(0,binding.ref.lastIndexOf("@")));
}
export interface AgentConfiguration {
  id: string;
  revision: number;
  name: string;
  systemPrompt: string;
  providerBindingId?: string | null;
  /** Legacy provider/model pair reference. */
  modelBindingId?: string | null;
  enabled: boolean;
  contextMaxCharacters: number;
  historyTurns: number;
  ragTopK: number;
  maxInputTokens: number;
  maxOutputTokens: number;
  maxRunTokens: number;
  allowedTools?: string[];
  tools?: AgentToolBinding[];
  maxToolCalls: number;
  maxToolRetries: number;
  updatedAt: number;
  processors?: ProcessorPlan | null;
}

export type ProcessorKind = "CONTEXT" | "MODEL" | "TOOL_POLICY" | "RESULT";
export interface ProcessorBinding {
  kind: ProcessorKind;
  id: string;
  version: string;
  config: Record<string, unknown>;
}
export interface ProcessorPlan { bindings: ProcessorBinding[] }
export interface ExecutionProcessor {
  id: string;
  version: string;
  kind: ProcessorKind;
  description: string;
  configSchema: Record<string, unknown> | null;
}
export interface ProcessorCatalog {
  items: ExecutionProcessor[];
  nextCursor: string | null;
}
export interface AgentValidation {
  agentId: string;
  revision: number;
  processorPlanSha256: string | null;
  processorCount: number;
}

export interface Overview {
  authenticationEnabled: boolean;
  userLoginEnabled?: boolean;
  oidcConfigured?: boolean;
  organizationRequired?: boolean;
  provider: {
    mode: string;
    chatModel: string;
    asrModel: string;
    ttsModel: string;
    ttsEnabled: boolean;
    apiKeyConfigured: boolean;
  };
  deploymentTools: {
    enabled: boolean;
    allowWrites: boolean;
    allowed: string[];
  };
  counts: {
    tenants: number;
    users: number;
    sessions: number;
    activeRuns: number;
  };
  permissions: { id: string; label: string; description: string }[];
}

export interface Quota {
  maxActiveRuns: number;
  dailyTokens: number;
  monthlyTokens: number;
}

export interface TenantResources {
  maxConnections: number;
  maxRunningRuns: number;
}

export interface Organization {
  tenantId: string;
  revision: number;
  name: string;
  managed: boolean;
  enabled: boolean;
  updatedAt: number;
}
export interface OrganizationRole {
  id: string;
  revision: number;
  name: string;
  enabled: boolean;
  permissions: string[];
  allowedAgents: string[] | null;
  updatedAt: number;
}
export interface OrganizationMember {
  userId: string;
  revision: number;
  displayName: string;
  enabled: boolean;
  roleIds: string[];
  updatedAt: number;
}
export interface MemberPage {
  items: OrganizationMember[];
  hasMore: boolean;
  nextCursor: string;
}
export interface UserAccount {
  userId: string;
  loginName: string;
  displayName: string;
  enabled: boolean;
  hasPassword: boolean;
  passwordChangeRequired: boolean;
  revision: number;
  updatedAt: number;
}
export interface AccountPage {
  items: UserAccount[];
  hasMore: boolean;
  nextCursor: string;
}

export interface Tenant extends Quota {
  tenantId: string;
  blocked: boolean;
  userCount: number;
  sessionCount: number;
  activeRuns: number;
}

export interface UserPolicy {
  revision: number;
  permissions: string[] | null;
  allowedAgents: string[] | null;
  updated_at: number;
}

export interface TenantUser {
  userId: string;
  displayName: string;
  sessionCount: number;
  activeRuns: number;
  blocked: boolean;
  policy: UserPolicy;
  observedPermissions: string[];
}

export interface AuditEntry {
  auditId: string;
  actorId: string;
  tenantId: string;
  userId: string;
  action: string;
  details: Record<string, unknown>;
  createdAt: number;
}

export interface Page<T> {
  nextCursor?: string;
  items: T[];
  limit: number;
  offset: number;
  hasMore: boolean;
}

export class AdminApiError extends Error {
  constructor(
    public status: number,
    public code: string,
  ) {
    super(code);
    this.name = "AdminApiError";
  }
}

export class AdminConnectionError extends Error {
  constructor(public kind: "network" | "proxy_response" | "invalid_response", public status?: number, public ray?: string) {
    super(kind);
    this.name = "AdminConnectionError";
  }
}

export function adminError(error: unknown): string {
  if (error instanceof AdminConnectionError) {
    const reference = error.ray ? `（Cloudflare Ray: ${error.ray}）` : "";
    if (error.kind === "proxy_response") return `代理返回了非 JSON 响应（HTTP ${error.status}），请检查 Cloudflare 拦截或代理状态。${reference}`;
    if (error.kind === "invalid_response") return `管理服务响应格式异常，请刷新页面后重试。${reference}`;
    return "浏览器未能收到管理服务响应，请检查代理、VPN 或浏览器网络拦截后重试（network）。";
  }
  if (error instanceof AdminApiError) {
    const scheduleErrors: Record<string,string> = {
      REVIEW_EXISTING_CREDENTIAL_UNAVAILABLE: "现有业务执行凭据暂时不可用，请联系运维恢复配置后重试。",
      REVIEW_NATIVE_IDENTITY_DENIED: "执行身份与仓库配置不一致，重试未获准。",
      REVIEW_NATIVE_SCOPE_DENIED: "现有业务身份不具备此次执行权限。",
      REVIEW_NOT_TECHNICALLY_RETRYABLE: "当前事件不满足技术重试条件，请刷新核对状态。",
      REVIEW_EXPLICIT_RETRY_REQUIRED: "执行已阻塞，请填写原因并使用重试执行。",
      REVIEW_PREPARATION_RESUME_REQUIRED: "准备阶段已挂起，需要先恢复准备流程。",
      REVIEW_SUPERSEDED: "此事件已被更新证据替代，请打开最新事件。",
      REVIEW_DELIVERY_RECONCILIATION_REQUIRED: "存在未确认的投递结果，请先核实投递后再重试。",
      WORK_RETRY_OUTCOME_UNKNOWN: "上次执行的外部操作结果待核实，暂不能重试。",
      WORK_AWAITING_INPUT: "此任务仍有待处理的人工问题，请先回答。",
      IDEMPOTENCY_CONFLICT: "重试请求与先前提交的内容冲突，请核对原请求。",
      login_session_required: "业务登录已失效，请重新登录。",
      invalid_login_csrf: "业务请求校验失败，请刷新登录状态后重试。",
      invalid_login_origin: "业务请求来源校验失败，请使用配置的访问地址。",
      UNSUPPORTED_SCHEDULE_JOB: "此任务类型尚未由部署登记，请刷新可用任务。",
      UNSUPPORTED_SCHEDULE_SCHEMA: "此任务配置版本不受支持，请刷新页面后重试。",
      SCHEDULE_INPUT_INVALID: "任务输入不符合所选能力的输入定义，请检查 JSON 字段与取值。",
      SCHEDULE_JOB_NOT_AUTHORIZED: "此应用或业务范围当前未获授权使用所选任务。",
      SCHEDULE_AUTHORITY_REVOKED: "此任务的原有权限或部署登记已撤销。",
      SCHEDULE_IDENTITY_IMMUTABLE: "已有任务的类型和业务范围不可修改，请新建任务。",
      SCHEDULE_JOB_ALREADY_CONFIGURED: "所选业务任务已有周期配置，请编辑现有任务。",
      NEW_SCHEDULE_MUST_BE_DISABLED: "新任务须先暂停保存，再单独启用。",
    };
    if (scheduleErrors[error.code]) return scheduleErrors[error.code];
    if (error.status === 401) {
      if (error.code === "admin_session_expired") return "管理员会话已过期（HTTP 401），请重新登录 Stream Agent。";
      if (error.code === "admin_session_required") return "当前请求没有有效的管理员会话（HTTP 401），请重新登录 Stream Agent。";
      return "当前请求未通过身份验证（HTTP 401），请重试或重新验证管理员会话。";
    }
    if ((error.code === "repository_mapping_required" || error.code === "REVIEW_REPOSITORY_ACCESS_DENIED")) return "当前账号没有该仓库的业务权限。";
    if (error.code === "secure_admin_transport_required")
      return "管理后台要求 HTTPS 连接，请通过部署配置的 HTTPS 地址访问。";
    if (error.code === "invalid_admin_origin")
      return "访问地址与管理后台部署地址不一致，请使用管理员配置的地址访问。";
    if (error.code === "invalid_admin_csrf")
      return "管理请求校验失败（HTTP 403）。请刷新身份状态后重试；当前编辑会保留。";
    if (error.code === "HTTPS_REQUIRED") return "此接口要求安全访问，请使用 HTTPS 或管理员已配置的安全登录地址。";
    if (error.status === 403) return "当前账号无权使用此功能或访问此资源（HTTP 403）。请检查管理角色和应用访问范围后重试。";
    if (error.code === "user_authentication_disabled")
      return "请先在部署配置中启用用户身份认证。";
    if (error.code === "invitation_unavailable") return "当前账号状态不允许生成邀请，请重新加载并核对成员、密码或企业身份绑定。";
    if (error.code === "invitation_limit") return "该租户未到期邀请已达上限，请先撤销不需要的邀请。";
    if (error.status === 409)
      return "配置已被其他管理员修改。你的修改仍保留，请重新加载后核对再保存。";
    if (error.status === 429) return "操作过于频繁，请稍后重试。";
    if (error.status === 400) return "输入不符合要求，请检查各字段后重试。";
    if (error.status === 404) return "未找到该记录，或管理 API 尚未启用。";
    if (error.status === 503) return "服务暂时不可用，请稍后重试。";
    return `请求失败（${error.status}），请稍后重试。`;
  }
  return "无法连接管理服务，请检查网络后重试。";
}

export function createAdminApi(csrfToken = "", onExpired?: () => void, basePath = "/api/admin/console") {
  return async function request<T>(
    path: string,
    options: RequestInit = {},
  ): Promise<T> {
    const headers = new Headers(options.headers);
    headers.set("Accept", "application/json");
    const method = options.method || "GET";
    if (options.body) headers.set("Content-Type", "application/json");
    if (method !== "GET" && method !== "HEAD" && csrfToken)
      headers.set("X-CSRF-Token", csrfToken);
    let response: Response;
    try {
      response = await fetch(`${basePath}${path}`, {
        ...options,
        headers,
        credentials: "same-origin",
        cache: "no-store",
      });
    } catch (error) {
      if (options.signal?.aborted) throw error;
      throw new AdminConnectionError("network");
    }
    const rawRay = response.headers.get("cf-ray");
    const ray = rawRay && /^[a-zA-Z0-9-]{1,80}$/.test(rawRay) ? rawRay : undefined;
    if (response.status === 204) return undefined as T;
    let body: unknown;
    try { body = await response.json(); }
    catch {
      throw new AdminConnectionError(response.ok ? "invalid_response" : "proxy_response", response.status, ray);
    }
    if (!response.ok) {
      const problem = body as { error?: string; code?: string } | null;
      const code = problem && typeof problem === "object" ? problem.code || problem.error : undefined;
      const normalizedCode = typeof code === "string" ? code : "request_failed";
      // Only the server's explicit admin-session failures invalidate the console identity.
      if (response.status === 401 && onExpired && ["admin_session_required", "admin_session_expired"].includes(normalizedCode)) onExpired();
      throw new AdminApiError(response.status, normalizedCode);
    }
    return body as T;
  };
}

export type AdminApi = ReturnType<typeof createAdminApi>;
export const tenantPath = (tenant: string) =>
  `/tenants/${encodeURIComponent(tenant)}`;
export const userPath = (tenant: string, user: string) =>
  `${tenantPath(tenant)}/users/${encodeURIComponent(user)}`;


function adminSession(value: AdminSession): AdminSession {
  if (!value || value.authenticated !== true || typeof value.csrfToken !== "string" || !value.csrfToken
      || !["number", "string"].includes(typeof value.expiresAt)) throw new AdminConnectionError("invalid_response");
  return value;
}

/** Reconcile a lost login response without resending the credential-bearing POST. */
export async function loginAdmin(key: string): Promise<AdminSession> {
  const api = createAdminApi();
  try {
    return adminSession(await api<AdminSession>("/login", {method: "POST", body: JSON.stringify({key})}));
  } catch (error) {
    if (!(error instanceof AdminConnectionError)) throw error;
    try { return adminSession(await api<AdminSession>("/session")); }
    catch { throw error; }
  }
}

export type ScheduleUnknownPolicy = "BLOCK" | "ADVANCE";
export interface ApplicationSchedule {
  schedule_id: string; revision: number; job_key: string; business_tenant: string;
  business_subject: string; enabled: boolean; interval_seconds: number; next_run_at: number;
  active_run: string | null; failures: number; on_unknown: ScheduleUnknownPolicy;
  schedule_type: "FIXED_INTERVAL" | "CRON"; cron_expression: string | null; timezone: string;
  job_type?: string; job_schema_version?: number; job_input_json?: string | null;
}
export interface ApplicationScheduleRun {
  run_id: string; status: string; code: string | null; created_at: number;
  finished_at: number; completed_late_at: number;
}
export interface ApplicationScheduleJob {
  job_key: string; job_type: string; schema_version: number; label: string;
  business_tenant: string; business_subject: string; input_schema: Record<string, unknown>;
  capability_id?: string; capability_version?: string;
  /** Older PR clients retain the original repository field. */
  repository?: string;
}
export interface ApplicationScheduleConfiguration {
  revision: number; jobKey: string; businessTenant: string; businessSubject: string;
  enabled: boolean; scheduleType: "FIXED_INTERVAL" | "CRON"; intervalSeconds: number;
  cronExpression: string | null; timezone: string; onUnknown: ScheduleUnknownPolicy;
  jobType?: string; schemaVersion?: number; input?: Record<string, unknown>;
}
