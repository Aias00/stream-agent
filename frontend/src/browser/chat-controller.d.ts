export interface ChatRun {
  readonly id: string;
  readonly input?: string;
  readonly text?: string;
  readonly partial_text?: string;
  readonly error?: string;
  readonly status: string;
  readonly last_output_seq?: number;
}

export interface PendingCommand {
  readonly type: string;
  readonly command_id: string;
  readonly client_seq: number;
  readonly delivery?: 'never_sent' | 'sent';
  readonly text?: string;
  readonly run_id?: string;
  readonly generation_id?: string;
  readonly audio_bytes?: number;
}

export interface CommandRejection {
  readonly command_id: string;
  readonly code: string;
  readonly kind: 'input' | 'permission' | 'quota' | 'protocol';
  readonly expected: number;
  readonly epoch: string | number;
  readonly not_accepted: boolean;
}

export interface PendingAudio {
  readonly seq: number;
  readonly output_seq: number;
  readonly generation: string;
  readonly length: number;
}

export interface ChatState {
  readonly next_seq: number;
  readonly cursor: number;
  readonly pending: readonly PendingCommand[];
  readonly runs: readonly ChatRun[];
  readonly audio_pending: readonly PendingAudio[];
  readonly rejection: CommandRejection | null;
}

export interface ChatConfig {
  readonly capability_gaps_enabled?: boolean;
  readonly mode: string;
  readonly server_tts: boolean;
  readonly auth_required?: boolean;
  readonly user_login?: {readonly enabled: boolean;readonly externalJwt: boolean;readonly oidc?: boolean};
  readonly [key: string]: unknown;
}

export interface CapabilityGap {
  readonly text: string;
  readonly source: string;
  readonly reasonCode?: string;
  readonly sessionId?: string;
}

export interface ChatError {
  readonly routingRecovery?: CapabilityGap;
  readonly capabilityGap?: CapabilityGap;
  readonly id: number;
  readonly message: string;
}

export interface ConversationSummary {
  readonly id: string;
  readonly title: string;
  readonly updatedAt: number;
  readonly runCount: number;
  readonly pendingCount: number;
  readonly active: boolean;
  readonly status?: string;
}

export interface ChatSnapshot {
  /** Verified server identity summary. JWT credentials never enter snapshots. */
  readonly account: Readonly<{tenant: string;user: string;displayName: string;expiresAt: number;accountKey: string}> | null;
  readonly accountLocked: boolean;
  readonly accountEpoch: number;
  readonly accountLoggedOut: boolean;
  readonly logoutError?: string | null;
  readonly logoutPending?: boolean;
  readonly state: ChatState | null;
  readonly conversations: readonly ConversationSummary[];
  readonly switching: boolean;
  readonly routingSubmitting: boolean;
  readonly routingDraft: string | null;
  readonly status: string;
  readonly historyEnabled: boolean;
  readonly historyReadOnly: boolean;
  readonly historySyncing: boolean;
  readonly historyError: string | null;
  readonly hasMoreConversations: boolean;
  readonly hasMoreMessages: boolean;
  readonly config: ChatConfig;
  readonly errors: readonly ChatError[];
  readonly authPrompt: boolean;
  readonly authCancellable: boolean;
  readonly authRequired: boolean;
  readonly sessionId: string | null;
  readonly agentId: string;
  readonly agents: readonly {readonly id: string;readonly name: string}[];
  readonly connectionEpoch: string | number | null;
  readonly canRecord: boolean;
  readonly recording: boolean;
  readonly recordingStarting: boolean;
  readonly playbackEnabled: boolean;
  readonly ready: boolean;
  readonly halted: boolean;
  readonly connectionBlocked: boolean;
  readonly started: boolean;
  readonly stopped: boolean;
  readonly canResolveRejected: boolean;
  readonly canDiscardRejected: boolean;
}

export interface DetailSection<T> {
  readonly data: T | null;
  readonly error?: string;
}

export interface RunMetric {
  readonly run_id: string;
  readonly status: string;
  readonly trace_parent: string;
  /** Epoch milliseconds. Zero means the corresponding event has not occurred. */
  readonly created_at: number;
  readonly started_at: number;
  readonly first_output_at: number;
  readonly finished_at: number;
  readonly text_characters: number;
  readonly audio_bytes: number;
}

export interface TaskMetricGroup {
  readonly status: string;
  readonly tasks: number;
  readonly text_characters: number;
  readonly audio_bytes: number;
  readonly queue_ms: number;
  readonly started_tasks: number;
  readonly first_output_ms: number;
  readonly first_output_tasks: number;
  readonly execution_ms: number;
  readonly finished_tasks: number;
}

export interface SessionMetrics {
  readonly summary: {
    readonly since: number;
    readonly until: number;
    readonly groups: readonly TaskMetricGroup[];
    readonly tool_groups: readonly {readonly status: string; readonly calls: number}[];
    readonly source: string;
    readonly time_unit: string;
  };
  readonly runs: readonly RunMetric[];
}

export interface ModelUsage {
  readonly call_id: string;
  readonly kind: string;
  readonly estimated_input_tokens: number;
  readonly reserved_tokens: number;
  /** Null means the provider did not report actual usage; it is not zero. */
  readonly actual_input_tokens: number | null;
  readonly actual_output_tokens: number | null;
}

export interface KnowledgeProvenance {
  readonly chunk_id: string;
  readonly document_id: string;
  readonly score: number;
  readonly sha256: string;
}

export interface ContextProvenance {
  readonly agent_id?: string;
  readonly agent_revision?: number;
  readonly knowledge: readonly KnowledgeProvenance[];
  readonly memory: readonly {readonly memory_id: string; readonly version: number; readonly sha256: string}[];
  readonly strategy: string;
  readonly retrieval_policy: Readonly<{
    min_score?: number;
    min_coverage?: number;
    relative_score?: number;
    max_per_document?: number;
  }>;
  readonly top_k: number;
  readonly history_messages: number;
}

export interface RunContextAudit {
  readonly context_characters?: number;
  readonly created_at?: number;
  readonly provenance?: ContextProvenance;
  readonly model_usage: readonly ModelUsage[];
}

export interface RunToolCall {
  readonly call_id: string;
  readonly tool_name: string;
  readonly ordinal: number;
  readonly attempts: number;
  readonly status: string;
  readonly arguments_hash: string;
  readonly schema_hash: string;
  readonly result_json: string;
  readonly error_code: string;
  readonly created_at: number;
  readonly finished_at: number;
}

export interface RunStep {
  readonly step_key: string;
  readonly status: string;
  readonly started_at: number;
  readonly finished_at: number;
  readonly updated_at: number;
}

export interface RunDetails {
  readonly runId: string;
  readonly metrics: DetailSection<SessionMetrics>;
  readonly context: DetailSection<RunContextAudit>;
  readonly tools: DetailSection<readonly RunToolCall[]>;
  readonly steps: DetailSection<readonly RunStep[]>;
}

export class ChatController {
  tenantAdminRequest<T>(path: string, options?: RequestInit): Promise<T>;
  constructor();
  readonly subscribe: (listener: () => void) => () => void;
  readonly getSnapshot: () => ChatSnapshot;
  /** Returns an effect cleanup; immediate StrictMode reacquisition is supported. */
  attach(): () => void;
  /** Starts once without waiting for the entire connection lifetime. */
  start(): void;
  /** Terminal shutdown. Create a new controller for a later independent mount. */
  stop(): void;
  /** Clears loaded account state and waits for durable storage ownership to be released. */
  logoutAccount(options?: {broadcast?: boolean}): Promise<void>;
  dismissError(id: number): void;
  login(token: string, csrf?: string): Promise<void>;
  renewLogin(token: string, csrf: string, signal?: AbortSignal): Promise<void>;
  retryLogout(): Promise<unknown>;
  /** Cancels new-conversation or existing-session authentication; pending commands are preserved. */
  cancelLogin(): Promise<void>;
  newConversation(agentId?: string,options?:{automatic?:boolean}): Promise<void>;
  syncConversations(more?: boolean): Promise<void>;
  loadOlderMessages(): Promise<void>;
  refreshAgents(): Promise<void>;
  switchConversation(id: string): Promise<void>;
  renameConversation(id: string, title: string): Promise<void>;
  connect(options?: {refreshIdentity?: boolean}): Promise<void>;
  retryPending(options?: {refreshIdentity?: boolean}): Promise<void>;
  resolveRejected(text?: string): Promise<void>;
  enqueue(type: string, fields?: Record<string, unknown>): Promise<void>;
  retryRun(runId: string): Promise<void>;
  /** Caller cancellation, session switching, and shutdown cancel the batch. */
  createCapabilityGap(text:string,source:string,sessionId?:string):Promise<{gapId:string;status:string;occurrences:number}>;
  routeTask(text:string,options?:{signal?:AbortSignal;sessionId?:string}):Promise<{action:"NEW_TASK"|"CONTINUE_TASK"|"STOP_TASK"|"CLARIFY";agentId:string;runId:string;sessionId:string;question:string;source:string;reasonCode?:string;confidence:number;callId:string}>;
  accountTaskDetails(sessionId:string,runId:string,options?:{signal?:AbortSignal}):Promise<Record<string,{data?:any;error?:string}>>;
  accountTaskAction(sessionId:string,runId:string,action:"stop"|"retry"|"supplement",text?:string):Promise<void>;
  accountGoals(options?:{signal?:AbortSignal;cursor?:string}):Promise<{items:AccountGoal[];next_cursor:string}>;
  accountGoalState(id:string,revision:number,action:"END"|"STOP"|"REOPEN"):Promise<AccountGoal>;
  accountTasks(options?:{signal?:AbortSignal;cursor?:string;status?:string}):Promise<{items:{run_id:string;session_id:string;status:string;title:string;conversation_title:string;result_preview:string;agent_id:string;created_at:number;started_at:number;finished_at:number}[];next_cursor:string;scope:string}>;
  getRunRouting(runId:string, options?:{signal?:AbortSignal}):Promise<DetailSection<RunRouting>>;
  getRunDetails(runId: string, options?: {signal?: AbortSignal}): Promise<RunDetails>;
  submitRoutedText(text:string,target?:ManualTarget|null):Promise<void>;
  accountGapRecovery(id:string):Promise<GapRecovery>;
  accountGaps():Promise<{items:{gapId:string;status:string;source:string;requirementText:string|null;sessionId:string|null}[]}>;
  submitText(text: string): Promise<void>;
  enablePlayback(): Promise<void>;
  interrupt(sendCommand?: boolean): Promise<void>;
  toggleRecording(): Promise<void>;
  stopRecording(): Promise<void>;
}

export function createChatController(options?:{confirmAction?:(message:string)=>boolean|Promise<boolean>}): ChatController;

export interface RouteCall {
  call_id:string; execution_epoch:number; agent_id:string; route_id:string;
  provider_label:string; model_name:string; protocol:string; admitted_at:number;
  first_text_at:number; finished_at:number;
  state:"DISPATCHED"|"COMPLETED"|"FAILED"|"CANCELLED"|"UNKNOWN";
}
export interface RunRouting {run_id:string; calls:RouteCall[]; total:number; truncated:boolean; upstream_resolution:string;}

export interface AccountGoal {id:string;goal:string;status:string;stage:string;revision:number;session_id:string;deadline:number;attempts:{attempt_no:number;input_kind:string;run_id:string;status:string;retry_of_run?:string;created_at:number}[];usage:{calls:number;known_input_tokens:number;known_output_tokens:number;missing_calls:number};history:{action:string;reason:string;created_at:number}[];}

export interface ManualTarget {action:"NEW_TASK"|"CONTINUE_TASK"|"STOP_TASK"|"CURRENT";agentId?:string;sessionId?:string;runId?:string}
export interface GapRecovery {gapId:string;revision:number;status:string;requirementText:string|null;sessionId:string|null;usable:boolean;reasonCode:string;resolution:{agentId:string;agentRevision:number;requirements:{capability:string;modelBindingId:string;tools:string[]}}|null;choices:{id:string;name:string;revision:number;eligible:boolean}[]}
