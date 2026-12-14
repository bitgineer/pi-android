/**
 * 会话命令：对话控制、会话树、会话替换、维护操作。
 * 语义逐条对照 pi 的 `modes/rpc/rpc-mode.js`（1.6.0），差异处有注释。
 */

import { existsSync, statSync, unlinkSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { join, resolve } from "node:path";
import { DEFERRED } from "./registry.mjs";
import { ERR, HostError, bad, bool, optStr, str } from "../protocol.mjs";
import { safeSessionStats, snapshotOf, withState } from "../state.mjs";
import { isInsideDir } from "./resourcefiles.mjs";

function rethrowSessionCwdError(error) {
  if (error?.name === "MissingSessionCwdError") {
    throw new HostError(ERR.CWD_MISSING, String(error.message ?? error), { issue: error.issue ?? null });
  }
  throw error;
}

function checkedCwd(cwd) {
  const abs = resolve(cwd);
  if (!existsSync(abs) || !statSync(abs).isDirectory()) throw bad(`工作目录不存在：${cwd}`);
  return abs;
}

/**
 * 在会话目录里给一个**还不存在**的新会话文件挑个路径（平铺目录，文件名规则同 SDK：`<ISO>_<id>.jsonl`）。
 * 不写任何东西：`SessionManager.open(不存在的路径, dir, cwdOverride)` 会按 `--session <path>` 的语义开一个
 * 新会话（头里的 cwd = cwdOverride），**直到第一条 assistant 消息才落盘**（`_persist` 的 `flushed` 规则）——
 * 和 pi 自己的新会话一样，用户没发过话就不会留下文件。
 */
function plannedSessionFile(controller) {
  const dir = controller.sessionDir;
  const timestamp = new Date().toISOString().replace(/[:.]/g, "-");
  return join(dir, `${timestamp}_${randomUUID()}.jsonl`);
}

/**
 * 校验对话消息参数：允许纯图片消息（`message === ""` 且 `images` 非空数组），
 * 严格对齐官方 Pi SDK (`AgentSession.prompt/steer/followUp`) 与多模态提供商层；
 * 文本与图片皆为空时仍按 `BAD_ARGS` 拒绝。
 */
function promptMessage(args) {
  const value = args?.message;
  if (typeof value !== "string") throw bad("参数 message 必须是字符串");
  const hasImages = Array.isArray(args?.images) && args.images.length > 0;
  if (value === "" && !hasImages) throw bad("缺少字符串参数 message");
  return value;
}


function truncateStr(value, maxChars) {
  if (typeof value !== "string") return "";
  return value.length > maxChars ? value.slice(0, maxChars) : value;
}

function compactTreeContent(content, maxTextChars) {
  if (typeof content === "string") return truncateStr(content, maxTextChars);
  if (!Array.isArray(content)) return [];
  const out = [];
  let remaining = maxTextChars;
  for (const block of content) {
    if (!block || typeof block !== "object") continue;
    if (block.type === "text" && typeof block.text === "string" && remaining > 0) {
      const text = block.text.length > remaining ? block.text.slice(0, remaining) : block.text;
      out.push({ type: "text", text });
      remaining -= text.length;
    }
  }
  return out;
}

function compactToolArgs(name, args) {
  if (!args || typeof args !== "object" || Array.isArray(args)) return undefined;
  if (name === "read" || name === "write" || name === "edit") {
    const out = {};
    if (args.path !== undefined) out.path = truncateStr(String(args.path), 256);
    if (args.file_path !== undefined) out.file_path = truncateStr(String(args.file_path), 256);
    if (args.offset !== undefined) out.offset = args.offset;
    if (args.limit !== undefined) out.limit = args.limit;
    return out;
  }
  if (name === "bash") {
    return args.command !== undefined ? { command: truncateStr(String(args.command), 256) } : {};
  }
  if (name === "grep" || name === "find" || name === "ls") {
    const out = {};
    if (args.pattern !== undefined) out.pattern = truncateStr(String(args.pattern), 256);
    if (args.path !== undefined) out.path = truncateStr(String(args.path), 256);
    return out;
  }
  try {
    const raw = JSON.stringify(args);
    if (raw.length <= 256) return args;
  } catch {
    // fall through to compact shallow preview
  }
  const out = {};
  let count = 0;
  for (const [k, v] of Object.entries(args)) {
    if (count >= 4) break;
    if (typeof v === "string") out[k] = truncateStr(v, 80);
    else if (typeof v === "number" || typeof v === "boolean" || v === null) out[k] = v;
    else out[k] = Array.isArray(v) ? `[${v.length}]` : "{...}";
    count++;
  }
  return out;
}

function compactAssistantContent(content) {
  if (typeof content === "string") return [{ type: "text", text: truncateStr(content, 32768) }];
  if (!Array.isArray(content)) return [];
  const out = [];
  let remaining = 32768;
  for (const block of content) {
    if (!block || typeof block !== "object") continue;
    if (block.type === "text" && typeof block.text === "string" && remaining > 0) {
      const text = block.text.length > remaining ? block.text.slice(0, remaining) : block.text;
      out.push({ type: "text", text });
      remaining -= text.length;
    } else if (block.type === "toolCall") {
      const tc = { type: "toolCall" };
      if (block.id !== undefined) tc.id = block.id;
      if (block.name !== undefined) tc.name = block.name;
      const compactArgs = compactToolArgs(block.name, block.arguments);
      if (compactArgs !== undefined) tc.arguments = compactArgs;
      out.push(tc);
    }
  }
  return out;
}

function compactTreeEntry(entry) {
  if (!entry || typeof entry !== "object") return entry;
  const base = {
    type: entry.type,
    id: entry.id,
    parentId: entry.parentId ?? null,
    timestamp: entry.timestamp,
  };
  switch (entry.type) {
    case "message": {
      const m = entry.message;
      if (!m || typeof m !== "object") return base;
      if (m.role === "user") {
        return { ...base, message: { role: "user", timestamp: m.timestamp, content: compactTreeContent(m.content, 32768) } };
      }
      if (m.role === "assistant") {
        const msg = {
          role: "assistant",
          timestamp: m.timestamp,
          content: compactAssistantContent(m.content),
        };
        if (m.stopReason !== undefined) msg.stopReason = m.stopReason;
        if (m.errorMessage) msg.errorMessage = truncateStr(String(m.errorMessage), 1024);
        return { ...base, message: msg };
      }
      if (m.role === "toolResult") {
        return {
          ...base,
          message: {
            role: "toolResult",
            timestamp: m.timestamp,
            toolCallId: m.toolCallId,
            toolName: m.toolName,
            content: compactTreeContent(m.content, 2048),
          },
        };
      }
      if (m.role === "bashExecution") {
        return {
          ...base,
          message: {
            role: "bashExecution",
            timestamp: m.timestamp,
            command: truncateStr(m.command ?? "", 4096),
          },
        };
      }
      return {
        ...base,
        message: {
          role: m.role,
          timestamp: m.timestamp,
          ...(m.content !== undefined ? { content: compactTreeContent(m.content, 4096) } : {}),
        },
      };
    }
    case "custom_message":
      return {
        ...base,
        customType: entry.customType,
        display: entry.display === true,
        content: compactTreeContent(entry.content, 8192),
      };
    case "compaction":
      return {
        ...base,
        summary: truncateStr(entry.summary ?? "", 16384),
        firstKeptEntryId: entry.firstKeptEntryId,
        tokensBefore: entry.tokensBefore,
        fromHook: entry.fromHook ?? entry.fromExtension,
      };
    case "branch_summary":
      return {
        ...base,
        fromId: entry.fromId,
        summary: truncateStr(entry.summary ?? "", 16384),
        fromHook: entry.fromHook ?? entry.fromExtension,
      };
    case "custom":
      return { ...base, customType: entry.customType };
    case "model_change":
      return { ...base, provider: entry.provider, modelId: entry.modelId };
    case "thinking_level_change":
      return { ...base, thinkingLevel: entry.thinkingLevel };
    case "label":
      return { ...base, targetId: entry.targetId, label: entry.label };
    case "session_info":
      return { ...base, name: entry.name };
    case "context_edit":
      return {
        ...base,
        targetId: entry.targetId,
        replacement: entry.replacement == null ? null : {},
      };
    case "usage":
      return {
        ...base,
        ...(entry.kind !== undefined ? { kind: entry.kind } : {}),
        ...(entry.provider !== undefined ? { provider: entry.provider } : {}),
        ...(entry.model !== undefined ? { model: entry.model } : {}),
        ...(entry.usage !== undefined ? { usage: entry.usage } : {}),
        ...(entry.note !== undefined ? { note: truncateStr(String(entry.note), 512) } : {}),
      };
    default:
      return base;
  }
}

/**
 * 将 `sm.getTree()` 迭代展平为 O(1) 嵌套深度的节点数组并裁剪大载荷（图片 base64、长工具输出、thinking、custom.data），
 * 避免深会话 JSON 嵌套爆栈与超大单帧触发传输层 64MB 丢帧或超时。
 */
function flattenTreeNodes(roots) {
  const nodes = [];
  const stack = [];
  for (let i = roots.length - 1; i >= 0; i--) stack.push(roots[i]);
  while (stack.length > 0) {
    const node = stack.pop();
    if (!node || typeof node !== "object") continue;
    const item = { entry: compactTreeEntry(node.entry) };
    if (node.label !== undefined) item.label = node.label;
    if (node.labelTimestamp !== undefined) item.labelTimestamp = node.labelTimestamp;
    nodes.push(item);
    const children = node.children;
    if (Array.isArray(children)) {
      for (let i = children.length - 1; i >= 0; i--) stack.push(children[i]);
    }
  }
  return nodes;
}

export function register(reg, { controller }) {
  // `controller.open` 已经内置 `state: initialState`，避免再算第二次 snapshotOf。
  reg.add("session.open", async (args) => await controller.open(args));
  reg.add("session.snapshot", (args) => snapshotOf(controller, { messages: bool(args, "messages", false) }));

  // ---- 对话 ---------------------------------------------------------------
  // prompt 的两阶段应答：预检通过（已开始 / 已排队 / 已被扩展消费）就应答；
  // 预检失败走 reject；整轮跑完之后的失败不再有「应答」可发，作为 `agent.error` 事件报告。
  // 注意：绝不能在 withState(...) 之前置「已应答」标记——若快照构建抛错，必须确保仍能发回
  // ok（降级不带 state）或 fail，绝不让客户端白等超时；同时借助 reply.settled 幂等防重复应答
  // （例如 Pi SDK 在 `_isEmittingAgentSettled` 期间延后重跑 prompt 时）。
  function runDeferredPrompt(s, message, promptOpts, reply) {
    const ack = (disposition) => {
      if (reply.settled) return;
      let payload;
      try {
        payload = withState(controller, { disposition });
      } catch (error) {
        controller.hub.emit("host.log", {
          level: "warn",
          message: `prompt preflight state snapshot failed: ${error?.message ?? error}`,
        });
        payload = { disposition };
      }
      reply.ok(payload);
    };

    Promise.resolve(controller.ensureHttpSettings?.())
      .then(() =>
        s.prompt(message, {
          ...promptOpts,
          source: "interactive",
          preflightResult: (disposition) => ack(disposition),
        }),
      )
      .then(() => {
        if (!reply.settled) ack("unknown");
      })
      .catch((error) => {
        const msg = String(error?.message ?? error);
        if (!reply.settled) {
          reply.fail(new HostError(ERR.REJECTED, msg));
        } else {
          controller.hub.emit("agent.error", { message: msg });
        }
      });
  }

  reg.add("session.prompt", (args, call) => {
    const s = controller.requireSession();
    const message = promptMessage(args);
    const reply = call.defer();
    runDeferredPrompt(
      s,
      message,
      { images: args.images, streamingBehavior: args.streamingBehavior },
      reply,
    );
    return DEFERRED;
  });
  reg.add("session.steer", async (args) =>
    withState(controller, { disposition: await controller.requireSession().steer(promptMessage(args), args.images, { source: "interactive" }) }),
  );
  reg.add("session.followUp", async (args) =>
    withState(controller, { disposition: await controller.requireSession().followUp(promptMessage(args), args.images, { source: "interactive" }) }),
  );
  reg.add("session.abort", async () => {
    await controller.requireSession().abort();
    return withState(controller);
  });
  reg.add("session.clearQueue", () => withState(controller, controller.requireSession().clearQueue()));

  // ---- 粗粒度：App 说「发一条 / 停下」，宿主决定是新开一轮还是排队 ------------------
  // 流式中：按 `behavior`（steer | followUp，默认 steer）排队；空闲：开新一轮。
  // 应答规则与 session.prompt 相同（预检通过即回），并带最新状态。App 的发送按钮只需要这一条。
  reg.add("chat.send", (args, call) => {
    const s = controller.requireSession();
    const message = promptMessage(args);
    const behavior = optStr(args, "behavior") ?? "steer";
    if (behavior !== "steer" && behavior !== "followUp") throw bad("behavior 必须是 steer 或 followUp");
    const reply = call.defer();
    runDeferredPrompt(
      s,
      message,
      { images: args.images, streamingBehavior: behavior },
      reply,
    );
    return DEFERRED;
  });
  reg.add("chat.stop", async (args) => {
    const s = controller.requireSession();
    if (bool(args, "clearQueue", false)) s.clearQueue();
    await s.abort();
    return withState(controller);
  });

  // ---- 会话替换（运行时会回调 rebind，epoch 自动 +1）---------------------
  reg.add("session.new", async (args) => {
    const options = optStr(args, "parentSession") ? { parentSession: args.parentSession } : undefined;
    const cwd = optStr(args, "cwd");
    let result;
    if (cwd && resolve(cwd) !== resolve(controller.cwd)) {
      if (options) throw bad("跨项目新建会话不支持 parentSession（SDK 的 switchSession 没有这个参数）");
      const target = checkedCwd(cwd);
      result = await controller.runtime.switchSession(plannedSessionFile(controller), { cwdOverride: target });
    } else {
      result = await controller.runtime.newSession(options);
    }
    controller.invalidateSessionList?.();
    return withState(controller, result);
  });
  reg.add("session.switch", async (args) => {
    const cwd = optStr(args, "cwd");
    const options = cwd ? { cwdOverride: checkedCwd(cwd) } : undefined;
    try {
      const result = await controller.runtime.switchSession(str(args, "sessionPath"), options);
      controller.invalidateSessionList?.();
      return withState(controller, result);
    } catch (error) {
      rethrowSessionCwdError(error);
    }
  });
  reg.add("session.forkFrom", async (args) => {
    const sdk = controller.sdk;
    if (!sdk) throw new HostError(ERR.NOT_OPEN, "先 session.open");
    const sourcePath = str(args, "sourcePath");
    const targetCwd = checkedCwd(optStr(args, "cwd") ?? controller.cwd);
    const forked = sdk.SessionManager.forkFrom(sourcePath, targetCwd, controller.sessionDir);
    const forkFile = forked.getSessionFile();
    if (!forkFile) throw new HostError(ERR.INTERNAL, "未能生成分支会话文件");
    const result = await controller.runtime.switchSession(forkFile);
    if (result.cancelled) {
      try {
        unlinkSync(forkFile);
      } catch {
        // ignore cleanup error if already absent
      }
    } else {
      controller.invalidateSessionList?.();
    }
    return withState(controller, {
      cancelled: result.cancelled === true,
      sessionFile: result.cancelled ? null : forkFile,
    });
  });
  reg.add("session.fork", async (args) => {
    const result = await controller.runtime.fork(str(args, "entryId"));
    if (!result.cancelled) controller.invalidateSessionList?.();
    return withState(controller, { text: result.selectedText, cancelled: result.cancelled });
  });
  reg.add("session.clone", async () => {
    const leafId = controller.requireSession().sessionManager.getLeafId();
    if (!leafId) throw new HostError(ERR.BUSY, "没有当前条目，无法克隆");
    const result = await controller.runtime.fork(leafId, { position: "at" });
    if (!result.cancelled) controller.invalidateSessionList?.();
    return withState(controller, { cancelled: result.cancelled });
  });

  // ---- 读 -----------------------------------------------------------------
  reg.add("session.messages", () => ({ messages: controller.requireSession().messages }));
  reg.add("session.entries", (args) => {
    const sm = controller.requireSession().sessionManager;
    const branchOnly = args?.branchOnly === true;
    const beforeId = optStr(args, "beforeId");
    const limit = typeof args?.limit === "number" && Number.isFinite(args.limit) && args.limit > 0
      ? Math.floor(args.limit)
      : null;
    const maxChars = typeof args?.maxChars === "number" && Number.isFinite(args.maxChars) && args.maxChars > 0
      ? Math.floor(args.maxChars)
      : null;
    let entries = branchOnly ? sm.getBranch() : sm.getEntries();
    const totalCount = entries.length;
    const leafId = sm.getLeafId();

    const since = optStr(args, "since");
    if (since !== undefined) {
      const index = entries.findIndex((e) => e.id === since);
      if (index === -1) throw new HostError(ERR.NOT_FOUND, `条目不存在：${since}`);
      entries = entries.slice(index + 1);
      return { entries, leafId };
    }

    if (branchOnly || beforeId !== undefined || limit !== null || maxChars !== null) {
      let end = entries.length;
      if (beforeId !== undefined) {
        const idx = entries.findIndex((e) => e.id === beforeId);
        if (idx === -1) {
          return { entries: [], leafId, hasMore: false, nextBeforeId: null, totalCount };
        }
        end = idx;
      }
      if (end <= 0) {
        return { entries: [], leafId, hasMore: false, nextBeforeId: null, totalCount };
      }
      let start = limit !== null ? Math.max(0, end - limit) : 0;
      if (maxChars !== null) {
        let used = 0;
        let cut = end;
        for (let i = end - 1; i >= start; i--) {
          const size = JSON.stringify(entries[i]).length;
          if (cut < end && used + size > maxChars) break;
          used += size;
          cut = i;
        }
        start = cut;
      }
      const page = entries.slice(start, end);
      const hasMore = start > 0;
      const nextBeforeId = hasMore && page.length > 0 ? (page[0]?.id ?? null) : null;
      return { entries: page, leafId, hasMore, nextBeforeId, totalCount };
    }

    return { entries, leafId };
  });
  reg.add("session.tree", (args) => {
    const sm = controller.requireSession().sessionManager;
    const roots = sm.getTree();
    const leafId = sm.getLeafId();
    if (args?.flat === true) {
      return { nodes: flattenTreeNodes(roots), leafId };
    }
    return { tree: roots, leafId };
  });
  reg.add("session.stats", () => safeSessionStats(controller.requireSession()));
  reg.add("session.lastText", () => ({ text: controller.requireSession().getLastAssistantText() ?? null }));
  reg.add("session.forkMessages", () => ({ messages: controller.requireSession().getUserMessagesForForking() }));
  // ---- 写 -----------------------------------------------------------------
  // 会话树导航（`/tree`）：RPC 没有这条，旧 App 靠 pi-android-bridge 扩展里的命令绕；SDK 里是直接方法。
  reg.add("session.navigate", async (args) => {
    const targetId = str(args, "targetId");
    const result = await controller.requireSession().navigateTree(targetId, {
      summarize: args.summarize,
      customInstructions: args.customInstructions,
      replaceInstructions: args.replaceInstructions,
      label: args.label,
    });
    // 与 SDK 的结果字段一一对应：aborted = 摘要被用户中止（TUI 此时回到树、保持选中）；
    // cancelled 但没 aborted = 扩展的 session_before_tree 取消了。
    return withState(controller, {
      cancelled: result.cancelled === true,
      ...(result.aborted === true ? { aborted: true } : {}),
      ...(result.editorText !== undefined ? { editorText: result.editorText } : {}),
    });
  });
  reg.add("session.import", async (args) => {
    try {
      const result = await controller.runtime.importFromJsonl(str(args, "path"), optStr(args, "cwd"));
      if (!result?.cancelled) controller.invalidateSessionList?.();
      return withState(controller, result);
    } catch (error) {
      rethrowSessionCwdError(error);
    }
  });

  reg.add("session.name", (args) => {
    if (typeof args?.name !== "string") throw bad("缺少字符串参数 name");
    const name = args.name.trim();
    controller.requireSession().setSessionName(name);
    controller.invalidateSessionList?.();
    return withState(controller);
  });
  reg.add("session.compact", async (args) => withState(controller, await controller.requireSession().compact(optStr(args, "customInstructions"))));
  reg.add("session.export", async (args) => {
    const outputPath = optStr(args, "outputPath");
    if (outputPath) {
      const roots = [controller.cwd, controller.sessionDir].filter(Boolean);
      if (!roots.some((r) => isInsideDir(outputPath, r, true))) {
        throw bad(`导出路径必须在工作目录或会话目录之内：${outputPath}`);
      }
    }
    const format = optStr(args, "format")?.toLowerCase();
    const s = controller.requireSession();
    if (format === "jsonl" || outputPath?.toLowerCase().endsWith(".jsonl")) {
      return { path: s.exportToJsonl(outputPath) };
    }
    const themeName = optStr(args, "themeName");
    const opts = themeName ? { themeName } : undefined;
    return { path: await s.exportToHtml(outputPath, opts) };
  });
  reg.add("session.reload", async () => {
    const r = await controller.reloadSession();
    if (!r.reloaded) throw new HostError(ERR.BUSY, r.reason);
    return withState(controller);
  });

  // ---- 重试 / 压缩开关 -----------------------------------------------------
  reg.add("session.retry", (args) => {
    const s = controller.requireSession();
    if (args.enabled !== undefined) s.setAutoRetryEnabled(bool(args, "enabled"));
    if (args.abort === true) s.abortRetry();
    return withState(controller);
  });
  reg.add("session.autoCompaction", (args) => {
    controller.requireSession().setAutoCompactionEnabled(bool(args, "enabled"));
    return withState(controller);
  });

  // ---- 用户 bash（`!cmd`）--------------------------------------------------
  reg.add("session.bash", async (args, call) => {
    const s = controller.requireSession();
    const command = str(args, "command");
    const excludeFromContext = bool(args, "excludeFromContext", false);
    const event = await s.extensionRunner.emitUserBash({
      type: "user_bash",
      command,
      excludeFromContext,
      cwd: s.sessionManager.getCwd(),
    });
    if (event?.result) {
      s.recordBashResult(command, event.result, { excludeFromContext });
      return event.result;
    }
    return s.executeBash(command, undefined, { excludeFromContext, id: call.id, operations: event?.operations });
  });
  reg.add("session.abortBash", () => {
    controller.requireSession().abortBash();
  });

  // ---- 项目信任 -------------------------------------------------------------
  // `remember`：folder（默认）/ parent / session / reset，含义见 `controller.setProjectTrust`。
  reg.add("project.trust", (args) => controller.setProjectTrust(bool(args, "trusted"), optStr(args, "remember") ?? "folder"));
  reg.add("project.trustState", () => controller.trustState());
  reg.add("project.trustOf", (args) => ({ trust: controller.trustOf(args?.cwds) }));
}
