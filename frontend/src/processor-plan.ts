import { agentTools } from "./admin-api";
import type { AgentConfiguration, ExecutionProcessor, ProcessorBinding, ProcessorKind } from "./admin-api";

export const processorKinds: Record<ProcessorKind, string> = {
  CONTEXT: "上下文补充", MODEL: "模型输出", TOOL_POLICY: "工具约束", RESULT: "结果验收",
};
export const processorKey = (value: { id: string; version: string }) => `${value.id}@${value.version}`;
export function processorAvailable(binding: ProcessorBinding, catalog: ExecutionProcessor[]): boolean {
  return catalog.some(item => processorKey(item) === processorKey(binding) && item.kind === binding.kind);
}
export function defaultProcessorConfig(item: ExecutionProcessor): Record<string, unknown> {
  switch (processorKey(item)) {
    case "context.static@1": return { text: "" };
    case "model.output-limit@1": return { max_characters: 16000 };
    case "tool.deny@1": return { tools: [] };
    case "result.required-fields@1": return { fields: ["answer"] };
    default: return {};
  }
}
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (value && typeof value === "object") return `{${Object.entries(value).filter(([,item]) => item !== undefined).sort(([a],[b]) => a.localeCompare(b)).map(([key,item]) => `${JSON.stringify(key)}:${canonical(item)}`).join(",")}}`;
  return JSON.stringify(value);
}
/** A missing processor must not prevent an administrator from disabling an otherwise unchanged Agent. */
export function onlyDisablesAgent(draft: AgentConfiguration, previous: AgentConfiguration | null): boolean {
  if (!previous?.enabled || draft.enabled) return false;
  const policy = (value: AgentConfiguration) => ({ ...value, enabled: undefined, updatedAt: undefined, allowedTools: undefined, tools: agentTools(value), processors: value.processors ?? null });
  return canonical(policy(draft)) === canonical(policy(previous));
}
