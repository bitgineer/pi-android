/**
 * 宿主持有的状态快照，以及「变了就推」。
 *
 * 与 RPC 的分界线：RPC 让 App 反复 `get_xxx` 自己拼视图；这里宿主拼好**一份完整视图**，
 * 变了就推 `state` 事件，变更类命令的应答里也带最新 `state`，App 的 UI 直接吃它，
 * 不自己攒字段、不来回问。（这条思路来自分支上的另一次评审：「宿主只是把命令 1:1 换个信封转发，
 * 就是换了个名字的 RPC」——是对的。）
 *
 * 快照只放「会随会话变化的小数据」；消息历史不在其中（`session.messages` / `messages:true` 才给），
 * 因为它大、而且 App 靠 `agent` 事件流增量维护。
 */

/** 会改变快照的 agent 事件；其余事件只转发，不触发推送。 */
export const STATE_EVENTS = new Set([
  "agent_start", "agent_end", "agent_settled", "turn_end", "message_end", "tool_execution_end",
  "thinking_level_changed", "session_info_changed", "queue_update",
  "compaction_start", "compaction_end", "auto_retry_start", "auto_retry_end",
]);

const PUSH_DEBOUNCE_MS = 100;

/** Built-in tools that the Android UI renders with dedicated native cards unless an extension overrides them. */
const NATIVE_TOOL_NAMES = ["read", "write", "edit", "grep", "find", "ls", "bash", "powershell", "codemode"];

function detectOverriddenNativeTools(s) {
  const runner = s.extensionRunner;
  if (!runner) return [];
  const overridden = [];
  for (const name of NATIVE_TOOL_NAMES) {
    const extToolDef = runner.getToolDefinition?.(name);
    if (extToolDef && (typeof extToolDef.renderCall === "function" || typeof extToolDef.renderResult === "function")) {
      overridden.push(name);
      continue;
    }
    if (typeof runner.resolveToolRenderers === "function") {
      const baseDef = s.getToolDefinition?.(name);
      try {
        const resolved = runner.resolveToolRenderers(name, () => baseDef);
        if (resolved && resolved !== baseDef && (typeof resolved.renderCall === "function" || typeof resolved.renderResult === "function")) {
          overridden.push(name);
        }
      } catch {
        // Ignore buggy extension resolver when building the state snapshot.
      }
    }
  }
  return overridden;
}

function serializeModel(m) {
  if (!m) return null;
  return {
    provider: m.provider,
    id: m.id,
    name: m.name ?? null,
    api: m.api ?? null,
    baseUrl: m.baseUrl ?? null,
    reasoning: m.reasoning ?? null,
    input: Array.isArray(m.input) ? m.input : null,
    inputLimits: m.inputLimits ?? null,
    cost: m.cost ?? null,
    contextWindow: typeof m.contextWindow === "number" ? m.contextWindow : null,
    maxTokens: typeof m.maxTokens === "number" ? m.maxTokens : null,
    label: typeof m.label === "string" ? m.label : null,
    rank: typeof m.rank === "number" ? m.rank : null,
  };
}

function finiteNum(value) {
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

function safeAddUsage(totals, usage) {
  if (!usage || typeof usage !== "object") return;
  totals.input += finiteNum(usage.input);
  totals.output += finiteNum(usage.output);
  totals.cacheRead += finiteNum(usage.cacheRead);
  totals.cacheWrite += finiteNum(usage.cacheWrite);
  const cost = usage.cost;
  if (typeof cost === "number") {
    totals.cost += finiteNum(cost);
  } else if (cost && typeof cost === "object") {
    totals.cost += finiteNum(cost.total);
  }
}

export function safeContextUsage(s) {
  try {
    return typeof s.getContextUsage === "function" ? (s.getContextUsage() ?? null) : null;
  } catch {
    return null;
  }
}

/**
 * Compute SessionStats aligned with Pi SDK (`AgentSession.getSessionStats()`), falling back to a
 * defensive scan if an extension or legacy JSONL entry carries a malformed `usage` / `usage.cost`
 * record (SDK's `addUsageToTotals` accesses `usage.cost.total` without null checks).
 */
export function safeSessionStats(s) {
  try {
    const stats = s.getSessionStats();
    if (stats && typeof stats === "object" && stats.tokens && typeof stats.tokens === "object") {
      return stats;
    }
  } catch {
    // Fall through to defensive entry scan below.
  }

  let userMessages = 0;
  let assistantMessages = 0;
  let toolResults = 0;
  let totalMessages = 0;
  let toolCalls = 0;
  const usageTotals = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, cost: 0 };

  let entries = [];
  try {
    const raw = s.sessionManager?.getEntries?.();
    if (Array.isArray(raw)) entries = raw;
  } catch {
    entries = [];
  }

  for (const entry of entries) {
    if (!entry || typeof entry !== "object") continue;
    if (entry.type === "usage") {
      safeAddUsage(usageTotals, entry.usage);
    } else if ((entry.type === "branch_summary" || entry.type === "compaction") && entry.usage) {
      safeAddUsage(usageTotals, entry.usage);
    }
    if (entry.type !== "message") continue;
    const message = entry.message;
    if (!message || typeof message !== "object") continue;
    totalMessages++;
    if (message.role === "user") {
      userMessages++;
    } else if (message.role === "toolResult") {
      toolResults++;
      if (message.usage) safeAddUsage(usageTotals, message.usage);
    } else if (message.role === "assistant") {
      assistantMessages++;
      if (Array.isArray(message.content)) {
        for (const block of message.content) {
          if (block && typeof block === "object" && block.type === "toolCall") toolCalls++;
        }
      }
      safeAddUsage(usageTotals, message.usage);
    }
  }

  return {
    sessionFile: s.sessionFile,
    sessionId: s.sessionId,
    userMessages,
    assistantMessages,
    toolCalls,
    toolResults,
    totalMessages,
    tokens: {
      input: usageTotals.input,
      output: usageTotals.output,
      cacheRead: usageTotals.cacheRead,
      cacheWrite: usageTotals.cacheWrite,
      total: usageTotals.input + usageTotals.output + usageTotals.cacheRead + usageTotals.cacheWrite,
    },
    cost: usageTotals.cost,
    contextUsage: safeContextUsage(s),
  };
}

export function snapshotOf(controller, { messages = false } = {}) {
  const s = controller.requireSession();
  const stats = safeSessionStats(s);
  let availableThinkingLevels = [];
  try {
    if (typeof s.getAvailableThinkingLevels === "function") {
      const levels = s.getAvailableThinkingLevels();
      if (Array.isArray(levels)) availableThinkingLevels = levels;
    }
  } catch {
    availableThinkingLevels = [];
  }
  let supportsThinking = false;
  try {
    supportsThinking = typeof s.supportsThinking === "function" ? Boolean(s.supportsThinking()) : false;
  } catch {
    supportsThinking = false;
  }
  let activeTools = [];
  try {
    const names = s.getActiveToolNames?.();
    if (Array.isArray(names)) activeTools = names;
  } catch {
    activeTools = [];
  }
  const billingLabel = computeBillingLabel(controller, s);
  return {
    epoch: controller.hub.epoch,
    seq: controller.hub.seq,
    cwd: controller.cwd,
    agentDir: controller.cfg.agentDir,
    sessionId: s.sessionId,
    sessionFile: s.sessionFile ?? null,
    sessionName: s.sessionName ?? null,
    model: serializeModel(s.model),
    thinkingLevel: s.thinkingLevel,
    availableThinkingLevels,
    supportsThinking,
    // 虚拟模型下，最近一次成功响应实际落到的物理模型（没有虚拟选择时为 null）。
    routedModel: s.routedModel ? { provider: s.routedModel.model.provider, id: s.routedModel.model.id, thinkingLevel: s.routedModel.thinkingLevel ?? null } : null,
    scopedModelCount: Array.isArray(s.scopedModels) ? s.scopedModels.length : 0,
    isStreaming: s.isStreaming,
    isCompacting: s.isCompacting,
    isRetrying: Boolean(s.isRetrying),
    retryAttempt: typeof s.retryAttempt === "number" ? s.retryAttempt : 0,
    isBashRunning: Boolean(s.isBashRunning),
    steeringMode: s.steeringMode,
    followUpMode: s.followUpMode,
    autoCompactionEnabled: s.autoCompactionEnabled,
    autoRetryEnabled: Boolean(s.autoRetryEnabled),
    pendingMessageCount: s.pendingMessageCount,
    tools: { active: activeTools },
    contextUsage: safeContextUsage(s),
    tokens: stats.tokens,
    cost: stats.cost,
    billingLabel,
    messageCounts: {
      user: stats.userMessages,
      assistant: stats.assistantMessages,
      tools: stats.toolCalls,
      toolResults: stats.toolResults ?? 0,
      total: stats.totalMessages,
    },
    extensions: {
      bound: controller.extensionsBound,
      overriddenNativeTools: detectOverriddenNativeTools(s),
    },
    ...(messages ? { messages: s.messages } : {}),
  };
}

/** 对齐 Pi 1.11.0 `core/billing.ts#getBillingLabel(session)`：返回当前所选模型的 `(sub)` / `(payg)` / null。 */
function computeBillingLabel(controller, s) {
  const model = s.model;
  if (!model) return null;
  if (model.api === "pi-messages") {
    const r = controller.radiusCreditPool;
    if (r && r.sessionId === s.sessionId && r.provider === model.provider && r.modelId === model.id) {
      if (r.pool === "plan") return "(sub)";
      if (r.pool === "payg") return "(payg)";
    }
  }
  if (model.provider === "kimi-coding") return "(sub)";
  try {
    if (s.modelRuntime?.isUsingSubscription?.(model.provider)) return "(sub)";
  } catch {
    // ignore
  }
  return null;
}

/** 变更类命令的应答：原有返回值 + 最新状态，App 不必再追问一次。 */
export function withState(controller, data) {
  return { ...(data && typeof data === "object" ? data : {}), state: snapshotOf(controller) };
}

/** 合并一批事件，100 ms 推一次，避免每个 token 都推。 */
export function createStatePusher(controller) {
  let timer = null;
  return function pushState(reason) {
    if (timer || !controller.session) return;
    timer = setTimeout(() => {
      timer = null;
      if (!controller.session) return;
      try {
        controller.hub.emit("state", { reason, state: snapshotOf(controller) });
      } catch (error) {
        controller.hub.emit("host.log", { level: "warn", message: `state push failed: ${error?.message ?? error}` });
      }
    }, PUSH_DEBOUNCE_MS);
  };
}
