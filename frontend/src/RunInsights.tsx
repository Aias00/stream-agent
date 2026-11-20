import {WorkspaceList, WorkspaceSection, WorkspaceState} from './WorkspaceContent';
import {WorkspacePageHeader} from './WorkspacePageHeader';
import {UiButton} from "./ui";
import { useEffect, useState, type ReactNode } from "react";
import {
  Activity,
  Coins,
  Database,
  LoaderCircle,
  RotateCcw,
  Wrench,
} from "./icons";
import type {
  ChatController,
  ChatRun,
  DetailSection,
  ModelUsage,
  RunDetails,
} from "/chat-controller.js";

const stages: Record<string, string> = {
  ASR: "语音识别",
  RAG: "知识召回",
  MEMORY: "记忆检索",
  LLM: "LLM 生成",
  TOOLS: "工具执行",
  TTS: "语音合成",
};
const states: Record<string, string> = {
  RUNNING: "进行中",
  COMPLETED: "已完成",
  FAILED: "执行失败",
  CANCELLED: "已停止",
  STARTED: "进行中",
  UNKNOWN: "结果待核对",
};
const number = (value: number) => value.toLocaleString("zh-CN");
const duration = (milliseconds: number) =>
  milliseconds < 1000
    ? `${milliseconds} ms`
    : `${(milliseconds / 1000).toFixed(1)} s`;

function ActualTokens({
  rows,
  field,
}: {
  rows: readonly ModelUsage[];
  field: "actual_input_tokens" | "actual_output_tokens";
}) {
  const known = rows.filter((row) => typeof row[field] === "number");
  if (!known.length) return <>未上报</>;
  const total = known.reduce((sum, row) => sum + (row[field] as number), 0);
  return (
    <>
      {number(total)}
      {known.length !== rows.length && <small>（部分记录）</small>}
    </>
  );
}

function SectionData<T>({
  section,
  loading,
  children,
}: {
  section?: DetailSection<T>;
  loading: boolean;
  children: (data: T) => ReactNode;
}) {
  if (section?.error)
    return (
      <WorkspaceState className="insight-empty" role="status">
        {section.error}
      </WorkspaceState>
    );
  if (!section || section.data === null)
    return (
      <p className="insight-empty">{loading ? "正在读取…" : "暂无可用数据"}</p>
    );
  return children(section.data);
}

export function RunInsights({
  controller,
  run,
  ready,
  mode,
}: {
  controller: ChatController;
  run: ChatRun;
  ready: boolean;
  mode: string;
}) {
  const [result, setResult] = useState<RunDetails>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [refresh, setRefresh] = useState(0);
  const running = ["CREATED", "RUNNING"].includes(run.status);
  const details = result?.runId === run.id ? result : undefined;
  useEffect(() => {
    if (!ready) {
      setLoading(false);
      return;
    }
    const request = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const load = async () => {
      setLoading(true);
      setError("");
      try {
        const next = await controller.getRunDetails(run.id, {
          signal: request.signal,
        });
        if (!request.signal.aborted) setResult(next);
      } catch (reason) {
        if (!request.signal.aborted)
          setError(reason instanceof Error ? reason.message : "详情暂时不可用");
      } finally {
        if (!request.signal.aborted) {
          setLoading(false);
          if (running) timer = setTimeout(load, 2500);
        }
      }
    };
    void load();
    return () => {
      request.abort();
      clearTimeout(timer);
    };
  }, [controller, run.id, run.status, ready, refresh, running]);
  const metric = details?.metrics.data?.runs.find(
    (value) => value.run_id === run.id,
  );
  return (
    <WorkspaceSection
      className="run-insights"
      aria-label="执行详情"
      data-testid="run-insights"
    >
      <div className="insights-header">
        <span>执行详情</span>
        <UiButton intent="ghost"
          className="icon-button"
          aria-label="刷新任务详情"
          disabled={!ready || loading}
          onClick={() => setRefresh((value) => value + 1)}
        >
          {loading ? (
            <LoaderCircle size={14} className="spin" />
          ) : (
            <RotateCcw size={14} />
          )}
        </UiButton>
      </div>
      {!ready && (
        <WorkspaceState className="insight-empty" role="status">
          连接恢复后可刷新详情，已读取的数据仍保留。
        </WorkspaceState>
      )}
      {error && (
        <WorkspaceState className="insight-empty" role="status">
          {error}
        </WorkspaceState>
      )}
      <WorkspaceSection className="insight-section" aria-label="执行步骤">
        <WorkspacePageHeader compact level={3} title={<>
          <Activity size={14} />
          执行步骤
         </>}/>
        <SectionData section={details?.steps} loading={loading}>
          {(steps) =>
            steps.length ? (
              <WorkspaceList ordered className="step-list">
                {steps.map((step) => (
                  <li key={step.step_key}>
                    <span
                      className={`step-point ${step.status.toLowerCase()}`}
                    />
                    <div>
                      <strong>{stages[step.step_key] || step.step_key}</strong>
                      <span>{states[step.status] || step.status}</span>
                    </div>
                    {step.finished_at >= step.started_at &&
                      step.started_at > 0 && (
                        <small>
                          {duration(step.finished_at - step.started_at)}
                        </small>
                      )}
                  </li>
                ))}
              </WorkspaceList>
            ) : (
              <p className="insight-empty">任务尚未记录执行步骤</p>
            )
          }
        </SectionData>
        {metric && (
          <div className="execution-timing">
            {metric.started_at > 0 && (
              <span>
                排队{" "}
                {duration(Math.max(0, metric.started_at - metric.created_at))}
              </span>
            )}
            {metric.first_output_at > 0 && metric.started_at > 0 && (
              <span>
                首个输出{" "}
                {duration(
                  Math.max(0, metric.first_output_at - metric.started_at),
                )}
              </span>
            )}
          </div>
        )}
        {details?.metrics.error && (
          <WorkspaceState className="insight-empty" role="status">
            {details.metrics.error}
          </WorkspaceState>
        )}
      </WorkspaceSection>
      <WorkspaceSection className="insight-section" aria-label="Token 用量">
        <WorkspacePageHeader compact level={3} title={<>
          <Coins size={14} />
          Token 用量
         </>}/>
        <SectionData section={details?.context} loading={loading}>
          {(context) => (
            <>
              <dl className="usage-values">
                <div>
                  <dt>输入 Token</dt>
                  <dd data-testid="actual-input-tokens">
                    <ActualTokens
                      rows={context.model_usage}
                      field="actual_input_tokens"
                    />
                  </dd>
                </div>
                <div>
                  <dt>输出 Token</dt>
                  <dd data-testid="actual-output-tokens">
                    <ActualTokens
                      rows={context.model_usage}
                      field="actual_output_tokens"
                    />
                  </dd>
                </div>
              </dl>
              {context.model_usage.length > 0 ? (
                <>
                  <dl className="usage-secondary">
                    <div>
                      <dt>预算预留</dt>
                      <dd>
                        {number(
                          context.model_usage.reduce(
                            (sum, row) => sum + row.reserved_tokens,
                            0,
                          ),
                        )}
                      </dd>
                    </div>
                    <div>
                      <dt>输入估算</dt>
                      <dd>
                        {number(
                          context.model_usage.reduce(
                            (sum, row) => sum + row.estimated_input_tokens,
                            0,
                          ),
                        )}
                      </dd>
                    </div>
                  </dl>
                  <p className="insight-note">
                    实际用量来自供应商。预留与估算用于预算控制，不代表账单消耗。
                  </p>
                </>
              ) : (
                <p className="insight-note">
                  {mode === "fake"
                    ? "模拟模式不产生供应商 Token 用量。"
                    : "本任务暂无模型用量记录。"}
                </p>
              )}
            </>
          )}
        </SectionData>
      </WorkspaceSection>
      <WorkspaceSection className="insight-section" aria-label="工具调用">
        <WorkspacePageHeader compact level={3} title={<>
          <Wrench size={14} />
          工具调用
         </>}/>
        <SectionData section={details?.tools} loading={loading}>
          {(tools) =>
            tools.length ? (
              <div className="tool-calls">
                {tools.map((tool) => (
                  <div className="tool-call" key={tool.call_id}>
                    <div>
                      <strong>{tool.tool_name}</strong>
                      <span>{states[tool.status] || tool.status}</span>
                    </div>
                    <p>
                      尝试 {tool.attempts} 次
                      {tool.finished_at >= tool.created_at &&
                      tool.finished_at > 0
                        ? ` · ${duration(tool.finished_at - tool.created_at)}`
                        : ""}
                    </p>
                    {tool.status === "UNKNOWN" && (
                      <p className="tool-uncertain">
                        结果尚未确认，请先核对工具执行结果。
                      </p>
                    )}
                    {tool.result_json && (
                      <details>
                        <summary>查看结果</summary>
                        <pre>{tool.result_json}</pre>
                      </details>
                    )}
                  </div>
                ))}
              </div>
            ) : (
              <p className="insight-empty">本次没有工具调用</p>
            )
          }
        </SectionData>
      </WorkspaceSection>
      <WorkspaceSection className="insight-section" aria-label="召回来源">
        <WorkspacePageHeader compact level={3} title={<>
          <Database size={14} />
          召回来源
         </>}/>
        <SectionData section={details?.context} loading={loading}>
          {(context) => (
            <>
              {context.provenance?.knowledge.length ? (
                <WorkspaceList className="source-list">
                  {context.provenance.knowledge.map((source) => (
                    <li key={source.chunk_id}>
                      <strong title={source.document_id}>
                        文档 {source.document_id.slice(0, 8)}
                      </strong>
                      <span title={source.chunk_id}>
                        片段 {source.chunk_id.slice(0, 8)} · 得分{" "}
                        {source.score.toFixed(3)}
                      </span>
                    </li>
                  ))}
                </WorkspaceList>
              ) : (
                <p className="insight-empty">本次未引用知识来源</p>
              )}
              {typeof context.context_characters === "number" && (
                <p className="insight-note">
                  上下文 {number(context.context_characters)} 字符 · 引用记忆{" "}
                  {context.provenance?.memory.length || 0} 条
                </p>
              )}
              {Boolean(context.provenance?.knowledge.length) && (
                <p className="insight-note">
                  BM25 分数用于匹配排序，不是召回精度百分比。
                </p>
              )}
            </>
          )}
        </SectionData>
      </WorkspaceSection>
    </WorkspaceSection>
  );
}
