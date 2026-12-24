#!/usr/bin/env node
/**
 * sdk-host 行为测试。起一个真宿主 + 真 pi SDK + 探针扩展，按 App 的方式驱动一遍。
 *
 *   node tools/sdk-host/test.mjs [--pi <pi-coding-agent 目录>] [--scandir-fix] [--no-bundle]
 *
 * `--scandir-fix`：用 NODE_OPTIONS 预加载 `guest/scandir-fix.mjs`，模拟 proroot 运行时
 * （ProrootCommand 在 guest 里就是这么注入的）。proot 运行时不需要它，所以默认关。
 * `--no-bundle`：强制 SDK 走包名入口，验证回退路径。
 */
import { dirname, join, resolve } from "node:path";
import { createServer } from "node:http";
import { fileURLToPath, pathToFileURL } from "node:url";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { startHost } from "./client.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const repo = resolve(here, "../..");
const hostDir = join(repo, "app/src/main/assets/guest/sdk-host");
const arg = (n) => {
  const i = process.argv.indexOf(`--${n}`);
  return i > 0 ? process.argv[i + 1] : undefined;
};
const flag = (n) => process.argv.includes(`--${n}`);

const pi = resolve(arg("pi") ?? join(repo, "build/pi-contract/node_modules/@earendil-works/pi-coding-agent"));

const results = [];
function expect(name, ok, detail = "") {
  results.push({ name, ok });
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${!ok && detail ? ` — ${detail}` : ""}`);
}

const nodeArgs = ["--import", join(here, "fixtures/import-audit.mjs")];
if (flag("scandir-fix")) nodeArgs.push("--import", join(repo, "app/src/main/assets/guest/scandir-fix.mjs"));
const importAuditFile = join(repo, "build", `.import-audit-${process.pid}.log`);
mkdirSync(join(repo, "build"), { recursive: true });
writeFileSync(importAuditFile, "");
const env = {
  PI_IMPORT_AUDIT_FILE: importAuditFile,
  ...(flag("no-bundle") ? { PI_HOST_NO_BUNDLE: "1" } : {}),
};

const h = startHost({
  hostEntry: join(hostDir, "main.mjs"),
  extensions: [join(here, "fixtures/probe-extension.mjs")],
  nodeArgs,
  env,
  extraArgs: ["--pi-dir", pi],
});

// App 的最小行为：select 自动回第一个，其余对话框不回答。
h.onRequest((req) => {
  if (req.method === "auth.prompt") {
    if (req.params?.providerId === "probe-sso-race") return; // 故意不答，等 prompt.signal abort 触发 ui.cancel
    h.send({ id: `r-${req.id}`, cmd: "ui.respond", args: { id: req.id, value: globalThis.__authAnswer ?? "CODE1" } });
  }
  if (req.method === "ui.select") h.send({ id: `r-${req.id}`, cmd: "ui.respond", args: { id: req.id, value: req.params.options[0] } });
});

// **CI 里没有凭据，pi 1.5 的 prompt 预检会直接拒绝**（No API key found for …），
// 而这一组要验的是"预检通过后事件原样流出"。所以给一个只回一条流式文本的
// OpenAI-compatible 端点，再把它写进 agentDir 的 models.json（带 apiKey，模型才算
// available）与 settings.json（默认模型指向它）。真实上游的失败模式不在这里验。
const probeServer = createServer((req, res) => {
  req.on("data", () => {});
  req.on("end", () => {
    res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache", connection: "keep-alive" });
    const chunk = (delta, finish = null) =>
      `data: ${JSON.stringify({ id: "probe-1", object: "chat.completion.chunk", created: 1, model: "probe-model", choices: [{ index: 0, delta, finish_reason: finish }] })}\n\n`;
    res.write(chunk({ role: "assistant", content: "hi" }));
    res.write(chunk({}, "stop"));
    res.write("data: [DONE]\n\n");
    res.end();
  });
});
await new Promise((done) => probeServer.listen(0, "127.0.0.1", done));
const probePort = probeServer.address().port;
writeFileSync(join(h.agentDir, "settings.json"), JSON.stringify({
  defaultProvider: "probe-local",
  defaultModel: "probe-model",
  retry: { enabled: false },
}));
writeFileSync(join(h.agentDir, "models.json"), JSON.stringify({
  providers: {
    "probe-local": {
      baseUrl: `http://127.0.0.1:${probePort}/v1`,
      api: "openai-completions",
      apiKey: "probe-key",
      models: [{ id: "probe-model", contextWindow: 8000 }, { id: "probe-model-2", contextWindow: 8000 }],
    },
  },
}));

try {
  // ---- 1. 握手：不等 SDK ------------------------------------------------
  const t0 = Date.now();
  const ready = await h.waitFor(h.evt("host.ready"), 5000);
  expect("host.ready 先于 SDK 加载", ready.data.pid > 0 && Date.now() - t0 < 2000, `${Date.now() - t0}ms`);
  expect(
    "host.ready 内嵌握手载荷（protocol/commands/capabilities/cwd）",
    ready.data.protocol === 1 &&
      Array.isArray(ready.data.commands) &&
      ready.data.commands.includes("session.open") &&
      Array.isArray(ready.data.capabilities) &&
      typeof ready.data.cwd === "string",
    JSON.stringify({ protocol: ready.data.protocol, cmds: ready.data.commands?.length, cwd: ready.data.cwd }),
  );

  const hello = await h.call("host.hello");
  expect("host.hello 协议版本与命令表", hello.ok && hello.data.protocol === 1 && hello.data.engine === "coding-agent" && hello.data.commands.includes("session.prompt"));

  const unknown = await h.call("nope.nope");
  expect("未知命令返回 unknown_cmd", !unknown.ok && unknown.error.code === "unknown_cmd");
  const early = await h.call("session.snapshot");
  expect("open 之前返回 not_open", !early.ok && early.error.code === "not_open");

  // ---- 2. 打开会话 ------------------------------------------------------
  const opened = await h.call("session.open", {}, 120000);
  expect("session.open", opened.ok && typeof opened.data.sessionId === "string", JSON.stringify(opened.error ?? opened.data));
  expect("session.open 应答直出初始 state 快照", opened.ok && opened.data?.state && typeof opened.data.state === "object" && opened.data.state.sessionId === opened.data.sessionId);
  expect(`SDK 入口：${opened.data?.sdkVia}`, flag("no-bundle") ? opened.data?.sdkVia === "package" : ["bundle", "package"].includes(opened.data?.sdkVia));

  // ---- 3. UI 面 ---------------------------------------------------------
  const status = await h.waitFor(h.evt("ui.status", (d) => d.key === "probe"));
  expect("setStatus", status.data.text.startsWith("ready:"));
  const lines = await h.waitFor(h.evt("ui.widget", (d) => Array.isArray(d.lines)));
  expect("setWidget(行)", lines.data.lines.length === 2);

  const widgetFrame = await h.waitFor(h.evt("ui.widget", (d) => d.surfaceId));
  const surf = await h.waitFor(h.evt("ui.surface", (d) => d.surfaceId === widgetFrame.data.surfaceId));
  expect("setWidget(工厂) 出表面", surf.data.lines[0].startsWith("factory width="));
  expect("theme.fg 产出 ANSI 颜色（原型版是空串）", surf.data.lines[1].includes("\x1b[38;2;") && surf.data.lines[1].includes("colored"));

  await h.waitFor(h.evt("ui.surface", (d) => d.surfaceId === surf.data.surfaceId && d.rev >= 4), 5000).catch(() => {});
  const revs = h.frames.filter(h.evt("ui.surface", (d) => d.surfaceId === surf.data.surfaceId)).map((f) => f.data.rev);
  expect("requestRender 触发重绘", Math.max(...revs) >= 4, `revs=${revs.join(",")}`);

  const inputRes = await h.call("ui.input", { surfaceId: surf.data.surfaceId, data: "x" });
  expect("ui.input 命中组件", inputRes.ok && inputRes.data.handled === true);
  await h.waitFor(h.evt("ui.notify", (d) => d.message.includes('factory key="x"')));
  expect("按键进 handleInput", true);

  await h.waitFor(h.evt("ui.notify", (d) => d.message === "picked=a"));
  expect("select 拿到 App 回值", true);

  await h.waitFor(h.evt("ui.cancel"), 5000);
  expect("对话框超时后宿主通知 App 收回（ui.cancel）", true);
  await h.waitFor(h.evt("ui.notify", (d) => d.message === "confirm=false"));
  expect("超时的 confirm 回落为 false", true);

  const custom = await h.waitFor(h.evt("ui.surface", (d) => d.mode === "custom"));
  expect("custom() 出表面（含 options.blocked）", custom.data.lines[0].startsWith("custom width=") && custom.data.blocked === "probe-blocked");
  const resized = await h.call("ui.resize", { width: 60 });
  const wider = await h.waitFor(h.evt("ui.surface", (d, f) => d.surfaceId === custom.data.surfaceId && d.rev > custom.data.rev && d.lines[0].includes("width=60")), 5000);
  expect("ui.resize 按新宽度重绘", resized.ok && !!wider);
  await h.call("ui.input", { surfaceId: custom.data.surfaceId, data: "\r" });
  await h.waitFor(h.evt("ui.notify", (d) => d.message === "custom=entered"));
  await h.waitFor(h.evt("ui.close", (d) => d.surfaceId === custom.data.surfaceId));
  expect("custom() 由组件 done() 结束并关闭表面", true);
  // bindExtensions 要等所有 session_start 处理器（上面那串对话框）跑完，所以 ext.bound 只能在这之后。
  const bound = await h.waitFor(h.evt("ext.bound"), 30000);
  expect("扩展绑定完成（open 的应答没有被它拖住）", bound.data.ok === true, bound.data.error);
  await new Promise((r) => setTimeout(r, 50));
  const bootImports = existsSync(importAuditFile) ? readFileSync(importAuditFile, "utf8").trim() : "";
  expect(
    "冷启动完成时未提前加载 http-dispatcher / undici / session-selector-search",
    !bootImports.includes("http-dispatcher") && !bootImports.includes("undici") && !bootImports.includes("session-selector-search"),
    bootImports,
  );
  // 扩展工具的渲染器：renderCall / renderResult 渲成行；同一次调用的 state 共享；没有渲染器的工具返回 null；
  // 同步调用 render.tool 期间绝不能反向触发 render.invalidate 死循环。
  const invalidatesBefore = h.frames.filter(h.evt("render.invalidate")).length;
  const rt = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "t1", args: { q: "hi" }, width: 50, result: { content: [{ type: "text", text: "ok" }], isError: true }, expanded: true });
  expect("render.tool 渲染 call", rt.ok && rt.data.call?.[0]?.includes("q=hi w=50") && rt.data.hasRenderer === true && rt.data.shell === "default", JSON.stringify(rt));
  expect("render.tool 渲染 result（同一次调用共享 state，带 isError / expanded）", rt.ok && /^result expanded=true err=true n=\d+$/.test(rt.data.result?.[0]) && rt.data.result?.[1] === "ok", JSON.stringify(rt));
  const rtd = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "t2", args: { q: "d" }, width: 50, result: { content: [{ type: "text", text: "x" }], details: { successfulQueries: 2, totalResults: 7 }, isError: false } });
  expect("render.tool 把 result.details 交给 renderResult（扩展渲染器读的主要是它）", rtd.ok && rtd.data.result?.[2] === 'details={"successfulQueries":2,"totalResults":7}', JSON.stringify(rtd));
  const rt2 = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "t1", args: { q: "hi" }, width: 50 });
  expect("同一 toolCallId 再渲染，state 延续（官方组件持有它）", rt2.ok && Number(/n=(\d+)/.exec(rt2.data.call?.[0] ?? "")?.[1]) > Number(/n=(\d+)/.exec(rt.data.call?.[0] ?? "")?.[1]), JSON.stringify(rt2));
  await new Promise((r) => setTimeout(r, 120));
  const invalidatesAfter = h.frames.filter(h.evt("render.invalidate")).length;
  expect("同步 render.tool 不触发 render.invalidate 死循环", invalidatesAfter === invalidatesBefore, `before=${invalidatesBefore} after=${invalidatesAfter}`);
  const rt3 = await h.call("render.tool", { toolName: "no_such_tool", args: {}, width: 50 });
  expect("没注册的工具 → null（App 用自己的原生卡）", rt3.ok && rt3.data.call === null && rt3.data.result === null && rt3.data.hasRenderer === false && rt3.data.reason === "no_renderer", JSON.stringify(rt3));
  const rt4 = await h.call("render.tool", { toolName: "read", args: { path: "x" }, width: 50 });
  expect("内置工具 SDK 自带渲染器也能出行（App 对内置工具仍用原生卡，这是对照）", rt4.ok && Array.isArray(rt4.data.call), JSON.stringify(rt4));
  // 切换亮色色板应同步触发官方组件主题重绘（render.invalidate kind=theme）
  const themeInvPromise = h.waitFor((f) => h.evt("render.invalidate")(f) && f.data?.kind === "theme", 2000);
  const palLight = await h.call("ui.palette", { palette: { pageBg: "#ffffff", text: "#111111" } });
  const themeInv = await themeInvPromise;
  expect("ui.palette 亮色同步官方渲染主题并通知重绘", palLight.ok && themeInv?.data?.kind === "theme", JSON.stringify(themeInv));
  await h.call("ui.palette", { palette: { pageBg: "#18181b", text: "#d4d4d8" } });

  // ---- 4. 协议完整性 ----------------------------------------------------
  expect("扩展的 console.log / stdout.write 没有污染协议流", h.garbage.length === 0, JSON.stringify(h.garbage.slice(0, 2)));
  expect("噪声被改道到了 stderr", h.stderrLines.join("").includes("NOISE-from-extension"));
  const seqs = h.frames.filter((f) => f.t === "evt").map((f) => f.seq);
  expect("evt.seq 严格递增无跳号", seqs.every((s, i) => i === 0 || s === seqs[i - 1] + 1));

  h.send({ id: "u2028", cmd: "host.ping", args: { text: "a b\r\nc" } });
  const ping = await h.waitFor((f) => f.t === "res" && f.id === "u2028");
  expect("参数里的 U+2028 / CR 不会把一帧劈成两半", ping.ok);

  // ---- 5. 会话读写 ------------------------------------------------------
  const snap = await h.call("session.snapshot", { messages: true });
  expect("session.snapshot", snap.ok && snap.data.epoch >= 1 && Array.isArray(snap.data.messages));
  const epoch0 = snap.data.epoch;

  const cmds = await h.call("catalog.commands");
  expect("catalog.commands 含扩展命令", cmds.ok && cmds.data.commands.some((c) => c.name === "probe-ping"));
  expect("扩展命令标出 hasCompletions", cmds.data.commands.find((c) => c.name === "probe-ping")?.hasCompletions === true);
  const comp = await h.call("catalog.commandCompletions", { name: "probe-ping", prefix: "b" });
  expect("catalog.commandCompletions 按前缀过滤并带说明", comp.ok && comp.data.items.length === 1 && comp.data.items[0].value === "beta" && comp.data.items[0].description === "arg beta");
  const none = await h.call("catalog.commandCompletions", { name: "no-such-command", prefix: "" });
  expect("catalog.commandCompletions 对没有补全的命令给空表", none.ok && none.data.items.length === 0);
  // 内建命令表来自 pi 自己（BUILTIN_SLASH_COMMANDS）；测试用的 pi 若读不到就必须带原因，不能静默给空表。
  expect(
    "catalog.commands 带 pi 的内建命令表（或读不到的原因）",
    cmds.ok && Array.isArray(cmds.data.builtins) &&
      (cmds.data.builtins.some((c) => c.name === "settings" && typeof c.description === "string") ||
        typeof cmds.data.builtinsError === "string"),
  );
  const tools = await h.call("catalog.tools");
  expect("catalog.tools", tools.ok && tools.data.active.length > 0);
  const toolNames = tools.data.all.map((t) => t.name);
  expect("官方默认工具都在", ["read", "bash", "edit", "write"].every((n) => tools.data.active.includes(n)), tools.data.active.join(","));
  expect("官方工具全集（grep/find/ls）可启用", ["grep", "find", "ls"].every((n) => toolNames.includes(n)), toolNames.join(","));
  expect("Code Mode / Tool Search 已注册（默认未激活）", toolNames.includes("codemode") && toolNames.includes("tool_search"), toolNames.join(","));
  expect("MCP 内置扩展的 /mcp 命令在", cmds.data.commands.some((c) => c.name === "mcp"), cmds.data.commands.map((c) => c.name).join(","));

  // 通用调用口：不经具名命令就能调 SDK 新 API。
  const viaCall = await h.call("sdk.call", { target: "session", method: "getActiveToolNames" });
  expect("sdk.call 调 session 方法", viaCall.ok && Array.isArray(viaCall.data.result) && viaCall.data.result.includes("read"));
  const viaGet = await h.call("sdk.get", { target: "session", prop: "thinkingLevel" });
  expect("sdk.get 读 session 属性", viaGet.ok && "value" in viaGet.data);
  const viaPm = await h.call("sdk.call", { target: "packageManager", method: "listConfiguredPackages" });
  expect("sdk.call 可达 packageManager（安装/更新等无需新命令）", viaPm.ok && Array.isArray(viaPm.data.result));
  const denied = await h.call("sdk.call", { target: "session", method: "_buildRuntime" });
  expect("sdk.call 拒绝私有方法", !denied.ok && denied.error.code === "bad_args");
  const missing = await h.call("sdk.call", { target: "session", method: "noSuchApi" });
  expect("sdk.call 缺方法 → unsupported（版本差异可识别）", !missing.ok && missing.error.code === "unsupported");

  const rendered = await h.call("render.message", { customType: "probe", message: { content: "hi" }, width: 50 });
  expect("render.message 调到了扩展的渲染器", rendered.ok && rendered.data.lines?.some((l) => l.includes("width=50")), JSON.stringify(rendered));
  const re1 = await h.call("render.entry", { customType: "probe-entry", id: "e1", data: { n: 1 }, width: 50, expanded: true });
  expect("render.entry 调到了扩展的 entry 渲染器（官方 CustomEntryComponent）", re1.ok && re1.data.lines?.some((l) => l.includes('entry<{"n":1}> expanded=true key=function')), JSON.stringify(re1));
  const re2 = await h.call("render.entry", { customType: "nobody", id: "e2", data: {}, width: 50 });
  expect("没有渲染器的 custom 条目 → no_renderer（和 pi 一样什么也不画）", re2.ok && re2.data.lines === null && re2.data.reason === "no_renderer", JSON.stringify(re2));
  const rmd = await h.call("render.markdown", { markdown: "a PROBE b", messageType: "assistant", isStreaming: false, width: 50 });
  expect("render.markdown 走扩展的 markdown transformer，带 messageType / isStreaming 上下文", rmd.ok && rmd.data.markdown === "a [assistant:false] b" && rmd.data.count >= 1 && rmd.data.changed === true, JSON.stringify(rmd));
  const rmdCustom = await h.call("render.markdown", { markdown: "x PROBE y", messageType: "custom", isStreaming: false, width: 50 });
  expect("render.markdown 支持 custom / summary / changelog", rmdCustom.ok && rmdCustom.data.markdown === "x [custom:false] y", JSON.stringify(rmdCustom));

  // 宿主持状态：open 之后主动推一份完整快照，变更类命令的应答里带最新状态（App 不用再 get_xxx）。
  const pushed = await h.waitFor(h.evt("state", (d) => d.state?.sessionId), 5000);
  expect("宿主主动推 state 快照", pushed.data.state.tools.active.includes("read") && "tokens" in pushed.data.state && "cost" in pushed.data.state);
  const th = await h.call("thinking.set", { level: "off" });
  expect("变更类命令应答带最新 state", th.ok && th.data.state?.thinkingLevel === "off", JSON.stringify(th).slice(0, 200));
  const stateFrames = h.frames.filter(h.evt("state")).length;
  await h.call("session.name", { name: "推送测试" });
  await h.waitFor(h.evt("state", (d) => d.state?.sessionName === "推送测试"), 3000).catch(() => {});
  expect("改名后推送 state（session_info_changed）", h.frames.filter(h.evt("state")).length > stateFrames || h.frames.some(h.evt("state", (d) => d.state?.sessionName === "推送测试")));

  // 无凭据时 pi 的 prompt 预检**通过**（disposition=started），失败发生在之后，以 agent 事件报告。
  // 宿主必须：预检通过就应答（不等整轮），并把后续事件原样推出来。
  const mark = h.frames.length;
  const started = await h.call("session.prompt", { message: "hello" });
  expect("prompt 预检通过即应答（不等整轮结束）", started.ok && started.data.disposition === "started", JSON.stringify(started));
  const agentStart = await h.waitFor((f) => h.frames.indexOf(f) >= mark && h.evt("agent", (d) => d.type === "agent_start")(f), 10000);
  expect("官方事件流原样透传（agent_start）", !!agentStart);
  await h.waitFor((f) => h.frames.indexOf(f) >= mark && h.evt("agent", (d) => d.type === "agent_settled")(f), 30000).catch(() => {});
  const noPartial = h.frames.filter(h.evt("agent", (d) => d.type === "message_update")).every((f) => !("partial" in f.data.assistantMessageEvent));
  expect("message_update 不带整条 partial（体积）", noPartial);
  const chat = await h.call("chat.stop", { clearQueue: true });
  expect("chat.stop 返回 state", chat.ok && chat.data.state && typeof chat.data.state.isStreaming === "boolean");
  const badPrompt = await h.call("session.prompt", {});
  expect("prompt 缺 message → bad_args", !badPrompt.ok && badPrompt.error.code === "bad_args");
  const emptyPrompt = await h.call("session.prompt", { message: "" });
  expect("prompt 空 message 且无 images → bad_args", !emptyPrompt.ok && emptyPrompt.error.code === "bad_args");
  const markImg = h.frames.length;
  const imgOnlyPng = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+X2dIAAAAASUVORK5CYII=";
  const imgOnlyPrompt = await h.call("session.prompt", {
    message: "",
    images: [{ type: "image", data: imgOnlyPng, mimeType: "image/png" }],
  });
  expect("prompt 空 message + 非空 images 正常放行（纯图片发送）", imgOnlyPrompt.ok && imgOnlyPrompt.data.disposition === "started", JSON.stringify(imgOnlyPrompt));
  await h.waitFor((f) => h.frames.indexOf(f) >= markImg && h.evt("agent", (d) => d.type === "agent_settled")(f), 30000).catch(() => {});

  const named = await h.call("session.name", { name: "测试会话" });
  expect("session.name", named.ok);
  const badArg = await h.call("session.name", {});
  expect("缺参数返回 bad_args", !badArg.ok && badArg.error.code === "bad_args");

  // ---- 6. 会话替换：epoch 只 +1，旧表面被收 --------------------------------
  const boundBefore = h.frames.filter(h.evt("session.bound")).length;
  // 新会话会让探针扩展的 session_start 再跑一遍；`session.new` 的应答要等它（与 pi 一致），
  // 所以这里要像 App 一样在它等待期间回答它的对话框。
  const mark2 = h.frames.length;
  const pending = h.call("session.new", {}, 60000);
  const custom2 = await h.waitFor((f) => h.frames.indexOf(f) >= mark2 && h.evt("ui.surface", (d) => d.mode === "custom")(f), 20000);
  // 这次不让组件自己 done()，而是 App 侧关掉表面（用户点 ✕）：扩展的 await ctx.ui.custom() 必须以 undefined 返回，
  // 否则 session.new 会永远等下去。
  const closedByApp = await h.call("ui.close", { surfaceId: custom2.data.surfaceId });
  const created = await pending;
  expect("App 侧关闭 custom 表面 → 扩展的 await 以 undefined 返回", closedByApp.ok && closedByApp.data.closed === true && created.ok, JSON.stringify(created));
  expect("session.new", created.ok && created.data.cancelled === false, JSON.stringify(created));
  const after = await h.call("session.snapshot");
  expect("epoch 恰好 +1（不重复绑定）", after.data.epoch === epoch0 + 1, `${epoch0} → ${after.data.epoch}`);
  expect("session.bound 恰好多一条", h.frames.filter(h.evt("session.bound")).length === boundBefore + 1);
  await h.waitFor(h.evt("ui.close", (d) => d.surfaceId === surf.data.surfaceId), 5000);
  expect("旧会话的工厂 widget 被收（dispose 已调用）", h.stderrLines.join("").includes("PROBE-FACTORY-DISPOSED"));

  // ---- 6b. 会话库：搜索 / 只读预览 / 改名 / 标签 / 删除 -----------------------
  // 现成的会话文件：header + 一问一答 + 一条分支。直接写进当前会话所在目录（宿主只认这个目录内的路径）。
  const curFile = after.data.sessionFile;
  const dir = dirname(curFile);
  const mkEntry = (id, parentId, role, text) => ({ type: "message", id, parentId, timestamp: new Date().toISOString(), message: { role, content: [{ type: "text", text }], timestamp: Date.now(), ...(role === "assistant" ? { api: "x", provider: "x", model: "x", usage: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: 0, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } }, stopReason: "stop" } : {}) } });
  const libFile = join(dir, "2026-01-01T00-00-00-000Z_lib-fixture-1.jsonl");
  writeFileSync(libFile, [
    { type: "session", version: 3, id: "lib-fixture-1", timestamp: new Date().toISOString(), cwd: after.data.cwd },
    mkEntry("e1", null, "user", "独一无二的搜索词 zebra-quartz 怎么用"),
    mkEntry("e2", "e1", "assistant", "这样用"),
    mkEntry("e3", "e2", "user", "再来一个分支问题"),
  ].map((x) => JSON.stringify(x)).join("\n") + "\n");
  const listed = await h.call("session.list", { scope: "all", refresh: true });
  const row = listed.data.rows?.find((x) => x.id === "lib-fixture-1");
  expect("session.list 能列出（宿主用 SessionManager，不靠 App 扫盘）且不带全文", !!row && !("allMessagesText" in row) && row.depth === 0, JSON.stringify(listed.error ?? listed.data).slice(0, 200));
  const found = await h.call("session.list", { scope: "all", sortMode: "relevance", query: "ZEBRA-quartz" });
  expect("session.list 搜索（官方 filterAndSortSessions）命中且大小写不敏感", found.ok && found.data.rows.length === 1 && found.data.rows[0].id === "lib-fixture-1", JSON.stringify(found.error ?? found.data).slice(0, 200));
  const badRe = await h.call("session.list", { scope: "all", query: "re:(" });
  expect("session.list 坏正则 → 空表并带 queryError（官方此时返回空）", badRe.ok && badRe.data.rows.length === 0 && !!badRe.data.queryError, JSON.stringify(badRe.data).slice(0, 200));
  expect("session.list 非法 sortMode → bad_args", (await h.call("session.list", { sortMode: "x" })).error?.code === "bad_args");
  const cur = await h.call("session.list", { scope: "all", sortMode: "recent" });
  expect("session.list 标出当前会话（isCurrent）", cur.ok && cur.data.rows.filter((r) => r.isCurrent).length <= 1 && cur.data.rows.every((r) => typeof r.cwdShort === "string"), JSON.stringify(cur.data?.rows?.map((r) => r.isCurrent)));
  // 共享加载 / 重读不清缓存：重读（refresh）与后续视图请求并发时，两边都成功；重读结束后缓存仍在，毫秒级回答。
  const [rfl, v1, v2] = await Promise.all([
    h.call("session.list", { scope: "all", refresh: true }),
    h.call("session.list", { scope: "all", sortMode: "recent" }),
    h.call("session.list", { scope: "all", sortMode: "relevance", query: "ZEBRA-quartz" }),
  ]);
  expect("重读与视图请求并发：都成功，不互相报 busy", rfl.ok && v1.ok && v2.ok && v2.data.rows.length === 1, JSON.stringify([rfl.error, v1.error, v2.error]));
  const tCache = Date.now();
  const again = await h.call("session.list", { scope: "all", sortMode: "recent" });
  expect("读完后换视图走缓存（不再读盘）", again.ok && again.data.rows.length === rfl.data.rows.length && Date.now() - tCache < 500, `${Date.now() - tCache}ms`);
  const sum = await h.call("session.read", { path: libFile });
  expect("session.read 摘要（不切换会话）", sum.ok && sum.data.entryCount === 3 && sum.data.leafId === "e3", JSON.stringify(sum.error ?? sum.data).slice(0, 200));
  const br = await h.call("session.read", { path: libFile, mode: "branch", fromId: "e2" });
  expect("session.read 分支（叶到根）", br.ok && br.data.entries.map((e) => e.id).join() === "e1,e2" || br.data.entries.map((e) => e.id).join() === "e2,e1", JSON.stringify(br.data?.entries?.map((e) => e.id)));
  const pg = await h.call("session.read", { path: libFile, mode: "entries", offset: 1, limit: 1 });
  expect("session.read 条目分页", pg.ok && pg.data.entries.length === 1 && pg.data.hasMore === true);
  expect("session.read 拒绝会话目录外的路径", (await h.call("session.read", { path: "/etc/passwd" })).error?.code === "bad_args");
  expect("session.read 拒绝 .. 逃逸", (await h.call("session.read", { path: join(dir, "..", "..", "auth.json") })).error?.code === "bad_args");
  const rn = await h.call("session.rename", { path: libFile, name: "库里改的名" });
  const row2 = (await h.call("session.list", { scope: "all" })).data.rows.find((x) => x.id === "lib-fixture-1");
  expect("session.rename 非当前会话", rn.ok && row2?.name === "库里改的名", JSON.stringify(row2));
  expect("session.delete 不许删当前会话", (await h.call("session.delete", { path: curFile })).error?.code === "busy");
  const del = await h.call("session.delete", { path: libFile });
  expect("session.delete（官方：trash 不可用则 unlink）并报告 method", del.ok && !existsSync(libFile) && ["trash", "unlink"].includes(del.data.method), JSON.stringify(del.data));
  expect("删除后缓存作废：列表不再有它", !(await h.call("session.list", { scope: "all" })).data.rows.some((r) => r.id === "lib-fixture-1"));
  expect("session.delete 不存在 → not_found", (await h.call("session.delete", { path: libFile })).error?.code === "not_found");
  expect("session.label 条目不存在 → not_found", (await h.call("session.label", { entryId: "nope", label: "x" })).error?.code === "not_found");
  const pathNow = await h.call("session.path");
  expect("session.path 空会话也可调", pathNow.ok && Array.isArray(pathNow.data.entries));
  expect("session.contextEdit 条目不存在 → not_found", (await h.call("session.contextEdit", { targetId: "nope", replacement: null })).error?.code === "not_found");

  // ---- 6c. AgentSession 补齐项：作用域模型 / 缓存预热 / 中止 / 系统提示词 / 导出 / 队列 ----
  const ml = await h.call("model.list");
  const mods = ml.data?.models ?? ml.data?.available ?? [];
  expect("model.list 有可选模型（假凭据下也应有内置目录）", Array.isArray(mods) && mods.length >= 2, JSON.stringify(ml.error ?? Object.keys(ml.data ?? {})));
  if (mods.length >= 2) {
    const two = mods.slice(0, 2).map((m) => ({ provider: m.provider, id: m.id }));
    const set = await h.call("models.setScoped", { models: two });
    expect("models.setScoped 设两个", set.ok && set.data.count === 2 && set.data.state.scopedModelCount === 2, JSON.stringify(set.error ?? set.data?.count));
    const got = await h.call("models.scoped");
    expect("models.scoped 读回同两个", got.ok && got.data.models.map((m) => m.id).join() === two.map((m) => m.id).join(), JSON.stringify(got.data));
    expect("models.setScoped 不存在的模型 → not_found", (await h.call("models.setScoped", { models: [{ provider: "nope", id: "nope" }] })).error?.code === "not_found");
    expect("models.setScoped 缺字段 → bad_args", (await h.call("models.setScoped", { models: [{ id: "x" }] })).error?.code === "bad_args");
    expect("models.setScoped 非数组 → bad_args", (await h.call("models.setScoped", { models: "x" })).error?.code === "bad_args");
    const clr = await h.call("models.setScoped", { models: [] });
    expect("models.setScoped 空数组 = 取消作用域", clr.ok && clr.data.state.scopedModelCount === 0);
  }
  // ---- /model <引用>：精确匹配（官方 findExactModelReferenceMatch），没有就 null ----
  if (mods.length >= 1) {
    const m0 = mods[0];
    const exact = await h.call("model.resolve", { query: `${m0.provider}/${m0.id}` });
    expect("model.resolve provider/id 精确命中", exact.ok && exact.data.model?.id === m0.id && exact.data.model?.provider === m0.provider, JSON.stringify(exact.error ?? exact.data));
    const none = await h.call("model.resolve", { query: "no-such-model-xyz" });
    expect("model.resolve 没有精确匹配 → model:null（App 据此开选择器）", none.ok && none.data.model === null, JSON.stringify(none.error ?? none.data));
    expect("model.resolve 缺 query → bad_args", (await h.call("model.resolve", {})).error?.code === "bad_args");
  }
  // ---- 模型目录与 persist（SDK ModelMutationOptions：默认只改本会话）----
  const allList = await h.call("model.list", { all: true });
  const allModels = allList.data?.models ?? [];
  expect("model.list all:true 含还没配置凭据的供应商，且每条带 available",
    allList.ok && allModels.length > mods.length && allModels.every((m) => typeof m.available === "boolean") && allModels.some((m) => m.available === false),
    JSON.stringify(allList.error ?? { all: allModels.length, avail: mods.length }));
  const oneProv = mods[0]?.provider;
  const oneList = await h.call("model.list", { all: true, provider: oneProv });
  expect("model.list all:true provider 只取那一家", oneList.ok && oneList.data.models.length > 0 && oneList.data.models.every((m) => m.provider === oneProv));
  expect("model.list all 非布尔 → bad_args", (await h.call("model.list", { all: "yes" })).error?.code === "bad_args");
  if (mods.length >= 2) {
    const before = (await h.call("settings.get")).data.global ?? {};
    const target = mods.find((m) => !(m.provider === before.defaultProvider && m.id === before.defaultModel)) ?? mods[1];
    const sess = await h.call("model.set", { provider: target.provider, modelId: target.id });
    const afterSess = (await h.call("settings.get")).data.global ?? {};
    expect("model.set 默认只改本会话，不写 defaultModel（会话里确实换了，全局默认没动）",
      sess.ok && sess.data.state?.model?.id === target.id && afterSess.defaultModel !== target.id && afterSess.defaultModel === before.defaultModel,
      JSON.stringify({ was: before.defaultModel, now: afterSess.defaultModel, target: target.id }));
    const other = mods.find((m) => m.id !== target.id);
    const pers = await h.call("model.set", { provider: other.provider, modelId: other.id, persist: true });
    const afterPers = (await h.call("settings.get")).data.global ?? {};
    expect("model.set persist:true 写进全局默认", pers.ok && afterPers.defaultModel === other.id && afterPers.defaultProvider === other.provider,
      JSON.stringify(pers.error ?? afterPers));
    expect("model.set persist 非布尔 → bad_args", (await h.call("model.set", { provider: other.provider, modelId: other.id, persist: 1 })).error?.code === "bad_args");
  }
  expect("model.cycle 非法 direction → bad_args", (await h.call("model.cycle", { direction: "sideways" })).error?.code === "bad_args");
  const lv = await h.call("thinking.levels");
  expect("thinking.levels 带 supportsThinking", lv.ok && Array.isArray(lv.data.levels) && typeof lv.data.supportsThinking === "boolean", JSON.stringify(lv.error ?? lv.data));
  // ---- 目录刷新：SDK 的 errors 是 Map，不能 JSON.stringify（会变 {}）----
  const rf = await h.call("auth.refreshModels");
  expect("auth.refreshModels 返回 { aborted:boolean, errors:{providerId:string} }",
    rf.ok && typeof rf.data.result?.aborted === "boolean" && rf.data.result?.errors && typeof rf.data.result.errors === "object" &&
      Object.values(rf.data.result.errors).every((m) => typeof m === "string"),
    JSON.stringify(rf.error ?? rf.data));
  const { wireRefresh } = await import("../../app/src/main/assets/guest/sdk-host/commands/auth.mjs");
  const wired = wireRefresh({ aborted: false, errors: new Map([["openrouter", new Error("fetch failed")], ["x", "plain"]]) });
  expect("wireRefresh：Map<id, Error> 摊成 { id: message }（修前是 {}）",
    wired.errors.openrouter === "fetch failed" && wired.errors.x === "plain" && wired.aborted === false, JSON.stringify(wired));
  expect("wireRefresh：缺字段不炸", JSON.stringify(wireRefresh(undefined)) === '{"aborted":false,"errors":{}}');
  const cs = await h.call("cache.status");
  expect("cache.status 有 mode 与 status 字段", cs.ok && typeof cs.data.mode === "string" && "status" in cs.data, JSON.stringify(cs.error ?? cs.data));
  const cm = await h.call("cache.setMode", { mode: cs.data?.mode ?? "off" });
  expect("cache.setMode 设回原值", cm.ok && cm.data.mode === cs.data.mode, JSON.stringify(cm.error ?? cm.data));
  expect("cache.setMode 非法值被拒绝（SDK 自己不校验）", (await h.call("cache.setMode", { mode: "definitely-not-a-mode" })).error?.code === "bad_args");
  expect("非法值没有落进设置", (await h.call("cache.status")).data.mode === cs.data.mode);
  const ac = await h.call("session.abortCompaction");
  expect("session.abortCompaction 没在压缩时也不报错", ac.ok && ac.data.wasCompacting === false);
  expect("session.abortBranchSummary 无事可做不报错", (await h.call("session.abortBranchSummary")).ok);
  const sp = await h.call("session.systemPrompt");
  expect("session.systemPrompt 返回非空文本", sp.ok && typeof sp.data.text === "string" && sp.data.text.length > 50);
  const ct = await h.call("tools.callable");
  expect("tools.callable 是名字数组", ct.ok && Array.isArray(ct.data.names));
  const qm = await h.call("queue.messages");
  expect("queue.messages 空队列", qm.ok && qm.data.steering.length === 0 && qm.data.followUp.length === 0);
  const ej = await h.call("session.exportJsonl", {});
  expect("session.exportJsonl 默认路径（工作目录）", ej.ok && existsSync(ej.data.path), JSON.stringify(ej.error ?? ej.data));
  expect("session.exportJsonl 拒绝工作目录之外", (await h.call("session.exportJsonl", { path: "/tmp/escape.jsonl" })).error?.code === "bad_args");
  expect("session.bugReportCancel 没有在跑时返回 wasRunning:false", (await h.call("session.bugReportCancel")).data?.wasRunning === false);
  const snap2 = await h.call("session.snapshot");
  expect("快照带 routedModel（无虚拟选择为 null）与 scopedModelCount", snap2.ok && snap2.data.routedModel === null && snap2.data.scopedModelCount === 0, JSON.stringify(snap2.data).slice(0, 160));

  // ---- 6d. models.json 事务：增改删 / 非法回滚（SDK 自己当校验器） ----
  const mc0 = await h.call("models.config.get");
  // 文件不是"初始没有"了：上面为了绕过 prompt 预检写了一份（probe-local）。要验的是
  // 「读回来的就是磁盘上那份」，以及后面的增改删都写在它之上。
  expect("models.config.get 读回启动时写的那份", mc0.ok && mc0.data.exists === true && mc0.data.error === null && mc0.data.config?.providers?.["probe-local"], JSON.stringify(mc0.error ?? mc0.data).slice(0, 200));
  const good = { baseUrl: "http://127.0.0.1:1/v1", apiKey: "k", api: "openai-completions", models: [{ id: "m1", name: "M1" }] };
  const mcSet = await h.call("models.config.setProvider", { id: "mine", provider: good });
  expect("models.config.setProvider 新增", mcSet.ok && mcSet.data.providers.includes("mine"), JSON.stringify(mcSet.error ?? mcSet.data));
  const ml2 = await h.call("model.list");
  expect("新增的自定义模型立刻出现在 model.list", JSON.stringify(ml2.data).includes('"m1"'), JSON.stringify(ml2.error ?? ml2.data).slice(0, 120));
  const fileOnDisk = () => readFileSync(join(h.agentDir, "models.json"), "utf8");
  const okText = fileOnDisk();
  const badSet = await h.call("models.config.setProvider", { id: "mine", provider: { baseUrl: 5 } });
  expect("非法配置被拒绝，且原话来自 SDK 校验（精确到字段）", badSet.error?.code === "rejected" && /providers\.mine\.baseUrl.*must be string/.test(badSet.error.message), JSON.stringify(badSet.error));
  expect("非法保存后磁盘上仍是上一份能用的配置", fileOnDisk() === okText);
  expect("回滚之后自定义模型仍可用", JSON.stringify((await h.call("model.list")).data).includes('"m1"'));
  const keep = JSON.parse(okText);
  writeFileSync(join(h.agentDir, "models.json"), JSON.stringify({ ...keep, futureField: { x: 1 } }));
  await h.call("models.config.setProvider", { id: "other", provider: { ...good, models: [{ id: "m2" }] } });
  expect("文件里其他顶层字段原样保留", JSON.parse(fileOnDisk()).futureField?.x === 1);
  expect("models.config.removeProvider", (await h.call("models.config.removeProvider", { id: "other" })).ok && !("other" in JSON.parse(fileOnDisk()).providers));
  expect("删不存在的 → not_found", (await h.call("models.config.removeProvider", { id: "ghost" })).error?.code === "not_found");
  writeFileSync(join(h.agentDir, "models.json"), "{ broken");
  expect("文件损坏时 setProvider 拒绝叠加", (await h.call("models.config.setProvider", { id: "z", provider: good })).error?.code === "rejected");
  expect("models.config.get 报出 SDK 的解析错误", /Failed to parse models.json/.test((await h.call("models.config.get")).data.error ?? ""));
  expect("整份 set 可以修好损坏的文件", (await h.call("models.config.set", { config: { providers: {} } })).ok);
  expect("models.config.setProvider 缺 id → bad_args", (await h.call("models.config.setProvider", { provider: good })).error?.code === "bad_args");
  // ---- 6d-probe. models.config.probe：上游模型列表拉取（OpenAI + /v1 回退 / Anthropic / Gemini / 错误处理） ----
  const probeSrv = createServer((req, res) => {
    if (req.url === "/v1/models" && req.headers.authorization === "Bearer probe-key") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        data: [
          {
            id: "deepseek-r1",
            name: "DeepSeek R1",
            context_length: 131072,
            max_completion_tokens: 16384,
            supported_parameters: ["reasoning"],
            architecture: { input_modalities: ["text", "image"] },
          },
          { id: "deepseek-r1" },
          { id: "gpt-4o" },
        ],
      }));
      return;
    }
    if (req.url === "/anthropic/v1/models" && req.headers["x-api-key"] === "ant-key" && req.headers["anthropic-version"] === "2023-06-01") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ data: [{ id: "claude-sonnet-4-5", display_name: "Claude Sonnet 4.5" }] }));
      return;
    }
    if (req.url === "/gemini/v1beta/models" && req.headers["x-goog-api-key"] === "gem-key") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        models: [{ name: "models/gemini-2.5-pro", displayName: "Gemini 2.5 Pro", inputTokenLimit: 1048576, outputTokenLimit: 65536 }],
      }));
      return;
    }
    if (req.url === "/azure/models?api-version=2024-06-01") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ data: [{ id: "gpt-4o-azure" }] }));
      return;
    }
    if (req.url === "/unauth/models") {
      res.writeHead(401, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: { message: "invalid api key" } }));
      return;
    }
    res.writeHead(404, { "content-type": "application/json" });
    res.end(JSON.stringify({ error: "not found" }));
  });
  await new Promise((r) => probeSrv.listen(0, "127.0.0.1", r));
  const probeBase = `http://127.0.0.1:${probeSrv.address().port}`;
  try {
    const pOai = await h.call("models.config.probe", { baseUrl: probeBase, api: "openai-completions", apiKey: "probe-key" });
    expect(
      "models.config.probe：OpenAI /models 404 自动回退 /v1/models 并解析元数据去重",
      pOai.ok &&
        pOai.data.endpoint === `${probeBase}/v1/models` &&
        pOai.data.models.length === 2 &&
        pOai.data.models[0].id === "deepseek-r1" &&
        pOai.data.models[0].contextWindow === 131072 &&
        pOai.data.models[0].maxTokens === 16384 &&
        pOai.data.models[0].reasoning === true &&
        pOai.data.models[0].acceptsImages === true,
      JSON.stringify(pOai.error ?? pOai.data),
    );
    const pAnt = await h.call("models.config.probe", { baseUrl: `${probeBase}/anthropic`, api: "anthropic-messages", apiKey: "ant-key" });
    expect(
      "models.config.probe：Anthropic x-api-key + display_name",
      pAnt.ok && pAnt.data.models.length === 1 && pAnt.data.models[0].id === "claude-sonnet-4-5" && pAnt.data.models[0].name === "Claude Sonnet 4.5",
      JSON.stringify(pAnt.error ?? pAnt.data),
    );
    const pGem = await h.call("models.config.probe", { baseUrl: `${probeBase}/gemini`, api: "google-generative-ai", apiKey: "gem-key" });
    expect(
      "models.config.probe：Gemini 剥离 models/ 前缀与上下文字段",
      pGem.ok && pGem.data.models.length === 1 && pGem.data.models[0].id === "gemini-2.5-pro" && pGem.data.models[0].contextWindow === 1048576,
      JSON.stringify(pGem.error ?? pGem.data),
    );
    const pAzure = await h.call("models.config.probe", { baseUrl: `${probeBase}/azure?api-version=2024-06-01`, api: "azure-openai-responses", apiKey: "az-key" });
    expect(
      "models.config.probe：带 query 参数的 Base URL 正确拼接 /models 并保留查询串",
      pAzure.ok && pAzure.data.endpoint === `${probeBase}/azure/models?api-version=2024-06-01` && pAzure.data.models[0]?.id === "gpt-4o-azure",
      JSON.stringify(pAzure.error ?? pAzure.data),
    );
    const p401 = await h.call("models.config.probe", { baseUrl: `${probeBase}/unauth`, apiKey: "wrong" });
    expect("models.config.probe：401 鉴权失败直接拒绝", p401.error?.code === "rejected" && /401/.test(p401.error.message), JSON.stringify(p401.error));
    const pBed = await h.call("models.config.probe", { baseUrl: probeBase, api: "bedrock-converse-stream" });
    expect("models.config.probe：Bedrock 协议明确返回 unsupported", pBed.error?.code === "unsupported", JSON.stringify(pBed.error));
  } finally {
    probeSrv.close();
  }

  // ---- 6d-thinking. 上游 reasoning_levels 解析 + thinkingLevelMap 端到端校验（对齐 Pi SDK 1.7.0） ----
  {
    const { parseProbedModels } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/commands/modelconfig.mjs", import.meta.url).href
    );
    const { supportedThinkingLevelsOf } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/commands/model.mjs", import.meta.url).href
    );
    const parsed = parseProbedModels({
      data: [
        { id: "claude-opus-4-6", reasoning_levels: ["high", "max"] },
        { id: "gpt-5.4", supported_reasoning_levels: [{ effort: "medium" }, { effort: "high" }, { effort: "xhigh" }] },
        { id: "gemini-3-pro", reasoning_levels: ["none", "low", "high", "max"] },
        { id: "qwen-ultra", reasoning_levels: ["disabled", "high", "ultra"] },
        { id: "custom-tiers", reasoning_levels: ["light", "balanced", "deep"] },
        { id: "direct-map", thinkingLevelMap: { off: null, high: "deep", max: "max" } },
      ],
    });
    const byId = Object.fromEntries(parsed.map((m) => [m.id, m]));
    expect(
      "parseProbedModels：reasoning_levels [high, max] 自动标记推理并生成 thinkingLevelMap.max",
      byId["claude-opus-4-6"]?.reasoning === true &&
        byId["claude-opus-4-6"]?.thinkingLevelMap?.max === "max" &&
        JSON.stringify(byId["claude-opus-4-6"]?.thinkingLevels) === JSON.stringify(["off", "minimal", "low", "medium", "high", "max"]) &&
        byId["claude-opus-4-6"]?.thinkingDegraded === null &&
        byId["claude-opus-4-6"]?.thinkingUnmapped === null,
      JSON.stringify(byId["claude-opus-4-6"]),
    );
    expect(
      "parseProbedModels：supported_reasoning_levels [{effort}] 正确识别 xhigh",
      byId["gpt-5.4"]?.reasoning === true &&
        byId["gpt-5.4"]?.thinkingLevelMap?.xhigh === "xhigh" &&
        byId["gpt-5.4"]?.thinkingLevels?.includes("xhigh"),
      JSON.stringify(byId["gpt-5.4"]),
    );
    expect(
      "parseProbedModels：none 映射为 off: none，同时保留 max",
      byId["gemini-3-pro"]?.thinkingLevelMap?.off === "none" &&
        byId["gemini-3-pro"]?.thinkingLevelMap?.max === "max",
      JSON.stringify(byId["gemini-3-pro"]),
    );
    expect(
      "parseProbedModels：disabled 视为 off 不报未映射；ultra 降级至 high 并记录 thinkingDegraded",
      byId["qwen-ultra"]?.reasoning === true &&
        byId["qwen-ultra"]?.thinkingLevelMap === null &&
        JSON.stringify(byId["qwen-ultra"]?.thinkingDegraded) === JSON.stringify(["ultra→high"]) &&
        byId["qwen-ultra"]?.thinkingUnmapped === null,
      JSON.stringify(byId["qwen-ultra"]),
    );
    expect(
      "parseProbedModels：light/balanced/deep 记入 thinkingUnmapped 并保留默认 5 档",
      byId["custom-tiers"]?.reasoning === true &&
        byId["custom-tiers"]?.thinkingLevelMap === null &&
        JSON.stringify(byId["custom-tiers"]?.thinkingLevels) === JSON.stringify(["off", "minimal", "low", "medium", "high"]) &&
        JSON.stringify(byId["custom-tiers"]?.thinkingUnmapped) === JSON.stringify(["light", "balanced", "deep"]),
      JSON.stringify(byId["custom-tiers"]),
    );
    expect(
      "parseProbedModels：直接透传上游 thinkingLevelMap（含 null 隐藏与自定义 wire 字符串）",
      byId["direct-map"]?.reasoning === true &&
        byId["direct-map"]?.thinkingLevelMap?.off === null &&
        byId["direct-map"]?.thinkingLevelMap?.high === "deep" &&
        byId["direct-map"]?.thinkingLevelMap?.max === "max" &&
        JSON.stringify(byId["direct-map"]?.thinkingLevels) === JSON.stringify(["minimal", "low", "medium", "high", "max"]),
      JSON.stringify(byId["direct-map"]),
    );

    // 验证 model.mjs 的 fallback 算法与真实 Pi SDK 1.7.0 getSupportedThinkingLevels 100% 等价
    expect(
      "supportedThinkingLevelsOf fallback：仅含 {max:max} 时保留完整 6 档（不丢 minimal..high）",
      JSON.stringify(supportedThinkingLevelsOf({ reasoning: true, thinkingLevelMap: { max: "max" } }, null)) ===
        JSON.stringify(["off", "minimal", "low", "medium", "high", "max"]),
    );
    expect(
      "supportedThinkingLevelsOf fallback：null 正确隐藏对应档位，且非推理模型返回 []",
      JSON.stringify(supportedThinkingLevelsOf({ reasoning: true, thinkingLevelMap: { off: null, minimal: null, xhigh: "xhigh", max: "max" } }, null)) ===
        JSON.stringify(["low", "medium", "high", "xhigh", "max"]) &&
        JSON.stringify(supportedThinkingLevelsOf({ reasoning: false, thinkingLevelMap: { max: "max" } }, null)) === "[]",
    );

    // 真实 Pi SDK 1.7.0 端到端：写入带 thinkingLevelMap.max 的自定义模型 → model.list 与 thinking.levels 均出现 max 且可切换
    const setMax = await h.call("models.config.setProvider", {
      id: "thinking-e2e",
      provider: {
        baseUrl: "http://127.0.0.1:1/v1",
        api: "openai-completions",
        apiKey: "dummy-k",
        models: [
          {
            id: "max-model",
            reasoning: true,
            thinkingLevelMap: { max: "max", xhigh: "xhigh" },
          },
        ],
      },
    });
    expect("models.config.setProvider 支持写入 thinkingLevelMap（Pi SDK 1.7.0 校验通过）", setMax.ok, JSON.stringify(setMax.error));
    const listAfterMax = await h.call("model.list", { all: true, provider: "thinking-e2e" });
    const maxEntry = listAfterMax.data?.models?.find((m) => m.id === "max-model");
    expect(
      "model.list 对带 thinkingLevelMap 的自定义模型返回完整 7 档（含 xhigh/max）",
      JSON.stringify(maxEntry?.supportedThinkingLevels) === JSON.stringify(["off", "minimal", "low", "medium", "high", "xhigh", "max"]),
      JSON.stringify(maxEntry),
    );
    const prevModel = (await h.call("state.get")).data?.state?.model;
    const swMax = await h.call("model.set", { provider: "thinking-e2e", modelId: "max-model" });
    const lvMax = await h.call("thinking.levels");
    const setLvMax = await h.call("thinking.set", { level: "max" });
    expect(
      "切到自定义 max 模型后 thinking.levels 含 xhigh/max 且 thinking.set(max) 成功",
      swMax.ok &&
        lvMax.ok &&
        lvMax.data?.levels?.includes("xhigh") &&
        lvMax.data?.levels?.includes("max") &&
        setLvMax.ok &&
        setLvMax.data?.state?.thinkingLevel === "max",
      JSON.stringify({ sw: swMax.error, lv: lvMax.data, set: setLvMax.data ?? setLvMax.error }),
    );
    if (prevModel?.provider && prevModel?.id) {
      await h.call("model.set", { provider: prevModel.provider, modelId: prevModel.id });
    }
    await h.call("models.config.removeProvider", { id: "thinking-e2e" });
  }

  // ---- 6d-enrich. JSONC 注释、反代多格式视觉/额度/价格探测、内置目录补全、matchCatalog 与热同步 ----
  {
    const {
      stripJsonComments,
      parseProbedModels,
      parseCostMetadata,
      enrichProbedModels,
    } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/commands/modelconfig.mjs", import.meta.url).href
    );

    const jsonc = `{
      // line comment with url
      "baseUrl": "https://example.com//v1/*not-comment*/",
      /* block
         comment */
      "ok": true
    }`;
    const parsedJsonc = JSON.parse(stripJsonComments(jsonc));
    expect(
      "stripJsonComments：正确剥离行/块注释且不破坏字符串里的 // 与 /*",
      parsedJsonc.baseUrl === "https://example.com//v1/*not-comment*/" && parsedJsonc.ok === true,
      JSON.stringify(parsedJsonc),
    );

    const probed = parseProbedModels({
      data: [
        {
          id: "global:deepseek-v4.1-flash-sg",
          name: "DeepSeek V4.1 Flash",
          supports_images: true,
          modalities: { input: ["text", "image"], output: ["text"] },
          limit: { context: 131072, output: 16384 },
          supports_reasoning: true,
          pricing: { prompt: "0.00000028", completion: "0.00000042", input_cache_read: "0.00000007" },
          inputLimits: { images: { resize: { maxWidth: 2000, maxHeight: 2000, maxBytes: 4718592, jpegQuality: 80 } } },
        },
        {
          id: "text-only-explicit",
          supports_images: false,
          supports_reasoning: false,
          cost: { input: 1, output: 2, cacheRead: 0.1, cacheWrite: 0.2, imageOutput: 10 },
        },
      ],
    });
    const pById = Object.fromEntries(probed.map((m) => [m.id, m]));
    expect(
      "parseProbedModels：识别 supports_images / modalities.input / limit / pricing(USD/token→1M) / inputLimits",
      pById["global:deepseek-v4.1-flash-sg"]?.acceptsImages === true &&
        pById["global:deepseek-v4.1-flash-sg"]?.reasoning === true &&
        pById["global:deepseek-v4.1-flash-sg"]?.contextWindow === 131072 &&
        pById["global:deepseek-v4.1-flash-sg"]?.maxTokens === 16384 &&
        pById["global:deepseek-v4.1-flash-sg"]?.cost?.input === 0.28 &&
        pById["global:deepseek-v4.1-flash-sg"]?.cost?.output === 0.42 &&
        pById["global:deepseek-v4.1-flash-sg"]?.cost?.cacheRead === 0.07 &&
        pById["global:deepseek-v4.1-flash-sg"]?.inputLimits?.images?.resize?.maxWidth === 2000,
      JSON.stringify(pById["global:deepseek-v4.1-flash-sg"]),
    );
    expect(
      "parseProbedModels：保留显式 false 与每百万 token cost（含 imageOutput）",
      pById["text-only-explicit"]?.acceptsImages === false &&
        pById["text-only-explicit"]?.reasoning === false &&
        pById["text-only-explicit"]?.cost?.imageOutput === 10 &&
        parseCostMetadata({ cost: { input: 3, output: 15 } })?.output === 15,
      JSON.stringify(pById["text-only-explicit"]),
    );

    const fakeCatalog = [
      {
        id: "claude-sonnet-4-5",
        name: "Claude Sonnet 4.5",
        provider: "anthropic",
        api: "anthropic-messages",
        input: ["text", "image"],
        reasoning: true,
        contextWindow: 200000,
        maxTokens: 64000,
        cost: { input: 3, output: 15, cacheRead: 0.3, cacheWrite: 3.75 },
        inputLimits: { images: { resize: { maxWidth: 2000, maxHeight: 2000 } } },
      },
      {
        id: "gpt-4o",
        name: "GPT-4o",
        provider: "openai",
        api: "openai-completions",
        input: ["text", "image"],
        reasoning: false,
        contextWindow: 128000,
        maxTokens: 16384,
      },
    ];
    const bareProbed = parseProbedModels({
      data: [
        { id: "global:claude-sonnet-4.5-sg" },
        { id: "openai/gpt-4o", supports_images: false, context_length: 64000 },
        { id: "gpt-4o-mini" },
      ],
    });
    const enriched = enrichProbedModels(bareProbed, fakeCatalog, { api: "anthropic-messages" });
    const eById = Object.fromEntries(enriched.map((m) => [m.id, m]));
    expect(
      "enrichProbedModels：剥离 global:/-sg 与点号版本差异命中内置目录并补全视觉/推理/上下文/价格/inputLimits",
      eById["global:claude-sonnet-4.5-sg"]?.acceptsImages === true &&
        eById["global:claude-sonnet-4.5-sg"]?.reasoning === true &&
        eById["global:claude-sonnet-4.5-sg"]?.contextWindow === 200000 &&
        eById["global:claude-sonnet-4.5-sg"]?.cost?.output === 15 &&
        eById["global:claude-sonnet-4.5-sg"]?.inputLimits?.images?.resize?.maxWidth === 2000 &&
        eById["global:claude-sonnet-4.5-sg"]?.metadataSource === "builtin" &&
        eById["global:claude-sonnet-4.5-sg"]?.matchedCatalogId === "anthropic/claude-sonnet-4-5",
      JSON.stringify(eById["global:claude-sonnet-4.5-sg"]),
    );
    expect(
      "enrichProbedModels：上游显式声明优先于内置目录（supports_images=false 与 64000 不被覆盖，缺失字段照常补全）",
      eById["openai/gpt-4o"]?.acceptsImages === false &&
        eById["openai/gpt-4o"]?.contextWindow === 64000 &&
        eById["openai/gpt-4o"]?.maxTokens === 16384 &&
        eById["openai/gpt-4o"]?.metadataSource === "merged",
      JSON.stringify(eById["openai/gpt-4o"]),
    );
    expect(
      "enrichProbedModels：严格防止跨型号误匹配（gpt-4o-mini 绝不误匹配 gpt-4o）",
      eById["gpt-4o-mini"]?.matchedCatalogId === null && eById["gpt-4o-mini"]?.acceptsImages === null,
      JSON.stringify(eById["gpt-4o-mini"]),
    );

    // 真实 RPC：models.config.matchCatalog + 保存后自动热同步当前会话模型能力（无需重启或重选 /model）
    const catMatch = await h.call("models.config.matchCatalog", { ids: ["openai/gpt-4o", "nonexistent-xyz-model"] });
    expect(
      "models.config.matchCatalog RPC 命中内置目录模型并带出视觉与上下文",
      catMatch.ok &&
        catMatch.data.matches.some((m) => m.id === "openai/gpt-4o" && m.acceptsImages === true && m.contextWindow > 0) &&
        !catMatch.data.matches.some((m) => m.id === "nonexistent-xyz-model"),
      JSON.stringify(catMatch.error ?? catMatch.data),
    );

    const hotPrev = (await h.call("session.snapshot")).data?.model;
    await h.call("models.config.setProvider", {
      id: "hot-sync-test",
      provider: {
        baseUrl: "http://127.0.0.1:1/v1",
        api: "openai-completions",
        apiKey: "dummy-k",
        models: [{ id: "vision-upgrade" }],
      },
    });
    await h.call("model.set", { provider: "hot-sync-test", modelId: "vision-upgrade" });
    const beforeHot = (await h.call("session.snapshot")).data?.model;
    await h.call("models.config.setProvider", {
      id: "hot-sync-test",
      provider: {
        baseUrl: "http://127.0.0.1:1/v1",
        api: "openai-completions",
        apiKey: "dummy-k",
        models: [{ id: "vision-upgrade", input: ["text", "image"], reasoning: true }],
      },
    });
    const afterHot = (await h.call("session.snapshot")).data?.model;
    expect(
      "models.config.setProvider 保存后自动热同步当前激活会话的模型能力（视觉/推理立即生效）",
      beforeHot?.id === "vision-upgrade" &&
        !beforeHot?.input?.includes("image") &&
        afterHot?.id === "vision-upgrade" &&
        afterHot?.input?.includes("image") &&
        afterHot?.reasoning === true,
      JSON.stringify({ before: beforeHot, after: afterHot }),
    );
    if (hotPrev?.provider && hotPrev?.id) {
      await h.call("model.set", { provider: hotPrev.provider, modelId: hotPrev.id });
    }
    await h.call("models.config.removeProvider", { id: "hot-sync-test" });
  }

  // ---- 6d-multitype. Pi 1.11.0 官方三类物理模型（chat / image / classifier）端到端对齐 ----
  {
    const badType = await h.call("model.list", { type: "embedding" });
    expect("model.list 非法 type → bad_args", badType.error?.code === "bad_args", JSON.stringify(badType.error));

    const multiSet = await h.call("models.config.setProvider", {
      id: "multi-type-e2e",
      provider: {
        baseUrl: "http://127.0.0.1:9/v1",
        api: "openai-completions",
        apiKey: "fake-multi-key",
        models: [
          { id: "shared-id", name: "Shared Chat", contextWindow: 128000, maxTokens: 4096 },
          {
            id: "shared-id",
            type: "image",
            name: "Shared Image",
            api: "openrouter-chat-images",
            input: ["text", "image"],
            output: ["image", "text"],
            cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, imageOutput: 30 },
          },
          {
            id: "sys-one-e2e",
            type: "classifier",
            name: "System One E2E",
            api: "typesafe-system-one",
            contextWindow: 32768,
            input: ["text", "image"],
            compat: { imageInput: "assets", sendImageOptInHeader: true },
          },
        ],
      },
    });
    expect("models.config.setProvider 支持 chat + image + classifier 同供应商混编与跨类型同 ID", multiSet.ok, JSON.stringify(multiSet.error));

    const chatOnly = await h.call("model.list", { all: true, provider: "multi-type-e2e" });
    const imgAll = await h.call("model.list", { all: true, provider: "multi-type-e2e", type: "image" });
    const imgAvail = await h.call("model.list", { provider: "multi-type-e2e", type: "image" });
    const clfAll = await h.call("model.list", { all: true, provider: "multi-type-e2e", type: "classifier" });
    const clfAvail = await h.call("model.list", { provider: "multi-type-e2e", type: "classifier" });

    expect(
      "model.list 默认只返回 chat 模型（image/classifier 绝不泄露进 /model）",
      chatOnly.ok &&
        chatOnly.data.models.length === 1 &&
        chatOnly.data.models[0].id === "shared-id" &&
        chatOnly.data.models[0].name === "Shared Chat",
      JSON.stringify(chatOnly.data ?? chatOnly.error),
    );
    expect(
      "model.list type:image 走官方 getModelsOfType / getAvailableOfType 返回生图模型",
      imgAll.ok &&
        imgAll.data.models.length === 1 &&
        imgAll.data.models[0].type === "image" &&
        imgAll.data.models[0].api === "openrouter-chat-images" &&
        Array.isArray(imgAll.data.models[0].output) &&
        imgAll.data.models[0].output.includes("text") &&
        imgAvail.ok &&
        imgAvail.data.models.length === 1 &&
        imgAvail.data.models[0].id === "shared-id",
      JSON.stringify({ imgAll: imgAll.data ?? imgAll.error, imgAvail: imgAvail.data ?? imgAvail.error }),
    );
    expect(
      "model.list type:classifier 走官方 getModelsOfType / getAvailableOfType 返回决策模型",
      clfAll.ok &&
        clfAll.data.models.length === 1 &&
        clfAll.data.models[0].type === "classifier" &&
        clfAll.data.models[0].api === "typesafe-system-one" &&
        clfAll.data.models[0].contextWindow === 32768 &&
        clfAvail.ok &&
        clfAvail.data.models.length === 1 &&
        clfAvail.data.models[0].id === "sys-one-e2e",
      JSON.stringify({ clfAll: clfAll.data ?? clfAll.error, clfAvail: clfAvail.data ?? clfAvail.error }),
    );

    const imgCatalogMatch = await h.call("models.config.matchCatalog", { ids: ["shared-id"], type: "image" });
    const clfCatalogMatch = await h.call("models.config.matchCatalog", { ids: ["sys-one-e2e"], type: "classifier" });
    expect(
      "models.config.matchCatalog 按 type 隔离匹配（image/classifier 绝不带出 reasoning 或 maxTokens）",
      imgCatalogMatch.ok &&
        imgCatalogMatch.data.matches.length === 1 &&
        imgCatalogMatch.data.matches[0].type === "image" &&
        imgCatalogMatch.data.matches[0].api === "openrouter-chat-images" &&
        imgCatalogMatch.data.matches[0].reasoning === null &&
        imgCatalogMatch.data.matches[0].maxTokens === null &&
        clfCatalogMatch.ok &&
        clfCatalogMatch.data.matches.length === 1 &&
        clfCatalogMatch.data.matches[0].type === "classifier" &&
        clfCatalogMatch.data.matches[0].api === "typesafe-system-one" &&
        clfCatalogMatch.data.matches[0].reasoning === null &&
        clfCatalogMatch.data.matches[0].maxTokens === null,
      JSON.stringify({ img: imgCatalogMatch.data ?? imgCatalogMatch.error, clf: clfCatalogMatch.data ?? clfCatalogMatch.error }),
    );

    await h.call("models.config.removeProvider", { id: "multi-type-e2e" });
  }

  // ---- 6d. 已加载资源与项目信任（对照 SDK：resource-loader / trust-manager / project-trust） ----
  mkdirSync(join(h.agentDir, "skills", "user-skill"), { recursive: true });
  writeFileSync(join(h.agentDir, "skills", "user-skill", "SKILL.md"), "---\nname: user-skill\ndescription: 用户级技能\n---\n正文\n");
  mkdirSync(join(h.agentDir, "prompts"), { recursive: true });
  writeFileSync(join(h.agentDir, "prompts", "user-prompt.md"), "---\ndescription: 用户级提示\nargument-hint: <x>\n---\n你好 $1\n");
  // 重载一完成就发 `catalog.changed`，并且 `catalog.commands` 立刻读到刚加的技能：
  // App 的命令面板靠这条事件刷新（此前四个重载入口各自忘了刷新，面板一直显示旧命令）。
  const resetEvt = h.waitFor(h.evt("ui.reset", () => true), 60000);
  const changed = h.waitFor(h.evt("catalog.changed", (d) => d.reason === "reload"), 60000);
  await h.call("session.reload", {}, 60000);
  expect("session.reload 之后发出 catalog.changed", !!(await changed.catch(() => null)));
  expect("session.reload 先发 ui.reset（官方 handleReloadCommand 先 resetExtensionUI）", !!(await resetEvt.catch(() => null)));
  const cat = await h.call("catalog.commands");
  expect("重载后命令表里立刻有新技能", cat.ok && cat.data.commands.some((c) => c.name === "skill:user-skill"), JSON.stringify(cat.error ?? cat.data?.commands?.map((c) => c.name)));
  const ld = await h.call("resources.loaded");
  const lx = ld.data?.extensions?.find((e) => (e.commands ?? []).some((c) => c.name === "probe-ping"));
  expect("resources.loaded：扩展带出它注册的命令 / 工具 / flag", ld.ok && lx && lx.tools.length > 0 && lx.flags.some((f) => f.name === "probe-mode" && f.type === "string"), JSON.stringify(ld.error ?? lx));
  const lsk = ld.data?.skills?.find((k) => k.name === "user-skill");
  expect("resources.loaded：技能带描述 / 路径 / 来源 / 是否禁止模型自动调用", lsk && lsk.description === "用户级技能" && lsk.filePath.endsWith("SKILL.md") && lsk.source?.scope === "user" && lsk.disableModelInvocation === false, JSON.stringify(lsk));
  const lpr = ld.data?.prompts?.find((p) => p.name === "user-prompt");
  expect("resources.loaded：提示模板带参数提示与正文预览", lpr && lpr.argumentHint === "<x>" && lpr.body.text.includes("你好") && lpr.body.truncated === false, JSON.stringify(lpr));
  expect("resources.loaded：诊断三类都是数组", ["skillDiagnostics", "promptDiagnostics", "themeDiagnostics", "extensionErrors", "extensionWarnings", "contextFiles", "appendSystemPrompt"].every((k) => Array.isArray(ld.data?.[k])));

  const ts0 = await h.call("project.trustState");
  expect("project.trustState：没有需要信任的项目资源 → 信任，来源 nothing-to-trust", ts0.ok && ts0.data.trusted === true && ts0.data.needsTrust === false && ts0.data.source === "nothing-to-trust" && ts0.data.entry === null, JSON.stringify(ts0.error ?? ts0.data));
  mkdirSync(join(h.work, ".pi", "skills", "proj-skill"), { recursive: true });
  writeFileSync(join(h.work, ".pi", "skills", "proj-skill", "SKILL.md"), "---\nname: proj-skill\ndescription: 项目级技能\n---\n正文\n");
  const ts1 = await h.call("project.trustState");
  expect("项目里出现 .pi/skills 且没表态 → 未信任并待询问", ts1.data?.needsTrust === true && ts1.data.undecided === true && ts1.data.trusted === false && ts1.data.source === "ask", JSON.stringify(ts1.data));
  const skillNames = async () => (await h.call("resources.loaded")).data.skills.map((k) => k.name);
  const trustYes = await h.call("project.trust", { trusted: true, remember: "folder" }, 60000);
  expect("project.trust folder：写进信任库，结论 true", trustYes.ok && trustYes.data.trusted === true && trustYes.data.entry?.decision === true && trustYes.data.entry?.inherited === false && trustYes.data.source === "store", JSON.stringify(trustYes.error ?? trustYes.data));
  expect("信任后**已在跑的会话**立刻加载项目技能（SettingsManager 信任态已更新）", (await skillNames()).includes("proj-skill"));
  const trustNo = await h.call("project.trust", { trusted: false, remember: "folder" }, 60000);
  expect("改为不信任 → 项目技能立刻卸掉", trustNo.ok && trustNo.data.trusted === false && !(await skillNames()).includes("proj-skill"));
  const trustSess = await h.call("project.trust", { trusted: true, remember: "session" }, 60000);
  expect("project.trust session：只管这一次，信任库里仍是上次的「不信任」", trustSess.data?.trusted === true && trustSess.data.source === "session" && trustSess.data.entry?.decision === false && (await skillNames()).includes("proj-skill"), JSON.stringify(trustSess.data));
  const trustReset = await h.call("project.trust", { trusted: false, remember: "reset" }, 60000);
  expect("project.trust reset：清掉记录，回到待询问", trustReset.data?.entry === null && trustReset.data.undecided === true && trustReset.data.trusted === false, JSON.stringify(trustReset.error ?? trustReset.data));
  const trustParent = await h.call("project.trust", { trusted: true, remember: "parent" }, 60000);
  expect("project.trust parent：记在父目录，本目录是「继承」", trustParent.ok && trustParent.data.trusted === true && trustParent.data.entry?.inherited === true && trustParent.data.entry.path === trustParent.data.parent, JSON.stringify(trustParent.error ?? trustParent.data));
  expect("「信任父目录」不能用于不信任 → bad_args", (await h.call("project.trust", { trusted: false, remember: "parent" })).error?.code === "bad_args");
  expect("未知 remember → bad_args", (await h.call("project.trust", { trusted: true, remember: "forever" })).error?.code === "bad_args");
  const tof = await h.call("project.trustOf", { cwds: [h.work, join(h.work, "nowhere"), "relative/x", 7] });
  expect("project.trustOf：每个绝对路径各给结论，相对路径与非字符串被忽略", tof.ok && Object.keys(tof.data.trust).length === 2 && tof.data.trust[h.work]?.trusted === true && tof.data.trust[h.work].source === "store" && typeof tof.data.trust[join(h.work, "nowhere")]?.undecided === "boolean", JSON.stringify(tof.error ?? tof.data));
  expect("project.trustOf：没有 cwds 也不报错", (await h.call("project.trustOf", {})).data?.trust && Object.keys((await h.call("project.trustOf", {})).data.trust).length === 0);
  const clearInh = await h.call("project.trust", { trusted: false, remember: "reset-inherited" }, 60000);
  expect("project.trust reset-inherited：清掉父目录那条记录", clearInh.ok && clearInh.data.entry === null && clearInh.data.undecided === true, JSON.stringify(clearInh.error ?? clearInh.data));
  expect("没有记录时 reset-inherited → bad_args", (await h.call("project.trust", { trusted: false, remember: "reset-inherited" })).error?.code === "bad_args");
  const settingsPath = join(h.agentDir, "settings.json");
  const settingsNow = JSON.parse(readFileSync(settingsPath, "utf8"));
  writeFileSync(settingsPath, JSON.stringify({ ...settingsNow, defaultProjectTrust: "always" }));
  const dfAlways = await h.call("project.trustState");
  expect("defaultProjectTrust=always：没表态也信任，来源 default", dfAlways.data?.trusted === true && dfAlways.data.undecided === false && dfAlways.data.source === "default" && dfAlways.data.defaultProjectTrust === "always", JSON.stringify(dfAlways.data));
  writeFileSync(settingsPath, JSON.stringify({ ...settingsNow, defaultProjectTrust: "never" }));
  const dfNever = await h.call("project.trustState");
  expect("defaultProjectTrust=never：没表态直接不信任，不再询问", dfNever.data?.trusted === false && dfNever.data.undecided === false && dfNever.data.source === "default", JSON.stringify(dfNever.data));
  writeFileSync(settingsPath, JSON.stringify(settingsNow));
  await h.call("project.trust", { trusted: false, remember: "reset" }, 60000);
  const setPolicyAlways = await h.call("settings.set", { method: "setDefaultProjectTrust", params: ["always"] }, 60000);
  const afterPolicyAlways = await h.call("project.trustState");
  expect(
    "settings.set setDefaultProjectTrust=always 立刻生效并加载项目资源",
    setPolicyAlways.ok && setPolicyAlways.data?.trusted === true && afterPolicyAlways.data?.trusted === true && afterPolicyAlways.data?.defaultProjectTrust === "always" && (await skillNames()).includes("proj-skill"),
    JSON.stringify({ set: setPolicyAlways.data, state: afterPolicyAlways.data }),
  );
  const setPolicyAsk = await h.call("settings.set", { method: "setDefaultProjectTrust", params: ["ask"] }, 60000);
  const afterPolicyAsk = await h.call("project.trustState");
  expect(
    "settings.set setDefaultProjectTrust=ask 立刻恢复待询问并卸掉项目资源",
    setPolicyAsk.ok && setPolicyAsk.data?.trusted === false && afterPolicyAsk.data?.undecided === true && !(await skillNames()).includes("proj-skill"),
    JSON.stringify({ set: setPolicyAsk.data, state: afterPolicyAsk.data }),
  );

  // ---- 6d2. 资源文件：读 / 改 / 建 / 删（位置表照 SDK resource-loader） ----
  {
    // 前面信任测试最后一步是「信任父目录」，项目层此刻可写。
    const skillPath = join(h.agentDir, "skills", "user-skill", "SKILL.md");
    const rd = await h.call("resources.file.read", { path: skillPath });
    expect("resources.file.read：技能文件带内容、指纹、类型、可写", rd.ok && rd.data.text.includes("用户级技能") && rd.data.kind === "skill" && rd.data.scope === "user" && rd.data.writable === true && typeof rd.data.mtimeMs === "number" && rd.data.rel === "user-skill/SKILL.md", JSON.stringify(rd.error ?? rd.data));
    const wr = await h.call("resources.file.write", { path: skillPath, text: rd.data.text.replace("正文", "改过的正文"), expectSize: rd.data.size, expectMtimeMs: rd.data.mtimeMs });
    expect("resources.file.write：指纹对得上就写，返回新指纹", wr.ok && readFileSync(skillPath, "utf8").includes("改过的正文"), JSON.stringify(wr.error ?? wr.data));
    const stale = await h.call("resources.file.write", { path: skillPath, text: "x", expectSize: rd.data.size, expectMtimeMs: rd.data.mtimeMs });
    expect("resources.file.write：文件被别处改过（指纹不符）→ busy，不盖", stale.error?.code === "busy" && readFileSync(skillPath, "utf8").includes("改过的正文"), JSON.stringify(stale.error ?? stale.data));
    for (const bad of [join(h.agentDir, "settings.json"), join(h.agentDir, "models.json"), join(h.agentDir, "auth.json"), join(h.agentDir, "sessions", "x.jsonl"), join(h.agentDir, "prompts", "sub", "a.md"), join(h.agentDir, "prompts", "a.txt"), join(h.agentDir, "themes", "a.md"), "/etc/passwd", join(h.agentDir, "skills", "..", "settings.json")]) {
      const w = await h.call("resources.file.write", { path: bad, text: "{}" });
      expect(`resources.file.write 拒绝白名单之外：${bad.replace(h.agentDir, "<agent>")}`, w.error?.code === "rejected", JSON.stringify(w.error ?? w.data));
    }
    const rdBad = await h.call("resources.file.read", { path: join(h.agentDir, "auth.json") });
    expect("resources.file.read 也不给读凭据", rdBad.error?.code === "rejected", JSON.stringify(rdBad.error ?? rdBad.data));

    const mk = async (args) => h.call("resources.file.create", { scope: "user", ...args });
    for (const [n, label] of [["Bad", "大写"], ["a--b", "连续连字符"], ["-a", "开头连字符"], ["a b", "空格"], ["", "空"]]) {
      expect(`新建技能：非法名（${label}）→ bad_args`, (await mk({ kind: "skill", name: n })).error?.code === "bad_args");
    }
    const sk = await mk({ kind: "skill", name: "made-skill" });
    expect("新建技能：写出带 name/description 的 SKILL.md", sk.ok && readFileSync(sk.data.path, "utf8").startsWith("---\nname: made-skill\ndescription:"), JSON.stringify(sk.error ?? sk.data));
    expect("新建同名 → rejected", (await mk({ kind: "skill", name: "made-skill" })).error?.code === "rejected");
    const pr = await mk({ kind: "prompt", name: "made-prompt" });
    const ex = await mk({ kind: "extension", name: "made-ext" });
    const cx = await mk({ kind: "context", name: "AGENTS.md" });
    const sy = await mk({ kind: "context", name: "SYSTEM.md" });
    expect("新建提示 / 扩展 / 上下文 / 系统提示：路径按 SDK 位置", pr.data?.path === join(h.agentDir, "prompts", "made-prompt.md") && ex.data?.path === join(h.agentDir, "extensions", "made-ext.ts") && cx.data?.path === join(h.agentDir, "AGENTS.md") && sy.data?.path === join(h.agentDir, "SYSTEM.md"), JSON.stringify([pr, ex, cx, sy].map((r) => r.error ?? r.data?.path)));
    expect("新建上下文：只认 AGENTS/CLAUDE/SYSTEM/APPEND_SYSTEM", (await mk({ kind: "context", name: "settings.json" })).error?.code === "bad_args");
    await h.call("session.reload", {}, 60000);
    const after = (await h.call("resources.loaded")).data;
    expect("新建的技能 / 提示 / 扩展 / 上下文 / 系统提示，pi 重载后真的加载了", after.skills.some((k) => k.name === "made-skill") && after.prompts.some((k) => k.name === "made-prompt") && after.extensions.some((e) => e.path.endsWith("made-ext.ts")) && after.contextFiles.some((f) => f.path === join(h.agentDir, "AGENTS.md")) && typeof after.systemPrompt === "string", JSON.stringify({ s: after.skills.map((k) => k.name), x: after.extensionErrors }));
    const dl = await h.call("resources.file.delete", { path: sk.data.path });
    expect("删技能：删掉整个技能目录", dl.ok && dl.data.removed === "directory" && !existsSync(dirname(sk.data.path)), JSON.stringify(dl.error ?? dl.data));
    const dp = await h.call("resources.file.delete", { path: pr.data.path });
    expect("删提示：只删文件", dp.ok && dp.data.removed === "file" && !existsSync(pr.data.path));
    for (const p of [ex.data.path, cx.data.path, sy.data.path]) await h.call("resources.file.delete", { path: p });
    expect("删不存在的 → not_found", (await h.call("resources.file.delete", { path: pr.data.path })).error?.code === "not_found");
    expect("删白名单之外 → rejected", (await h.call("resources.file.delete", { path: join(h.agentDir, "settings.json") })).error?.code === "rejected");

    // 项目层：未信任时不让动
    const projSkill = join(h.work, ".pi", "skills", "proj-skill", "SKILL.md");
    await h.call("project.trust", { trusted: false, remember: "session" }, 60000);
    const pw = await h.call("resources.file.write", { path: projSkill, text: "---\nname: proj-skill\ndescription: x\n---\n" });
    expect("项目未信任：改项目资源 → rejected", pw.error?.code === "rejected", JSON.stringify(pw.error ?? pw.data));
    expect("项目未信任：新建项目资源 → rejected", (await h.call("resources.file.create", { kind: "skill", scope: "project", name: "p2" })).error?.code === "rejected");
    await h.call("project.trust", { trusted: true, remember: "session" }, 60000);
    const pw2 = await h.call("resources.file.write", { path: projSkill, text: "---\nname: proj-skill\ndescription: 改了\n---\n" });
    expect("信任后可改项目资源", pw2.ok && readFileSync(projSkill, "utf8").includes("改了"), JSON.stringify(pw2.error ?? pw2.data));
    const pk = await h.call("resources.file.create", { kind: "context", scope: "project", name: "AGENTS.md" });
    expect("项目 AGENTS.md 放项目根（pi 从 cwd 往上找）", pk.ok && pk.data.path === join(h.work, "AGENTS.md"), JSON.stringify(pk.error ?? pk.data));
    const ps = await h.call("resources.file.create", { kind: "context", scope: "project", name: "SYSTEM.md" });
    expect("项目 SYSTEM.md 放 .pi 里", ps.ok && ps.data.path === join(h.work, ".pi", "SYSTEM.md"), JSON.stringify(ps.error ?? ps.data));
    for (const p of [pk.data.path, ps.data.path]) await h.call("resources.file.delete", { path: p });
  }

  // ---- 6e. 扩展 flag / 诊断 / 工具详情 ----
  const fl = await h.call("catalog.flags");
  const fm = fl.data?.flags?.find((f) => f.name === "probe-mode");
  expect("catalog.flags 列出扩展注册的 flag（类型/默认值/当前值）", fl.ok && fm?.type === "string" && fm.default === "fast" && fm.value === "fast", JSON.stringify(fl.error ?? fl.data));
  expect("catalog.setFlag 改字符串 flag", (await h.call("catalog.setFlag", { name: "probe-mode", value: "slow" })).ok && (await h.call("catalog.flags")).data.flags.find((f) => f.name === "probe-mode").value === "slow");
  expect("catalog.setFlag 类型不符 → bad_args", (await h.call("catalog.setFlag", { name: "probe-loud", value: "yes" })).error?.code === "bad_args");
  expect("catalog.setFlag 不存在 → not_found", (await h.call("catalog.setFlag", { name: "ghost", value: true })).error?.code === "not_found");
  const dg = await h.call("catalog.diagnostics");
  expect("catalog.diagnostics 三个数组", dg.ok && Array.isArray(dg.data.commands) && Array.isArray(dg.data.shortcuts) && Array.isArray(dg.data.resources), JSON.stringify(dg.error ?? Object.keys(dg.data ?? {})));
  const ctl = await h.call("catalog.tools");
  const tool0 = ctl.data?.all?.[0];
  expect("catalog.tools 带 exposure / sourceInfo / parameters", ctl.ok && tool0 && "exposure" in tool0 && tool0.sourceInfo && "parameters" in tool0 && Array.isArray(ctl.data.callable), JSON.stringify(tool0)?.slice(0, 160));

  // ---- 7. 进程内服务 ----------------------------------------------------
  const insp = async (source) => (await h.call("packages.inspect", { source })).data?.info;
  const iNpm = await insp("npm:@scope/pkg@1.2.3"), iRange = await insp("npm:pkg@^1.0.0"), iBare = await insp("npm:pkg");
  expect("packages.inspect：npm 的名字 / 版本 / 是否固定由官方解析器说了算", iNpm?.kind === "npm" && iNpm.name === "@scope/pkg" && iNpm.version === "1.2.3" && iNpm.pinned === true && iRange?.pinned === false && iBare?.version === null, JSON.stringify([iNpm, iRange, iBare]));
  const iGit = await insp("git:github.com/user/repo@v1"), iHttps = await insp("https://github.com/user/repo");
  expect("packages.inspect：git 与 ref（带 ref 即固定）", iGit?.kind === "git" && iGit.name === "github.com/user/repo" && iGit.version === "v1" && iGit.pinned === true && iHttps?.kind === "git" && iHttps.pinned === false, JSON.stringify([iGit, iHttps]));
  const iLocal = await insp("./local-pkg"), iNaked = await insp("some-name");
  expect("packages.inspect：没有 npm:/git 前缀的名字是本地路径", iLocal?.kind === "local" && iNaked?.kind === "local" && iNaked.name === "some-name", JSON.stringify([iLocal, iNaked]));
  const pk = await h.call("packages.list");
  expect("packages.list（进程内，不起子进程）", pk.ok && Array.isArray(pk.data.packages), JSON.stringify(pk.error));

  // 扩展事件总线桥：订阅 → 发事件 → App 收到原样转发的 bus 事件。
  const sub = await h.call("bus.subscribe", { names: ["probe:ping"] });
  expect("bus.subscribe", sub.ok && sub.data.subscribed.includes("probe:ping"), JSON.stringify(sub));
  await h.call("bus.emit", { name: "probe:ping", data: { n: 1 } });
  const busEvt = await h.waitFor(h.evt("bus", (d) => d.name === "probe:ping"), 5000).catch(() => null);
  expect("bus 事件原样转发给 App", busEvt?.data.data.n === 1, JSON.stringify(busEvt));

  // ---- 7b. 认证：供应商 / API Key / OAuth 登录 ----------------------------
  const provs = await h.call("auth.providers");
  const sso = provs.data?.providers?.find((p) => p.id === "probe-sso");
  expect("auth.providers 列出内置与扩展供应商（含认证方式）", provs.ok && provs.data.providers.length > 20 && sso?.methods.some((m) => m.type === "oauth" && m.name === "Probe SSO"), JSON.stringify(provs.error ?? sso));
  const anth = provs.data.providers.find((p) => p.id === "anthropic");
  expect("内置供应商带 api_key 方式", anth?.methods.some((m) => m.type === "api_key"));
  expect("auth.providers 带 usingSubscription（订阅 ≠ 任意 OAuth）", provs.data.providers.every((p) => typeof p.usingSubscription === "boolean"));

  const setKey = await h.call("auth.setApiKey", { providerId: "openai", apiKey: "sk-test-123" });
  expect("auth.setApiKey", setKey.ok && setKey.data.provider.configured === true, JSON.stringify(setKey.error ?? setKey.data));
  const creds = await h.call("auth.credentials");
  expect("凭据列表里有它", creds.ok && creds.data.credentials.some((c) => c.providerId === "openai" && c.type === "api_key"));
  const authFile = join(h.root, "agent", "auth.json");
  expect("API Key 落盘到 auth.json（不是仅本次运行）", existsSync(authFile) && readFileSync(authFile, "utf8").includes("sk-test-123"));
  const rmKey = await h.call("auth.removeApiKey", { providerId: "openai" });
  expect("auth.removeApiKey", rmKey.ok && !(await h.call("auth.credentials")).data.credentials.some((c) => c.providerId === "openai"));
  const badKey = await h.call("auth.setApiKey", { providerId: "no-such", apiKey: "x" });
  expect("未知供应商 → not_found", !badKey.ok && badKey.error.code === "not_found");
  const noOauth = await h.call("auth.login", { providerId: "deepseek", type: "oauth" });
  expect("供应商不支持的登录方式 → unsupported", !noOauth.ok && noOauth.error.code === "unsupported", JSON.stringify(noOauth));

  // OAuth 全流程：事件（链接/进度）→ 向 App 提问 → 完成
  const loginP = h.call("auth.login", { providerId: "probe-sso", loginId: "L1" }, 20000);
  const authEvt = await h.waitFor(h.evt("auth.event", (d) => d.event.type === "auth_url"), 10000);
  expect("auth.event 带授权链接", authEvt.data.loginId === "L1" && authEvt.data.event.url === "https://probe.invalid/authorize");
  const login = await loginP;
  expect("auth.login 完成并返回新状态", login.ok && login.data.credentialType === "oauth" && login.data.provider.configured === true, JSON.stringify(login.error ?? login.data));
  expect("OAuth 凭据在凭据列表里", (await h.call("auth.credentials")).data.credentials.some((c) => c.providerId === "probe-sso" && c.type === "oauth"));
  await h.waitFor(h.evt("auth.changed", (d) => d.action === "login"), 3000);
  expect("登录后发 auth.changed", true);

  // 取消：登录卡在 prompt 之后的等待里，auth.cancel 能中止
  globalThis.__authAnswer = "never";
  await h.call("auth.logout", { providerId: "probe-sso" });
  const loginC = h.call("auth.login", { providerId: "probe-sso", loginId: "L2" }, 20000);
  await h.waitFor(h.evt("auth.event", (d) => d.loginId === "L2"), 10000);
  await new Promise((r) => setTimeout(r, 200));
  const dup = await h.call("auth.login", { providerId: "probe-sso", loginId: "L3" });
  expect("同一供应商同时只允许一个登录 → busy", !dup.ok && dup.error.code === "busy", JSON.stringify(dup));
  const cancel = await h.call("auth.cancel", { loginId: "L2" });
  const cancelled = await loginC;
  expect("auth.cancel 中止进行中的登录", cancel.data.cancelled === true && !cancelled.ok && cancelled.error.message.includes("取消"), JSON.stringify(cancelled));
  const out = await h.call("auth.logout", { providerId: "probe-sso" });
  expect("auth.logout", out.ok && !(await h.call("auth.credentials")).data.credentials.some((c) => c.providerId === "probe-sso"));
  globalThis.__authAnswer = undefined;

  // ---- 7c. 包：装 / 资源清单 / 开关 / 卸 --------------------------------------
  const pkgDir = join(h.root, "probe-pkg");
  mkdirSync(pkgDir, { recursive: true });
  writeFileSync(join(pkgDir, "package.json"), JSON.stringify({ name: "probe-pkg", version: "1.0.0", pi: { extensions: ["./ext.mjs"] } }));
  writeFileSync(join(pkgDir, "ext.mjs"), "export default function () {}\n");
  const inst = await h.call("packages.install", { source: pkgDir, opId: "P1" }, 120000);
  expect("packages.install（本地目录包）", inst.ok && inst.data.packages.some((p) => p.installedPath === pkgDir), JSON.stringify(inst.error ?? inst.data));
  // 同一拍发出多个，至少有一个得到 busy（单发第二个会和第一个的完成赛跑，本地包的 update 几乎瞬间结束）。
  const ops = await Promise.all(["P2", "P3", "P4", "P5"].map((opId) => h.call("packages.update", { opId }, 60000)));
  const busyOp2 = ops.find((r) => !r.ok) ?? ops[ops.length - 1];
  expect("包操作互斥：并发的后来者 → busy", !busyOp2.ok && busyOp2.error.code === "busy", JSON.stringify(ops));

  const res = await h.call("resources.list", {}, 120000);
  const extItems = (res.data?.global ?? []).flatMap((g) => g.subgroups).filter((s) => s.type === "extensions").flatMap((s) => s.items);
  const pkgExt = extItems.find((i) => i.path.endsWith("probe-pkg/ext.mjs"));
  expect("resources.list 列出包里的扩展且默认启用", res.ok && pkgExt?.enabled === true, JSON.stringify(res.error ?? extItems.map((i) => i.path)));
  expect("resources.list 带内置扩展（mcp 等）", extItems.some((i) => /builtin:mcp|mcp/.test(i.path)));
  const tog = await h.call("resources.toggle", { scope: "global", type: "extensions", path: pkgExt.path }, 120000);
  const afterTog = tog.data?.global?.flatMap((g) => g.subgroups).flatMap((s) => s.items).find((i) => i.path === pkgExt.path);
  expect("resources.toggle 关掉，并返回写完之后的清单", tog.ok && tog.data.enabled === false && afterTog?.enabled === false, JSON.stringify(tog.error ?? tog.data?.enabled));
  expect("开关写进了 settings.json（pi config 同款规则）", readFileSync(join(h.agentDir, "settings.json"), "utf8").includes("-"));
  const togBad = await h.call("resources.toggle", { scope: "global", type: "extensions", path: "/no/such" }, 60000);
  expect("toggle 不存在的资源 → not_found", !togBad.ok && togBad.error.code === "not_found");

  const rm = await h.call("packages.remove", { source: inst.data.packages.find((p) => p.installedPath === pkgDir).source }, 120000);
  expect("packages.remove", rm.ok && !rm.data.packages.some((p) => p.installedPath === pkgDir), JSON.stringify(rm.error ?? rm.data));

  // ---- 7d. MCP：增 / 检测 / 启停 / 删 / 登录的拒绝路径 ----------------------
  const mcpAdd = await h.call("mcp.add", { name: "echo", command: "node", args: [join(here, "fixtures/mcp-echo.mjs")] }, 60000);
  expect("mcp.add（stdio）写进 mcp.json", mcpAdd.ok && readFileSync(join(h.agentDir, "mcp.json"), "utf8").includes('"echo"'), JSON.stringify(mcpAdd.error ?? mcpAdd.data));
  const addBoth = await h.call("mcp.add", { name: "x", command: "a", url: "http://b" });
  expect("mcp.add 同时给 url 和 command → bad_args", !addBoth.ok && addBoth.error.code === "bad_args");
  const cfg = await h.call("mcp.servers");
  const cfgEcho = cfg.data?.servers?.find((x) => x.name === "echo");
  expect("mcp.servers 只读配置、不连接（带来源 / 暴露方式 / 启停 / OAuth状态）", cfg.ok && cfgEcho?.enabled === true && typeof cfgEcho.exposure === "string" && typeof cfgEcho.oauthSignedIn === "boolean" && cfgEcho.scope, JSON.stringify(cfg.error ?? cfg.data));
  const mcpList = await h.call("mcp.list", {}, 120000);
  const echo = mcpList.data?.servers?.find((s) => s.name === "echo");
  expect("mcp.list 真连上了服务器并列出工具", mcpList.ok && echo?.state === "connected" && echo.tools.includes("echo"), JSON.stringify(mcpList.error ?? mcpList.data));
  const mcpOff = await h.call("mcp.update", { name: "echo", enabled: false });
  expect("mcp.update 停用", mcpOff.ok);
  expect("停用后 mcp.list 不再连它", (await h.call("mcp.list", {}, 60000)).data.servers.find((s) => s.name === "echo")?.state === "disabled");
  const mcpExp = await h.call("mcp.update", { name: "echo", enabled: true, exposure: "direct" });
  expect("mcp.update 改暴露方式", mcpExp.ok && readFileSync(join(h.agentDir, "mcp.json"), "utf8").includes("direct"));
  const mcpBadExp = await h.call("mcp.update", { name: "echo", exposure: "nope" });
  expect("非法暴露方式 → bad_args", !mcpBadExp.ok && mcpBadExp.error.code === "bad_args");
  const mcpLogin = await h.call("mcp.login", { name: "echo" }, 30000);
  expect("stdio 服务器没有 OAuth → unsupported", !mcpLogin.ok && mcpLogin.error.code === "unsupported", JSON.stringify(mcpLogin));
  const mcpMissing = await h.call("mcp.update", { name: "ghost", enabled: false });
  expect("未知服务器 → not_found", !mcpMissing.ok && mcpMissing.error.code === "not_found");
  const mcpRm = await h.call("mcp.remove", { name: "echo" }, 60000);
  expect("mcp.remove", mcpRm.ok && !readFileSync(join(h.agentDir, "mcp.json"), "utf8").includes('"echo"'));
  const mcpSave = await h.call("mcp.save", { name: "saved-srv", config: { command: "node", args: [join(here, "fixtures/mcp-echo.mjs")] } });
  expect("mcp.save 经官方校验落盘", mcpSave.ok && (await h.call("mcp.servers")).data.servers.some((s) => s.name === "saved-srv"), JSON.stringify(mcpSave.error ?? mcpSave.data));
  const mcpBadSave = await h.call("mcp.save", { name: "bad*name", config: { command: "node" } });
  expect("mcp.save 非法配置被官方 rejected", !mcpBadSave.ok && mcpBadSave.error.code === "rejected", JSON.stringify(mcpBadSave));
  const mcpImp = await h.call("mcp.import", { text: JSON.stringify({ mcpServers: { imp1: { url: "https://example.com/mcp" }, "saved_srv": { url: "https://dup.example/mcp" } } }) });
  expect("mcp.import 新增不冲突项并跳过重名项", mcpImp.ok && mcpImp.data.added.includes("imp1") && mcpImp.data.skipped.length === 1, JSON.stringify(mcpImp));
  const mcpCodemodeOff = await h.call("mcp.setAutoEnableCodemode", { enabled: false });
  expect("mcp.setAutoEnableCodemode 读写", mcpCodemodeOff.ok && (await h.call("mcp.servers")).data.autoEnableCodemode === false);
  await h.call("mcp.setAutoEnableCodemode", { enabled: true });
  await h.call("mcp.remove", { name: "saved-srv" }, 60000);
  await h.call("mcp.remove", { name: "imp1" }, 60000);

  // ---- 7e. 设置 ---------------------------------------------------------------
  const st0 = await h.call("settings.get");
  expect("settings.get 给有效 / 全局 / 项目三份", st0.ok && typeof st0.data.effective === "object" && "global" in st0.data && "project" in st0.data, JSON.stringify(st0.error));
  const st1 = await h.call("settings.set", { method: "setDefaultThinkingLevel", params: ["high"] });
  expect("settings.set 调的是 SDK 的 setter，立刻反映在有效设置里", st1.ok && st1.data.effective.defaultThinkingLevel === "high", JSON.stringify(st1.error ?? st1.data?.effective));
  expect("并落盘到 settings.json", readFileSync(join(h.agentDir, "settings.json"), "utf8").includes('"high"'));
  const st2 = await h.call("settings.set", { method: "setCompactionEnabled", params: [false] });
  expect("嵌套设置（compaction.enabled）也能写", st2.ok && st2.data.effective.compaction?.enabled === false, JSON.stringify(st2.data?.effective?.compaction));
  const stBad = await h.call("settings.set", { method: "flush", params: [] });
  expect("非 set 开头的方法被拒（不是任意调用口）", !stBad.ok && stBad.error.code === "bad_args");
  const stGhost = await h.call("settings.set", { method: "setNoSuchThing", params: [] });
  expect("不存在的设置方法 → bad_args", !stGhost.ok && stGhost.error.code === "bad_args");

  // ---- 7. cwd 跟着会话走：换项目不重启宿主 ------------------------------------
  const other = join(h.root, "other-project");
  mkdirSync(other, { recursive: true });
  const bounce = async (cmd, args) => {
    const m = h.frames.length;
    const call = h.call(cmd, args, 60000);
    const surf = await h.waitFor((f) => h.frames.indexOf(f) >= m && h.evt("ui.surface", (d) => d.mode === "custom")(f), 20000);
    await h.call("ui.close", { surfaceId: surf.data.surfaceId });
    return call;
  };
  const here0 = (await h.call("session.snapshot")).data;
  const moved = await bounce("session.new", { cwd: other });
  const there = (await h.call("session.snapshot")).data;
  expect("session.new{cwd} 在另一个项目里开新会话", moved.ok && there.cwd === other && there.sessionFile !== here0.sessionFile, JSON.stringify(moved.error ?? there.cwd));
  // 与 pi 自己的新会话一样：第一条 assistant 消息之前不落盘 —— 没发过话就不会在会话目录里留下文件。
  expect("新会话在第一条消息之前不落盘（不留空会话文件）", !existsSync(there.sessionFile), there.sessionFile);
  const allNow = await h.call("session.list", { scope: "all", refresh: true });
  expect("session.list 里没有它（pi 列表里没有空会话）", allNow.ok && !allNow.data.rows.some((x) => x.path === there.sessionFile), JSON.stringify(allNow.data?.rows?.map((x) => x.path)));
  const parented = await h.call("session.new", { cwd: other + "-x", parentSession: here0.sessionFile });
  expect("跨项目 + parentSession → 如实拒绝", parented.error?.code === "bad_args", JSON.stringify(parented.error ?? parented.data));
  const listedHere = await h.call("session.list", { scope: "current", refresh: true });
  expect("session.list（current）跟着当前 cwd 走", listedHere.ok && listedHere.data.rows.every((x) => x.cwd === other), JSON.stringify(listedHere.data?.rows?.map((x) => x.cwd)));
  const nocwd = await h.call("session.new", { cwd: join(h.root, "nope") });
  expect("cwd 不存在 → bad_args，当前会话不动", nocwd.error?.code === "bad_args" && (await h.call("session.snapshot")).data.cwd === other, JSON.stringify(nocwd.error));
  const homeFile = join(dir, "2026-02-01T00-00-00-000Z_home-fixture.jsonl");
  writeFileSync(homeFile, JSON.stringify({ type: "session", version: 3, id: "home-fixture", timestamp: new Date().toISOString(), cwd: here0.cwd }) + "\n");
  const back = await bounce("session.switch", { sessionPath: homeFile });
  expect("session.switch 回到原项目，cwd 随之回来", back.ok && (await h.call("session.snapshot")).data.cwd === here0.cwd, JSON.stringify([back.error, back.data?.cancelled, (await h.call("session.snapshot")).data.cwd, here0.cwd]));
  const goneFile = join(dir, "2026-02-02T00-00-00-000Z_gone-fixture.jsonl");
  writeFileSync(goneFile, JSON.stringify({ type: "session", version: 3, id: "gone-fixture", timestamp: new Date().toISOString(), cwd: join(h.root, "deleted-dir") }) + "\n");
  const missingRes = await h.call("session.switch", { sessionPath: goneFile });
  expect("session.switch 原 cwd 不存在 → cwd_missing + details.issue", !missingRes.ok && missingRes.error.code === "cwd_missing" && missingRes.error.details?.issue?.sessionCwd?.endsWith("deleted-dir"), JSON.stringify(missingRes));
  const forked = await bounce("session.forkFrom", { sourcePath: goneFile, cwd: here0.cwd });
  expect("session.forkFrom 到当前 cwd 并切换", forked.ok && !forked.data.cancelled && typeof forked.data.sessionFile === "string", JSON.stringify(forked));

  // ---- 7b. 会话树导航（`navigateTree`）的结果字段 ----------------------------
  // 真 SDK、真会话文件：到当前叶子 = 空操作；到用户消息 = 叶子退到父节点并交回 editorText；不存在的 id = 报错。
  {
    const navFile = join(dir, "2026-03-01T00-00-00-000Z_nav-fixture.jsonl");
    const usage = { input: 1, output: 1, cacheRead: 0, cacheWrite: 0, totalTokens: 2, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } };
    const um = (id, parent, text, n) => ({ type: "message", id, parentId: parent, timestamp: new Date(Date.UTC(2026, 2, 1, 0, 0, n)).toISOString(), message: { role: "user", content: text, timestamp: n } });
    const am = (id, parent, text, n) => ({ type: "message", id, parentId: parent, timestamp: new Date(Date.UTC(2026, 2, 1, 0, 0, n)).toISOString(), message: { role: "assistant", content: [{ type: "text", text }], api: "openai-completions", provider: "probe", model: "probe-model", usage, stopReason: "stop", timestamp: n } });
    writeFileSync(navFile, [
      { type: "session", version: 3, id: "nav-fixture", timestamp: new Date().toISOString(), cwd: here0.cwd },
      um("u1", null, "first question", 1), am("a1", "u1", "first answer", 2),
      um("u2", "a1", "second question", 3), am("a2", "u2", "second answer", 4),
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    const sw = await bounce("session.switch", { sessionPath: navFile });
    expect("导航夹具会话可以打开", sw.ok, JSON.stringify(sw.error ?? sw.data?.cancelled));
    const leaf0 = (await h.call("session.tree")).data.leafId;
    const same = await h.call("session.navigate", { targetId: leaf0 });
    expect("到当前叶子：cancelled=false，没有 editorText / aborted", same.ok && same.data.cancelled === false && !("editorText" in same.data) && !("aborted" in same.data), JSON.stringify(same.error ?? same.data));
    const rewind = await h.call("session.navigate", { targetId: "u2" });
    const after = (await h.call("session.tree")).data.leafId;
    expect("到用户消息：editorText 是它的文字", rewind.ok && rewind.data.editorText === "second question" && rewind.data.cancelled === false, JSON.stringify(rewind.error ?? rewind.data));
    expect("到用户消息：叶子退到它的父节点", after === "a1", String(after));
    const jump = await h.call("session.navigate", { targetId: "a2" });
    expect("到助手消息：叶子就是它自己，没有 editorText", jump.ok && !("editorText" in jump.data) && (await h.call("session.tree")).data.leafId === "a2", JSON.stringify(jump.error ?? jump.data));
    const missing = await h.call("session.navigate", { targetId: "nope" });
    expect("不存在的 id → 报错并带 pi 的原话", !missing.ok && /not found/.test(missing.error?.message ?? ""), JSON.stringify(missing.error ?? missing.data));
  }

  // ---- 7b-entries. 活动分支游标分页（session.entries branchOnly / beforeId / limit / maxChars） ----
  {
    const branchFile = join(dir, "2026-03-02T00-00-00-000Z_branch-page.jsonl");
    const usage = { input: 1, output: 1, cacheRead: 0, cacheWrite: 0, totalTokens: 2, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } };
    const um = (id, parent, text, n) => ({ type: "message", id, parentId: parent, timestamp: new Date(Date.UTC(2026, 2, 2, 0, 0, n)).toISOString(), message: { role: "user", content: text, timestamp: n } });
    const am = (id, parent, text, n) => ({ type: "message", id, parentId: parent, timestamp: new Date(Date.UTC(2026, 2, 2, 0, 0, n)).toISOString(), message: { role: "assistant", content: [{ type: "text", text }], api: "openai-completions", provider: "probe", model: "probe-model", usage, stopReason: "stop", timestamp: n } });
    // Tree with an abandoned branch (dead_u -> dead_a) branching off a1, while active leaf is a3.
    writeFileSync(branchFile, [
      { type: "session", version: 3, id: "branch-page", timestamp: new Date().toISOString(), cwd: here0.cwd },
      um("u1", null, "q1", 1), am("a1", "u1", "ans1", 2),
      um("dead_u", "a1", "abandoned branch question", 3), am("dead_a", "dead_u", "abandoned branch answer", 4),
      um("u2", "a1", "q2", 5), am("a2", "u2", "ans2", 6),
      um("u3", "a2", "q3-" + "X".repeat(600), 7), am("a3", "u3", "ans3", 8),
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    const sw = await bounce("session.switch", { sessionPath: branchFile });
    expect("分支分页夹具会话可以打开", sw.ok, JSON.stringify(sw.error ?? sw.data?.cancelled));
    // Jump leaf explicitly to a3 (active branch: u1 -> a1 -> u2 -> a2 -> u3 -> a3, 6 entries; dead_u/dead_a excluded).
    await h.call("session.navigate", { targetId: "a3" });

    const full = await h.call("session.entries", { branchOnly: true, limit: 50 });
    const fullIds = (full.data?.entries ?? []).map((e) => e.id);
    expect(
      "session.entries(branchOnly) 只返回活动分支 6 条且不含废弃分支 dead_u/dead_a",
      full.ok && JSON.stringify(fullIds) === JSON.stringify(["u1", "a1", "u2", "a2", "u3", "a3"]) && full.data.hasMore === false && full.data.totalCount === 6,
      JSON.stringify({ ids: fullIds, hasMore: full.data?.hasMore, totalCount: full.data?.totalCount }),
    );

    // Page 1 (newest 2): u3, a3
    const p1 = await h.call("session.entries", { branchOnly: true, limit: 2 });
    expect(
      "session.entries(branchOnly, limit=2) 返回最新 2 条并给出 nextBeforeId=u3",
      p1.ok && JSON.stringify(p1.data.entries.map((e) => e.id)) === JSON.stringify(["u3", "a3"]) && p1.data.hasMore === true && p1.data.nextBeforeId === "u3",
      JSON.stringify(p1.data),
    );

    // Page 2 (before u3, limit 2): u2, a2
    const p2 = await h.call("session.entries", { branchOnly: true, beforeId: p1.data.nextBeforeId, limit: 2 });
    expect(
      "session.entries(beforeId=u3, limit=2) 精确返回前 2 条 [u2, a2]",
      p2.ok && JSON.stringify(p2.data.entries.map((e) => e.id)) === JSON.stringify(["u2", "a2"]) && p2.data.hasMore === true && p2.data.nextBeforeId === "u2",
      JSON.stringify(p2.data),
    );

    // Page 3 (before u2, limit 2): u1, a1, hasMore=false
    const p3 = await h.call("session.entries", { branchOnly: true, beforeId: p2.data.nextBeforeId, limit: 2 });
    expect(
      "session.entries(beforeId=u2, limit=2) 到达分支根 [u1, a1] 且 hasMore=false",
      p3.ok && JSON.stringify(p3.data.entries.map((e) => e.id)) === JSON.stringify(["u1", "a1"]) && p3.data.hasMore === false,
      JSON.stringify(p3.data),
    );

    // Tight maxChars (smaller than u3 alone) must still admit the newest entry whole without wedging!
    const pTiny = await h.call("session.entries", { branchOnly: true, beforeId: "a3", limit: 10, maxChars: 100 });
    expect(
      "session.entries 超出 maxChars 的单条大消息仍完整返回不卡死游标",
      pTiny.ok && JSON.stringify(pTiny.data.entries.map((e) => e.id)) === JSON.stringify(["u3"]) && pTiny.data.hasMore === true && pTiny.data.nextBeforeId === "u3",
      JSON.stringify(pTiny.data),
    );
  }

  // ---- 7z. 会话列表树与分组视图（内存断言） ---------------------------------
  {
    const { viewOf } = await import(pathToFileURL(join(hostDir, "commands/sessionlist.mjs")).href);
    const dist = (...p) => pathToFileURL(join(pi, "dist", ...p)).href;
    const search = await import(dist("modes/interactive/components/session-selector-search.js"));
    const paths = await import(dist("utils/paths.js"));
    const o = { ...search, ...paths };
    // groupByCwd（App 呈现，非 pi 概念）：每个工作目录各自成树；父会话在别的目录时，子会话在本组里是根。
    const mk = (id, cwd, parent, t) => ({ path: `/tmp/g/${id}.jsonl`, id, cwd, name: undefined, firstMessage: id, messageCount: 1, parentSessionPath: parent, created: new Date(t), modified: new Date(t), allMessagesText: id });
    const pool = [mk("a1", "/w/a", undefined, 1000), mk("b1", "/w/b", undefined, 2000), mk("a2", "/w/a", "/tmp/g/a1.jsonl", 3000), mk("b2", "/w/b", "/tmp/g/a1.jsonl", 4000)];
    const grouped = viewOf(o, pool, { sortMode: "threaded", nameFilter: "all", query: "", groupByCwd: true });
    const summary = grouped.map((n) => `${n.session.cwd}:${n.session.id}:${n.depth}`);
    expect("groupByCwd：同目录连续、跨目录的父不连线（b2 在 b 组里是根）", JSON.stringify(summary) === JSON.stringify(["/w/a:a1:0", "/w/a:a2:1", "/w/b:b2:0", "/w/b:b1:0"]), JSON.stringify(summary));
    const flat = viewOf(o, pool, { sortMode: "threaded", nameFilter: "all", query: "" });
    expect("不带 groupByCwd 时与官方行为一致（跨目录成树）", flat.some((n) => n.session.id === "b2" && n.depth === 1), JSON.stringify(flat.map((n) => `${n.session.id}:${n.depth}`)));
  }

  // ---- 7y. Phase 1 深度对齐：Keybindings / OverlayHandle / Focus / Cursor / Mouse / FooterData / Autocomplete / TerminalInput / prompt.signal ----
  {
    const helloNow = await h.call("host.hello");
    expect(
      "host.hello 宣告新能力（ui.keybindings / ui.overlayHandle / ui.autocomplete / ui.mouse / http.dispatcher）",
      ["ui.keybindings", "ui.overlayHandle", "ui.autocomplete", "ui.mouse", "http.dispatcher"].every((c) => helloNow.data.capabilities.includes(c)),
      JSON.stringify(helloNow.data.capabilities),
    );

    // 扩展补全链 + ui.autocomplete
    const acHit = await h.call("ui.autocomplete", { lines: ["hello #pr"], cursorLine: 0, cursorCol: 9 });
    expect("ui.autocomplete 执行扩展 addAutocompleteProvider 链", acHit.ok && acHit.data.prefix === "#pr" && acHit.data.items?.[0]?.value === "#probe-item", JSON.stringify(acHit));
    const acMiss = await h.call("ui.autocomplete", { lines: ["hello world"], cursorLine: 0, cursorCol: 11 });
    expect("ui.autocomplete 无匹配时返回空 items", acMiss.ok && Array.isArray(acMiss.data.items) && acMiss.data.items.length === 0, JSON.stringify(acMiss));

    // onTerminalInput + ui.terminalInput
    const tiDrop = await h.call("ui.terminalInput", { data: "DROP" });
    expect("ui.terminalInput 尊重 { consume: true }", tiDrop.ok && tiDrop.data.consumed === true, JSON.stringify(tiDrop));
    const tiRewrite = await h.call("ui.terminalInput", { data: "REWRITE" });
    expect("ui.terminalInput 尊重 { data } 改写", tiRewrite.ok && tiRewrite.data.consumed === false && tiRewrite.data.data === "REWRITTEN", JSON.stringify(tiRewrite));
    const tiPass = await h.call("ui.terminalInput", { data: "plain" });
    expect("ui.terminalInput 透传未拦截输入", tiPass.ok && tiPass.data.consumed === false && tiPass.data.data === "plain", JSON.stringify(tiPass));

    // ui.setToolsExpanded 同步 + 事件
    const teEv = h.waitFor(h.evt("ui.toolsExpanded", (d) => d.expanded === true), 5000);
    const teRes = await h.call("ui.setToolsExpanded", { expanded: true });
    expect("ui.setToolsExpanded 同步工具展开状态并广播事件", teRes.ok && teRes.data.expanded === true && !!(await teEv.catch(() => null)));

    // ui.openCustomEditor 无自定义编辑器工厂时安全返回 opened: false
    const ceEmpty = await h.call("ui.openCustomEditor", {});
    expect("ui.openCustomEditor 未注册自定义编辑器时返回 opened: false", ceEmpty.ok && ceEmpty.data?.opened === false, JSON.stringify(ceEmpty));

    // 扩展看到的 ctx.mode 必须是 "tui"（官方 interactive-mode 的取值）。未传 mode 时 SDK 回落到 "print"，
    // 所有按 `ctx.mode !== "tui"` 守卫的扩展（官方示例里的游戏等）会提示 "requires interactive mode" 而拒绝运行。
    const mCtx = h.frames.length;
    await h.call("session.prompt", { message: "/probe-ctx" });
    const ctxNote = await h
      .waitFor((f) => h.frames.indexOf(f) >= mCtx && h.evt("ui.notify", (d) => String(d.message).startsWith("ctx-mode="))(f), 5000)
      .catch(() => null);
    expect('扩展 ctx.mode === "tui" 且 ctx.hasUI === true', ctxNote?.data?.message === "ctx-mode=tui hasUI=true", ctxNote?.data?.message ?? "(无 ui.notify)");

    // 真实 FooterDataProvider（含可用供应商数与扩展状态）
    await h.call("auth.setApiKey", { providerId: "openai", apiKey: "sk-footer-probe" });
    const mFooter = h.frames.length;
    await h.call("session.prompt", { message: "/probe-footer" });
    const footerSurf = await h.waitFor((f) => h.frames.indexOf(f) >= mFooter && h.evt("ui.surface", (d) => d.mode === "footer")(f), 5000);
    expect(
      "setFooter 拿到真实 FooterDataProvider（含 availableProviderCount 与 extensionStatuses）",
      footerSurf.data.lines[0].includes("providers=") && !footerSurf.data.lines[0].includes("providers=0 ") && footerSurf.data.lines[0].includes("probe=ready:"),
      JSON.stringify(footerSurf.data.lines),
    );
    await h.call("auth.removeApiKey", { providerId: "openai" });

    // 完整 TUI custom overlay：KeybindingsManager / OverlayHandle / Focusable / CURSOR_MARKER & FAKE_CURSOR / handleMouse
    // 注意：扩展命令 handler 里 await ctx.ui.custom()，因此不能先 await session.prompt，需并发驱动表面交互。
    const mTui = h.frames.length;
    const tuiCmdP = h.call("session.prompt", { message: "/probe-tui" }, 15000);
    const tuiSurf = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.surface", (d) => d.mode === "custom" && d.overlay === true)(f), 5000);
    const sid = tuiSurf.data.surfaceId;
    expect("custom overlay 自动赋予 Focusable.focused=true 且带 overlayOptions", tuiSurf.data.focused === true && tuiSurf.data.lines[0].includes("focused=true") && tuiSurf.data.overlayOptions?.anchor === "center", JSON.stringify(tuiSurf.data));
    expect("CURSOR_MARKER 已剥离，FAKE_CURSOR 转为反显 SGR（无泄露 APC 控制符）", !tuiSurf.data.lines[1].includes("\x1b_pi:") && tuiSurf.data.lines[1].includes("\x1b[7mc\x1b[27m"), JSON.stringify(tuiSurf.data.lines[1]));
    expect("ui.surface 透传 supportsMouse 与 hasTextCursor 能力标记", tuiSurf.data.supportsMouse === true && tuiSurf.data.hasTextCursor === true, JSON.stringify({ supportsMouse: tuiSurf.data.supportsMouse, hasTextCursor: tuiSurf.data.hasTextCursor }));

    // 按 surfaceId 独立调整尺寸：全局 ui.resize（来自聊天区 widget 栏）不覆盖全屏 custom 表面宽度
    await h.call("ui.resize", { surfaceId: sid, width: 64, height: 30 });
    const afterSurfResize = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.surface", (d) => d.surfaceId === sid && d.width === 64)(f), 5000).catch(() => null);
    await h.call("ui.resize", { width: 42 });
    await new Promise((r) => setTimeout(r, 40));
    const clobbered = h.frames.slice(mTui).some(h.evt("ui.surface", (d) => d.surfaceId === sid && d.width === 42));
    expect("ui.resize(surfaceId) 独立生效且不被全局 widget 列宽覆盖", !!afterSurfResize && !clobbered, JSON.stringify({ resized: !!afterSurfResize, clobbered }));
    // reset: true 清空独立 overrideWidth 并恢复按全局列宽重绘
    const mReset = h.frames.length;
    await h.call("ui.resize", { surfaceId: sid, reset: true });
    const afterReset = await h.waitFor((f) => h.frames.indexOf(f) >= mReset && h.evt("ui.surface", (d) => d.surfaceId === sid && d.width === 42)(f), 5000).catch(() => null);
    expect("ui.resize(surfaceId, reset: true) 清空独立列宽并恢复跟随全局宽度", !!afterReset, JSON.stringify({ afterReset: !!afterReset }));
    // 恢复为 64 列供后续断言继续使用
    await h.call("ui.resize", { surfaceId: sid, width: 64, height: 30 });
    await h.call("ui.resize", { width: 80 });

    // 方向键走真实 KeybindingsManager（kb.matches(data, "tui.select.down")）
    await h.call("ui.input", { surfaceId: sid, data: "\x1b[B" });
    const afterDown = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.surface", (d) => d.surfaceId === sid && d.lines[0].includes("cursor=1"))(f), 5000);
    expect("kb.matches(data, 'tui.select.down') 在 custom() 中生效", !!afterDown);

    // ui.mouse 点击命中 handleMouse
    const mouseRes = await h.call("ui.mouse", { surfaceId: sid, x: 3, y: 1, type: "press", button: 0 });
    const afterMouse = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.surface", (d) => d.surfaceId === sid && d.lines[0].includes("clicked=press@3,1"))(f), 5000);
    expect("ui.mouse 派发给组件 handleMouse 并重绘", mouseRes.ok && mouseRes.data.handled === true && !!afterMouse, JSON.stringify(mouseRes));

    // OverlayHandle: setHidden / isHidden & unfocus / focus / isFocused
    await h.call("ui.input", { surfaceId: sid, data: "H" });
    const hiddenTrue = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.notify", (d) => d.message === "hidden=true")(f), 5000).catch(() => null);
    const hiddenFalse = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.notify", (d) => d.message === "hidden=false")(f), 5000).catch(() => null);
    expect("OverlayHandle.setHidden / isHidden 生效", !!hiddenTrue && !!hiddenFalse);

    await h.call("ui.input", { surfaceId: sid, data: "U" });
    const focusFalse = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.notify", (d) => d.message === "focus=false")(f), 5000).catch(() => null);
    const focusTrue = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.notify", (d) => d.message === "focus=true")(f), 5000).catch(() => null);
    expect("OverlayHandle.unfocus / focus / isFocused 生效", !!focusFalse && !!focusTrue);

    // 回车走真实 KeybindingsManager（kb.matches(data, "tui.select.confirm")）结束 custom()
    await h.call("ui.input", { surfaceId: sid, data: "\r" });
    const tuiDone = await h.waitFor((f) => h.frames.indexOf(f) >= mTui && h.evt("ui.notify", (d) => d.message === "probe-tui=ok:c=1:m=press@3,1")(f), 5000).catch(() => null);
    await tuiCmdP;
    expect("kb.matches(data, 'tui.select.confirm') 正常结束 custom()", !!tuiDone);

    // auth.prompt 的 prompt.signal 被 SDK abort 时，宿主发送 ui.cancel 收回挂起提问
    const mRace = h.frames.length;
    const raceLogin = await h.call("auth.login", { providerId: "probe-sso-race", loginId: "L-RACE" }, 15000);
    const raceCancel = h.frames.slice(mRace).find(h.evt("ui.cancel"));
    expect("OAuth 回调胜出 abort prompt.signal 时，宿主发 ui.cancel 收回 manual_code", raceLogin.ok && !!raceCancel, JSON.stringify({ ok: raceLogin.ok, error: raceLogin.error, cancel: raceCancel }));
    await h.call("auth.logout", { providerId: "probe-sso-race" });

    // settings.setHttpProxy / setHttpIdleTimeoutMs 经官方 http-dispatcher 生效（不抛错）
    const pxy = await h.call("settings.set", { method: "setHttpIdleTimeoutMs", params: [45000] });
    expect("settings.set(setHttpIdleTimeoutMs) 调用官方 http-dispatcher 生效", pxy.ok && pxy.data.effective.httpIdleTimeoutMs === 45000, JSON.stringify(pxy.error ?? pxy.data?.effective?.httpIdleTimeoutMs));

    // 会话列表持久化增量索引：首次扫描落盘 .session-list-index.json，增改删增量更新，全文搜索透明回源官方扫描
    const idxFile = join(h.agentDir, ".session-list-index.json");
    const idxSessionsDir = join(h.agentDir, "sessions");
    mkdirSync(idxSessionsDir, { recursive: true });
    const idxFixture = join(idxSessionsDir, "2026-11-20T09-00-00-000Z_idx-probe.jsonl");
    const tsIdx = "2026-11-20T09:00:00.000Z";
    writeFileSync(
      idxFixture,
      [
        JSON.stringify({ type: "session", version: 3, id: "idx-probe", timestamp: tsIdx, cwd: h.cwd }),
        JSON.stringify({ type: "message", id: "m1", parentId: null, timestamp: tsIdx, message: { role: "user", content: [{ type: "text", text: "ORCHID-unique-token" }], timestamp: 1700000001000 } }),
        JSON.stringify({ type: "message", id: "m2", parentId: "m1", timestamp: tsIdx, message: { role: "assistant", content: [{ type: "text", text: "ok" }], timestamp: 1700000002000 } }),
      ].join("\n") + "\n",
    );
    const list1 = await h.call("session.list", { scope: "all", refresh: true });
    await new Promise((r) => setTimeout(r, 80)); // 等待异步写索引落盘
    expect("session.list 落盘持久化增量索引 .session-list-index.json", list1.ok && existsSync(idxFile));
    // 改名触发单文件增量解析
    await h.call("session.rename", { path: idxFixture, name: "增量索引改名" });
    const list2 = await h.call("session.list", { scope: "all", refresh: true });
    const rowIdx = list2.data?.rows?.find((r) => r.id === "idx-probe");
    expect("增量索引刷新命中改名后的新标题", list2.ok && rowIdx?.name === "增量索引改名", JSON.stringify(rowIdx));
    // 全文搜索在索引态下自动回源官方 SessionManager.listAll 并命中正文
    const searchIdx = await h.call("session.list", { scope: "all", sortMode: "relevance", query: "ORCHID-unique-token" });
    expect("增量索引态下全文搜索透明回源官方扫描并命中", searchIdx.ok && searchIdx.data?.rows?.some((r) => r.id === "idx-probe"), JSON.stringify(searchIdx.data?.rows));
    await h.call("session.delete", { path: idxFixture });
  }

  // ---- 7b. SDK-native settings.set (removeModelThinkingLevel) + model.list supportedThinkingLevels + TUI bell/getBounds/inputListener ----
  {
    const setLvl = await h.call("settings.set", { method: "setModelThinkingLevel", params: ["anthropic", "claude-sonnet-4-5", "high"] });
    expect("settings.set setModelThinkingLevel 成功写入", setLvl.ok && setLvl.data?.effective?.modelThinkingLevels?.["anthropic/claude-sonnet-4-5"] === "high", JSON.stringify(setLvl.data?.effective?.modelThinkingLevels));
    const rmLvl = await h.call("settings.set", { method: "removeModelThinkingLevel", params: ["anthropic", "claude-sonnet-4-5"] });
    expect("settings.set removeModelThinkingLevel 成功移除", rmLvl.ok && !rmLvl.data?.effective?.modelThinkingLevels?.["anthropic/claude-sonnet-4-5"], JSON.stringify(rmLvl.data?.effective?.modelThinkingLevels));

    const warnOff = await h.call("settings.set", { method: "setWarnings", params: [{ anthropicExtraUsage: false }] });
    expect("settings.set setWarnings 写入 warnings.anthropicExtraUsage=false", warnOff.ok && warnOff.data?.effective?.warnings?.anthropicExtraUsage === false, JSON.stringify(warnOff.data?.effective?.warnings));
    const warnOn = await h.call("settings.set", { method: "setWarnings", params: [{ anthropicExtraUsage: true }] });
    expect("settings.set setWarnings 恢复 warnings.anthropicExtraUsage=true", warnOn.ok && warnOn.data?.effective?.warnings?.anthropicExtraUsage === true, JSON.stringify(warnOn.data?.effective?.warnings));

    const idleOff = await h.call("settings.set", { method: "setHttpIdleTimeoutMs", params: [0] });
    expect("settings.set setHttpIdleTimeoutMs(0) 关闭空闲超时", idleOff.ok && idleOff.data?.effective?.httpIdleTimeoutMs === 0, JSON.stringify(idleOff.error ?? idleOff.data?.effective?.httpIdleTimeoutMs));
    const reloaded = await h.call("settings.reload");
    expect("settings.reload 重载并同步会话作用域状态不抛错", reloaded.ok && reloaded.data?.effective?.httpIdleTimeoutMs === 0, JSON.stringify(reloaded.error ?? reloaded.data?.effective));

    const allModels = await h.call("model.list", { all: true });
    const sampleReasoning = allModels.data?.models?.find((m) => m.reasoning === true);
    const sampleNonReasoning = allModels.data?.models?.find((m) => m.reasoning === false);
    expect(
      "model.list 附带 supportedThinkingLevels（推理模型非空、非推理模型为空数组）",
      allModels.ok &&
        Array.isArray(sampleReasoning?.supportedThinkingLevels) &&
        sampleReasoning.supportedThinkingLevels.length > 0 &&
        (!sampleNonReasoning || (Array.isArray(sampleNonReasoning.supportedThinkingLevels) && sampleNonReasoning.supportedThinkingLevels.length === 0)),
      JSON.stringify({ r: sampleReasoning?.supportedThinkingLevels, nr: sampleNonReasoning?.supportedThinkingLevels }),
    );

    // 直接单元测试 Surfaces 的终端声音/OSC/OverlayHandle.getBounds/tui.addInputListener
    const { Surfaces, sanitizeRenderedLine, inspectTerminalOutput } = await import(
      pathToFileURL(join(here, "../../app/src/main/assets/guest/sdk-host/ui/surfaces.mjs")).href
    );
    const emitted = [];
    const fakeHub = { emit: (name, data) => emitted.push({ name, data }) };
    const surf = new Surfaces(fakeHub, {});
    let boundsSeen = null;
    let receivedInput = null;
    const mounted = await surf.mount({
      mode: "custom",
      overlay: true,
      onHandle: (handle) => { boundsSeen = handle.getBounds(); },
      build: (tui) => {
        tui.addInputListener((d) => (d === "x" ? { data: "X!" } : undefined));
        tui.terminal.write("\x07");
        tui.terminal.write("\x1b]777;notify;Game;Level Up\x07");
        return {
          render: () => ["Hello\x07World"],
          handleInput: (d) => { receivedInput = d; },
        };
      },
    });
    surf.input(mounted.id, "x");
    const renderedBellCleaned = sanitizeRenderedLine("A\x07B\x1b]8;;https://pi.dev\x07link\x1b]8;;\x07");
    expect("tui.terminal.write BEL 触发 ui.bell", emitted.some((e) => e.name === "ui.bell"), JSON.stringify(emitted));
    expect("OSC 777 通知转为 ui.notify", emitted.some((e) => e.name === "ui.notify" && e.data?.message?.includes("Level Up")), JSON.stringify(emitted));
    expect("sanitizeRenderedLine 移除独立 BEL 但保留 OSC 8 终止符", renderedBellCleaned === "AB\x1b]8;;https://pi.dev\x07link\x1b]8;;\x07", JSON.stringify(renderedBellCleaned));
    expect("OverlayHandle.getBounds() 返回有效尺寸", boundsSeen && boundsSeen.width === 80 && boundsSeen.height > 0, JSON.stringify(boundsSeen));
    expect("tui.addInputListener 改写后传给 handleInput", receivedInput === "X!", JSON.stringify(receivedInput));
    let osc9Progress = null;
    inspectTerminalOutput("\x1b]9;4;1;50\x07", { onProgress: (v) => { osc9Progress = v; } });
    expect("OSC 9;4 进度序列解析为 workingVisible", osc9Progress === true, String(osc9Progress));
    // Pi 1.6.0 (#9549)：Component.render() 返回缓存的 readonly string[]，Surfaces 不得原地修改。
    const frozenLines = Object.freeze(["Line A", "Line B"]);
    const frozenMounted = await surf.mount({
      mode: "widget",
      key: "frozen-test",
      build: () => ({ render: () => frozenLines }),
    });
    expect("Surfaces 兼容冻结的 readonly string[] render() 输出", frozenMounted && frozenLines[0] === "Line A");
    surf.closeAll();

    // Pi 1.6.1：四项独立 notices.*（cacheMisses / cacheWarming / compactionCosts / reasoningDrops）与 setNotice。
    const noticeSet = await h.call("settings.set", { method: "setNotice", params: ["reasoningDrops", true] });
    expect(
      "Pi 1.6.1 settings.set(setNotice) 写入 notices.reasoningDrops=true",
      noticeSet.ok && noticeSet.data?.effective?.notices?.reasoningDrops === true,
      JSON.stringify(noticeSet.data?.effective?.notices),
    );
    await h.call("settings.set", { method: "setNotice", params: ["reasoningDrops", false] });

    // Pi 1.7.0：enableInstallTelemetry 已移除；enableAnalytics / npmCommand 保持完整支持。
    const removedTelemetry = await h.call("settings.set", { method: "setEnableInstallTelemetry", params: [false] });
    expect(
      "Pi 1.7.0 settings.set(setEnableInstallTelemetry) 返回错误（上游已移除安装遥测）",
      removedTelemetry.ok === false,
      JSON.stringify(removedTelemetry),
    );
    const analyticsOn = await h.call("settings.set", { method: "setEnableAnalytics", params: [true] });
    expect(
      "Pi 1.7.0 settings.set(setEnableAnalytics) 正常写入",
      analyticsOn.ok && analyticsOn.data?.effective?.enableAnalytics === true,
      JSON.stringify(analyticsOn.data?.effective?.enableAnalytics),
    );
    await h.call("settings.set", { method: "setEnableAnalytics", params: [false] });
    const npmMirror = await h.call("settings.set", { method: "setNpmCommand", params: [["npm", "--registry=https://registry.npmmirror.com"]] });
    expect(
      "Pi 1.7.0 settings.set(setNpmCommand) 正常写入自定义镜像参数",
      npmMirror.ok && Array.isArray(npmMirror.data?.effective?.npmCommand) && npmMirror.data.effective.npmCommand[1] === "--registry=https://registry.npmmirror.com",
      JSON.stringify(npmMirror.data?.effective?.npmCommand),
    );
    await h.call("settings.set", { method: "setNpmCommand", params: [undefined] });

    const { formatDroppedReasoningNotice, formatCacheWarmingNotice, formatCacheMissNotice } = await import(
      pathToFileURL(join(here, "../../app/src/main/assets/guest/sdk-host/controller.mjs")).href
    );
    const makeDropMsg = (type, itemType, count, reason) => ({
      role: "assistant",
      diagnostics: [{
        type,
        details: {
          transformations: Array.from({ length: count }, () => ({ type: itemType, reason })),
        },
      }],
    });
    const fakeSession = (notices, prevMsg = null) => ({
      settingsManager: { getNotices: () => ({ cacheMisses: false, cacheWarming: false, compactionCosts: false, reasoningDrops: false, ...notices }) },
      sessionManager: { getBranch: () => (prevMsg ? [{ type: "message", message: prevMsg }] : []) },
    });
    const oai2 = makeDropMsg("openai_input_transformations", "reasoning", 2, "prefix_mismatch");
    const ant1 = makeDropMsg("anthropic_input_transformations", "thinking_dropped", 1, "signature_mismatch");
    expect(
      "notices.reasoningDrops 关闭时不提示 OpenAI 推理丢弃",
      formatDroppedReasoningNotice(fakeSession({ reasoningDrops: false }), oai2) === null,
    );
    const oaiNotice = formatDroppedReasoningNotice(fakeSession({ reasoningDrops: true }), oai2);
    expect(
      "notices.reasoningDrops 开启时格式化 OpenAI 推理丢弃原因",
      oaiNotice?.includes("OpenAI") && oaiNotice.includes("2") && oaiNotice.includes("prefix_mismatch"),
      String(oaiNotice),
    );
    const oai2Next = makeDropMsg("openai_input_transformations", "reasoning", 2, "prefix_mismatch");
    expect(
      "OpenAI 丢弃数未超过上一条助手消息时不重复提示",
      formatDroppedReasoningNotice(fakeSession({ reasoningDrops: true }, oai2), oai2Next) === null,
    );
    const antNotice = formatDroppedReasoningNotice(fakeSession({ reasoningDrops: true }), ant1);
    expect(
      "Anthropic 思考块丢弃诊断带原因文本",
      antNotice?.includes("Anthropic") && antNotice.includes("signature_mismatch"),
      String(antNotice),
    );
    const warmEntry = { type: "usage", kind: "cache_warm", usage: { cost: { total: 0.02 } }, note: "idle" };
    expect(
      "notices.cacheWarming 关闭时不提示缓存预热",
      formatCacheWarmingNotice(fakeSession({ cacheWarming: false }), warmEntry) === null,
    );
    const warmText = formatCacheWarmingNotice(fakeSession({ cacheWarming: true }), warmEntry);
    expect(
      "notices.cacheWarming 开启时格式化预热费用",
      warmText?.includes("$0.02") && warmText.includes("idle"),
      String(warmText),
    );
    expect(
      "formatCacheMissNotice 忽略低于阈值的小未命中",
      formatCacheMissNotice({ missedTokens: 5000, missedCost: 0.01, modelChanged: false, idleMs: 0 }) === null,
    );
    const missText = formatCacheMissNotice({ missedTokens: 32000, missedCost: 0.12, modelChanged: true, idleMs: 0 });
    expect(
      "formatCacheMissNotice 正确格式化切换模型导致的缓存未命中",
      missText?.includes("切换模型") && missText.includes("32.0k") && missText.includes("$0.12"),
      String(missText),
    );

    // Pi 1.6.1：ui/context.mjs 透传 blockedKind（confirm 默认 permission，select/input 默认 question，可显式覆盖）。
    const { createUiContext } = await import(
      pathToFileURL(join(here, "../../app/src/main/assets/guest/sdk-host/ui/context.mjs")).href
    );
    const asked = [];
    const dialogHub = {
      ask: async (method, params, fallback) => {
        asked.push({ method, params });
        return fallback;
      },
      emit: () => {},
    };
    const dialogSurfaces = { mount: () => {}, closeByKey: () => {}, closeAll: () => {}, repaintKey: () => {} };
    const uiCtx = createUiContext({ hub: dialogHub, surfaces: dialogSurfaces });
    await uiCtx.context.select("Choose", ["A", "B"]);
    await uiCtx.context.select("Trust?", ["Allow", "Deny"], { blockedKind: "permission" });
    await uiCtx.context.confirm("Delete?", "Really?");
    await uiCtx.context.input("Token?", "sk-...", { blockedKind: "login" });
    expect(
      "ui.select 默认 blockedKind=question 且支持显式覆盖 permission",
      asked[0]?.params?.blockedKind === "question" && asked[1]?.params?.blockedKind === "permission",
      JSON.stringify(asked.slice(0, 2)),
    );
    expect(
      "ui.confirm 默认 blockedKind=permission，ui.input 支持显式 blockedKind=login",
      asked[2]?.params?.blockedKind === "permission" && asked[3]?.params?.blockedKind === "login",
      JSON.stringify(asked.slice(2, 4)),
    );

    // ---- 7c. 扩展快捷键 / ctx.ui.setTheme / getAllThemes / ui.terminalInput 事件 / toolComponents 缓存清理 ----
    const cmdsWithSc = await h.call("catalog.commands");
    expect(
      "catalog.commands 附带扩展注册的 shortcuts",
      cmdsWithSc.ok && Array.isArray(cmdsWithSc.data?.shortcuts) &&
        cmdsWithSc.data.shortcuts.some((s) => s.shortcut === "ctrl+shift+p" && s.description === "probe shortcut"),
      JSON.stringify(cmdsWithSc.data?.shortcuts),
    );
    const scOnly = await h.call("catalog.shortcuts");
    expect(
      "catalog.shortcuts 独立查询可用",
      scOnly.ok && scOnly.data?.shortcuts?.some((s) => s.shortcut === "ctrl+shift+p"),
      JSON.stringify(scOnly.data),
    );
    const mSc = h.frames.length;
    const trig = await h.call("catalog.triggerShortcut", { shortcut: "ctrl+shift+p" });
    const scNote = await h.waitFor(
      (f) => h.frames.indexOf(f) >= mSc && h.evt("ui.notify", (d) => d.message === "shortcut-fired:ctrl+shift+p")(f),
      5000,
    ).catch(() => null);
    expect("catalog.triggerShortcut 触发扩展快捷键处理器", trig.ok && trig.data?.triggered === true && !!scNote, JSON.stringify(trig));
    const trigMissing = await h.call("catalog.triggerShortcut", { shortcut: "ctrl+alt+nope" });
    expect("catalog.triggerShortcut 未注册快捷键返回 not_found", !trigMissing.ok && trigMissing.error?.code === "not_found");

    // ui.terminalInput 注册计数事件已在 session_start 时发出
    expect(
      "onTerminalInput 注册时发出 ui.terminalInput 计数事件",
      h.frames.some(h.evt("ui.terminalInput", (d) => typeof d.registered === "number" && d.registered >= 1)),
    );

    // ctx.ui.getAllThemes / setTheme
    const mTh = h.frames.length;
    await h.call("chat.send", { message: "/probe-theme" });
    const thList = await h.waitFor(
      (f) => h.frames.indexOf(f) >= mTh && h.evt("ui.notify", (d) => d.message?.startsWith("themes="))(f),
      5000,
    ).catch(() => null);
    expect(
      "ctx.ui.getAllThemes 返回内置主题列表（含 dark / light）",
      thList?.data?.message?.includes("dark") && thList?.data?.message?.includes("light"),
      String(thList?.data?.message),
    );
    const mThSet = h.frames.length;
    await h.call("chat.send", { message: "/probe-theme light" });
    const thSet = await h.waitFor(
      (f) => h.frames.indexOf(f) >= mThSet && h.evt("ui.notify", (d) => d.message === "setTheme=true:ok")(f),
      5000,
    ).catch(() => null);
    const thChanged = await h.waitFor(
      (f) => h.frames.indexOf(f) >= mThSet && h.evt("settings.changed")(f),
      5000,
    ).catch(() => null);
    expect("ctx.ui.setTheme('light') 落盘并广播 settings.changed", !!thSet && !!thChanged, JSON.stringify({ thSet, thChanged }));
    await h.call("chat.send", { message: "/probe-theme dark" });

    // toolComponents 缓存随 session.reload 清空（同 toolCallId 重载前递增，重载后重建并回落到初始计数）
    const r1 = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "reload-cache-id", args: { q: "r1" }, width: 50 });
    const r2 = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "reload-cache-id", args: { q: "r1" }, width: 50 });
    const n1 = Number(/n=(\d+)/.exec(r1.data?.call?.[0] ?? "")?.[1] ?? 0);
    const n2 = Number(/n=(\d+)/.exec(r2.data?.call?.[0] ?? "")?.[1] ?? 0);
    await h.call("session.reload", {}, 60000);
    const rAfter = await h.call("render.tool", { toolName: "probe_tool", toolCallId: "reload-cache-id", args: { q: "r1" }, width: 50 });
    const nAfter = Number(/n=(\d+)/.exec(rAfter.data?.call?.[0] ?? "")?.[1] ?? 0);
    expect("session.reload 清空 toolComponents 缓存（避免旧渲染器与内存泄漏）", n1 >= 1 && n2 > n1 && nAfter === n1, `n1=${n1} n2=${n2} after=${nAfter}`);
  }

  // ---- 7b. state 快照内嵌 availableThinkingLevels / supportsThinking 及完整模型/状态字段 ----
  {
    const snap = await h.call("session.snapshot");
    expect(
      "session.snapshot 内嵌 availableThinkingLevels 与 supportsThinking",
      snap.ok &&
        Array.isArray(snap.data?.availableThinkingLevels) &&
        snap.data.availableThinkingLevels.length > 0 &&
        typeof snap.data?.supportsThinking === "boolean",
      JSON.stringify({ levels: snap.data?.availableThinkingLevels, supports: snap.data?.supportsThinking }),
    );
    expect(
      "session.snapshot 透出 isRetrying / isBashRunning / autoRetryEnabled 与完整 model 字段",
      snap.ok &&
        typeof snap.data?.isRetrying === "boolean" &&
        typeof snap.data?.isBashRunning === "boolean" &&
        typeof snap.data?.autoRetryEnabled === "boolean" &&
        (snap.data?.model == null ||
          (Array.isArray(snap.data.model.input) && typeof snap.data.model.contextWindow === "number")),
      JSON.stringify({
        isRetrying: snap.data?.isRetrying,
        isBashRunning: snap.data?.isBashRunning,
        autoRetryEnabled: snap.data?.autoRetryEnabled,
        model: snap.data?.model,
      }),
    );
  }

  // ---- 7c. 内置斜杠命令参数补全（/thinking /model） ----
  {
    const tc = await h.call("catalog.commandCompletions", { name: "thinking", prefix: "" });
    expect(
      "catalog.commandCompletions 为内置 /thinking 提供推理档位补全",
      tc.ok && Array.isArray(tc.data?.items) && tc.data.items.some((i) => i.value === "off"),
      JSON.stringify(tc.data),
    );
    const mc = await h.call("catalog.commandCompletions", { name: "model", prefix: "" });
    expect(
      "catalog.commandCompletions 为内置 /model 返回结构化补全列表",
      mc.ok && Array.isArray(mc.data?.items),
      JSON.stringify(mc.data),
    );
    const lc = await h.call("catalog.commandCompletions", { name: "login", prefix: "" });
    expect(
      "catalog.commandCompletions 为内置 /login 通过 getProviders() 返回服务商补全",
      lc.ok && Array.isArray(lc.data?.items) && lc.data.items.length > 0,
      JSON.stringify(lc.data),
    );
    const cl = await h.call("catalog.changelog");
    expect(
      "catalog.changelog 直读官方 SDK CHANGELOG.md 与 VERSION",
      cl.ok && typeof cl.data?.version === "string" && cl.data.version.length > 0 && typeof cl.data?.markdown === "string" && cl.data.markdown.length > 100,
      JSON.stringify({ ok: cl.ok, version: cl.data?.version, len: cl.data?.markdown?.length }),
    );
    const { createTheme } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/ui/theme.mjs", import.meta.url).href
    );
    const th = createTheme();
    const defaultName = th.theme.name;
    th.setPalette({ pageBg: "#ffffff", text: "#111111" }, "catppuccin-latte");
    const namedAfter = th.theme.name;
    th.setName("tokyo-night");
    expect(
      "ui/theme.mjs 动态维护 theme.name（不再硬编码为 app）",
      defaultName === "dark" && namedAfter === "catppuccin-latte" && th.theme.name === "tokyo-night",
      JSON.stringify({ defaultName, namedAfter, finalName: th.theme.name }),
    );
    const { loadSdk } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/sdk.mjs", import.meta.url).href
    );
    const loadedSdk = await loadSdk(pi);
    const attached = th.attachSdk(loadedSdk);
    th.setPalette({ pageBg: "#0e1015", accent: "#12ab34", toolSuccessBg: "#112233" }, "custom-vivid");
    const globalTheme = globalThis[Symbol.for("@earendil-works/pi-coding-agent:theme")];
    const builtinLight = th.getBuiltinTheme("light");
    expect(
      "ui/theme.mjs attachSdk 后直接实例化官方 sdk.Theme 并写入全局槽且 getBuiltinTheme 返回独立实例",
      attached instanceof loadedSdk.Theme &&
        globalTheme instanceof loadedSdk.Theme &&
        globalTheme.name === "custom-vivid" &&
        th.theme.fg("accent", "ok").includes("\x1b[38;2;18;171;52m") &&
        th.theme.bg("toolSuccessBg", "ok").includes("\x1b[48;2;17;34;51m") &&
        builtinLight instanceof loadedSdk.Theme &&
        builtinLight !== globalTheme &&
        builtinLight.appearance === "light",
      JSON.stringify({
        isSdkTheme: globalTheme instanceof loadedSdk.Theme,
        name: globalTheme?.name,
        fgAccent: th.theme.fg("accent", "ok"),
        builtinLightApp: builtinLight?.appearance,
      }),
    );
    // 端到端验证：ui.palette 推送自定义色板后，官方 ToolExecutionComponent (render.tool) 直接用该色板着色
    await h.call("ui.palette", {
      name: "custom-probe",
      palette: { pageBg: "#0e1015", accent: "#12ab34", toolSuccessBg: "#112233", text: "#edf0f5" },
    });
    const renderedCustom = await h.call("render.tool", {
      toolName: "probe_tool",
      toolCallId: "custom-palette-render-id",
      args: { q: "color" },
      width: 50,
    });
    const renderedJoined = (renderedCustom.data?.call ?? []).join("\n");
    expect(
      "ui.palette 自定义主题色同步到官方 ToolExecutionComponent（不再被 initTheme 覆盖）",
      renderedCustom.ok && renderedJoined.includes("\x1b[38;2;18;171;52m"),
      JSON.stringify(renderedCustom.data?.call),
    );
  }

  // ---- 7.9 Pi 1.6.0 扩展元数据、blockedKind 与 JSONL 导出回归检查 --------
  {
    const { wireExtension } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/commands/resources.mjs", import.meta.url).href
    );
    const wired = wireExtension({
      path: "/ext/demo.ts",
      resolvedPath: "/ext/demo.ts",
      tools: new Map([
        ["custom_tool", { definition: { description: "demo", renderCall: () => null } }],
      ]),
      toolRenderers: [() => undefined, () => undefined],
      markdownTransformer: { transformer: (t) => t, messageTypes: new Set(["assistant"]) },
      messageRenderers: new Map([["note", () => null]]),
      entryRenderers: new Map([["audit", () => null]]),
    });
    expect(
      "wireExtension 正确识别 Pi 1.6.0 ToolRendererResolver[] 与工具自定义渲染器",
      wired.toolRendererCount === 2 && wired.toolRenderers.includes("custom_tool"),
      JSON.stringify(wired),
    );
    expect(
      "wireExtension 正确识别 Pi 1.6.0 MarkdownTransformerRegistration 对象",
      wired.hasMarkdownTransformer === true,
      JSON.stringify(wired),
    );

    const { Surfaces } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/ui/surfaces.mjs", import.meta.url).href
    );
    const emitted = [];
    const mockSurfaces = new Surfaces({ emit: (ev, data) => emitted.push({ ev, data }) });
    const surf = await mockSurfaces.mount({
      mode: "custom",
      overlay: true,
      blocked: "waiting",
      blockedKind: "input",
      build: () => ({ render: () => ["line"] }),
    });
    const surfEv = emitted.find((e) => e.ev === "ui.surface");
    expect(
      "Surfaces.mount 透传 blockedKind 到 ui.surface 事件",
      surfEv?.data?.blocked === "waiting" && surfEv?.data?.blockedKind === "input",
      JSON.stringify(surfEv),
    );
    mockSurfaces.close(surf.id);

    // Pi 1.6.0 handleMouse undefined = unhandled; unhandled wheel falls back to arrow keys.
    const receivedInputs = [];
    const wheelFallbackSurf = await mockSurfaces.mount({
      mode: "custom",
      overlay: true,
      build: () => ({
        render: () => ["line1", "line2"],
        handleMouse: (ev) => (ev.type === "click" ? { handled: true } : ev.type === "move" ? { handled: false } : undefined),
        handleInput: (data) => receivedInputs.push(data),
      }),
    });
    const clickHandled = mockSurfaces.mouse(wheelFallbackSurf.id, { type: "click", x: 1, y: 0 });
    const moveHandled = mockSurfaces.mouse(wheelFallbackSurf.id, { type: "move", x: 1, y: 0 });
    const wheelDownHandled = mockSurfaces.mouse(wheelFallbackSurf.id, { type: "wheel", x: 1, y: 0, wheelDelta: 2 });
    const wheelUpHandled = mockSurfaces.mouse(wheelFallbackSurf.id, { type: "wheel", x: 1, y: 0, wheelDelta: -1 });
    expect(
      "Surfaces.mouse 遵循 Pi 1.6.0 handleMouse 返回 undefined=未处理，且未处理的 wheel 自动回退 ↑/↓",
      clickHandled === true &&
        moveHandled === false &&
        wheelDownHandled === true &&
        wheelUpHandled === true &&
        JSON.stringify(receivedInputs) === JSON.stringify(["\x1b[B", "\x1b[B", "\x1b[A"]),
      JSON.stringify({ clickHandled, moveHandled, wheelDownHandled, wheelUpHandled, receivedInputs }),
    );
    mockSurfaces.close(wheelFallbackSurf.id);

    const nativeWheelCalls = [];
    const nativeWheelInputs = [];
    const nativeWheelSurf = await mockSurfaces.mount({
      mode: "custom",
      overlay: true,
      build: () => ({
        render: () => ["line1"],
        handleMouse: (ev) => {
          if (ev.type === "wheel") {
            nativeWheelCalls.push(ev.wheelDelta);
            return { handled: true };
          }
          return undefined;
        },
        handleInput: (data) => nativeWheelInputs.push(data),
      }),
    });
    mockSurfaces.mouse(nativeWheelSurf.id, { type: "wheel", x: 0, y: 0, wheelDelta: -3 });
    expect(
      "Surfaces.mouse 在组件原生处理 wheel 时不再重复触发 ↑/↓ 回退",
      JSON.stringify(nativeWheelCalls) === "[-3]" && nativeWheelInputs.length === 0,
      JSON.stringify({ nativeWheelCalls, nativeWheelInputs }),
    );
    mockSurfaces.close(nativeWheelSurf.id);

    // Void handleMouse(wheel) that updates rendered output must NOT trigger arrow fallback (lastFrameKey regression).
    let voidWheelPos = 0;
    const voidWheelInputs = [];
    const voidWheelSurf = await mockSurfaces.mount({
      mode: "custom",
      overlay: true,
      build: () => ({
        render: () => [`scroll=${voidWheelPos}`],
        handleMouse: (ev) => {
          if (ev.type === "wheel") voidWheelPos += ev.wheelDelta ?? 0;
        },
        handleInput: (data) => voidWheelInputs.push(data),
      }),
    });
    const voidWheelHandled = mockSurfaces.mouse(voidWheelSurf.id, { type: "wheel", x: 0, y: 0, wheelDelta: 2 });
    expect(
      "Surfaces.mouse 对返回 void 但已重绘的 wheel 不再重复回退 ↑/↓（lastFrameKey 修复）",
      voidWheelHandled === true && voidWheelPos === 2 && voidWheelInputs.length === 0,
      JSON.stringify({ voidWheelHandled, voidWheelPos, voidWheelInputs }),
    );
    mockSurfaces.close(voidWheelSurf.id);

    // tui.showOverlay synchronous hide() before async mount resolves + OverlayHandle.unfocus({ target }).
    let parentTui = null;
    const unfocusTarget = { focused: false, render: () => ["target"] };
    const parentSurf = await mockSurfaces.mount({
      mode: "custom",
      overlay: true,
      build: (tui) => {
        parentTui = tui;
        return { render: () => ["parent"] };
      },
    });
    const immediateHideHandle = parentTui.showOverlay({ render: () => ["ephemeral"] }, { nonCapturing: false });
    immediateHideHandle.hide();
    await new Promise((r) => setTimeout(r, 15));
    expect(
      "tui.showOverlay 在异步 mount 前同步 hide() 不残留孤儿浮层",
      parentSurf.childOverlays.size === 0 && immediateHideHandle.isHidden() === true,
      JSON.stringify({ childCount: parentSurf.childOverlays.size, hidden: immediateHideHandle.isHidden() }),
    );
    parentSurf.handle.unfocus({ target: unfocusTarget });
    expect(
      "OverlayHandle.unfocus({ target }) 将焦点切到指定组件",
      parentSurf.handle.isFocused() === false && unfocusTarget.focused === true,
      JSON.stringify({ focused: parentSurf.handle.isFocused(), targetFocused: unfocusTarget.focused }),
    );
    mockSurfaces.close(parentSurf.id);

    // tui.queryTerminalColors() + onTerminalColorSchemeChange() + setExpandedAll().
    const { createTheme: createTheme2 } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/ui/theme.mjs", import.meta.url).href
    );
    const { loadSdk: loadSdk2 } = await import(
      new URL("../../app/src/main/assets/guest/sdk-host/sdk.mjs", import.meta.url).href
    );
    const th2 = createTheme2();
    th2.attachSdk(await loadSdk2(pi));
    const themedSurfaces = new Surfaces({ emit: () => {} }, th2.theme, th2);
    const schemeEvents = [];
    const expandedCalls = [];
    let queriedColors = null;
    const colorSurf = await themedSurfaces.mount({
      mode: "custom",
      overlay: true,
      build: async (tui) => {
        queriedColors = await tui.queryTerminalColors();
        tui.onTerminalColorSchemeChange((scheme) => schemeEvents.push(scheme));
        return {
          render: () => ["themed"],
          setExpanded: (exp) => expandedCalls.push(exp),
        };
      },
    });
    themedSurfaces.notifyColorScheme("light");
    themedSurfaces.setExpandedAll(true);
    themedSurfaces.close(colorSurf.id);
    themedSurfaces.notifyColorScheme("dark");
    expect(
      "tui.queryTerminalColors / onTerminalColorSchemeChange / setExpandedAll 正常工作并在关闭后退订",
      typeof queriedColors?.foreground?.r === "number" &&
        typeof queriedColors?.background?.r === "number" &&
        JSON.stringify(schemeEvents) === JSON.stringify(["light"]) &&
        JSON.stringify(expandedCalls) === JSON.stringify([false, true]),
      JSON.stringify({ queriedColors, schemeEvents, expandedCalls }),
    );

    // themeHandle.setCustomThemeInstance updates runtime global slot without breaking subsequent setPalette.
    const customInst = th2.getBuiltinTheme("light");
    const customApplied = th2.setCustomThemeInstance(customInst);
    const globalAfterCustom = globalThis[Symbol.for("@earendil-works/pi-coding-agent:theme")];
    expect(
      "ui/theme.mjs setCustomThemeInstance 直接替换运行时全局主题实例",
      customApplied === true && globalAfterCustom === customInst,
      JSON.stringify({ customApplied, same: globalAfterCustom === customInst }),
    );
    const snapExt = await h.call("session.snapshot");
    expect(
      "session.snapshot 透出 extensions.overriddenNativeTools 数组",
      snapExt.ok && Array.isArray(snapExt.data?.extensions?.overriddenNativeTools),
      JSON.stringify(snapExt.data?.extensions),
    );

    const exportJsonlPath = join(h.work, "exported-session.jsonl");
    const ej = await h.call("session.export", { outputPath: exportJsonlPath });
    expect(
      "session.export 对 .jsonl 后缀直接调用官方 SDK exportToJsonl 写出文件",
      ej.ok && typeof ej.data?.path === "string" && ej.data.path.endsWith(".jsonl") && existsSync(ej.data.path),
      JSON.stringify(ej),
    );

    // P0 安全边界：session.export / session.exportJsonl 拒绝工作区与会话目录之外的绝对路径及 symlink 逃逸
    const escapeHtml = join(h.root, "escape-outside.html");
    const ejOut = await h.call("session.export", { outputPath: escapeHtml });
    expect(
      "session.export 拒绝写出到工作区/会话目录之外",
      !ejOut.ok && ejOut.error?.code === "bad_args" && !existsSync(escapeHtml),
      JSON.stringify(ejOut),
    );
    const symEscapeDir = join(h.work, "sym-escape-dir");
    symlinkSync(h.root, symEscapeDir);
    try {
      const symTarget = join(symEscapeDir, "escape-via-link.jsonl");
      const ejSym = await h.call("session.export", { outputPath: symTarget });
      expect(
        "session.export 拒绝通过工作区内 symlink 逃逸写出",
        !ejSym.ok && ejSym.error?.code === "bad_args" && !existsSync(join(h.root, "escape-via-link.jsonl")),
        JSON.stringify(ejSym),
      );
    } finally {
      rmSync(symEscapeDir, { force: true });
    }

    // P0 内存与磁盘同步：session.contextEdit 必须立即刷新内存 finalized context 并广播 entry_appended
    {
      const ctxDir = join(h.agentDir, "sessions");
      mkdirSync(ctxDir, { recursive: true });
      const ctxFixture = join(ctxDir, "2026-11-21T09-00-00-000Z_ctx-edit-probe.jsonl");
      const tsCtx = "2026-11-21T09:00:00.000Z";
      writeFileSync(
        ctxFixture,
        [
          JSON.stringify({ type: "session", version: 3, id: "ctx-edit-probe", timestamp: tsCtx, cwd: h.work }),
          JSON.stringify({ type: "message", id: "ce-u1", parentId: null, timestamp: tsCtx, message: { role: "user", content: [{ type: "text", text: "ORIGINAL_SECRET_TEXT" }], timestamp: 1700000010000 } }),
          JSON.stringify({ type: "message", id: "ce-a1", parentId: "ce-u1", timestamp: tsCtx, message: { role: "assistant", content: [{ type: "text", text: "ack" }], timestamp: 1700000011000 } }),
        ].join("\n") + "\n",
      );
      const sw = await bounce("session.switch", { sessionPath: ctxFixture });
      const beforeEditLen = h.frames.length;
      const ce = await h.call("session.contextEdit", {
        targetId: "ce-u1",
        replacement: { content: [{ type: "text", text: "REDACTED_BY_EDIT" }] },
      });
      const msgsAfter = await h.call("session.messages");
      const firstUserText = JSON.stringify(msgsAfter.data?.messages?.[0]?.content ?? "");
      const appendedEvt = h.frames
        .slice(beforeEditLen)
        .find((f) => f.t === "evt" && f.name === "agent" && f.data?.type === "entry_appended" && f.data?.entry?.type === "context_edit");
      expect(
        "session.contextEdit 立即同步内存消息并广播 entry_appended",
        sw.ok && ce.ok && firstUserText.includes("REDACTED_BY_EDIT") && !firstUserText.includes("ORIGINAL_SECRET_TEXT") && !!appendedEvt,
        JSON.stringify({ swOk: sw.ok, ceOk: ce.ok, firstUserText, appendedEvt: !!appendedEvt }),
      );
      await bounce("session.new", {});
      await h.call("session.delete", { path: ctxFixture });
    }

    // P0 设置层隔离：项目 .pi/settings.json 覆盖经 settings.reload 生效，但绝不污染全局 settings.json
    {
      const globalSettingsPath = join(h.agentDir, "settings.json");
      const projPiDir = join(h.work, ".pi");
      const projSettingsPath = join(projPiDir, "settings.json");
      mkdirSync(projPiDir, { recursive: true });
      const beforeGlobal = existsSync(globalSettingsPath) ? JSON.parse(readFileSync(globalSettingsPath, "utf8")) : {};
      delete beforeGlobal.steeringMode;
      delete beforeGlobal.followUpMode;
      writeFileSync(globalSettingsPath, JSON.stringify(beforeGlobal, null, 2));
      writeFileSync(
        projSettingsPath,
        JSON.stringify({ steeringMode: "all", followUpMode: "all", compaction: { enabled: false }, retry: { enabled: false } }, null, 2),
      );
      try {
        const rel = await h.call("settings.reload");
        const afterGlobal = existsSync(globalSettingsPath) ? JSON.parse(readFileSync(globalSettingsPath, "utf8")) : {};
        expect(
          "settings.reload 应用项目覆盖而不污染全局 settings.json",
          rel.ok &&
            rel.data?.effective?.steeringMode === "all" &&
            rel.data?.effective?.compaction?.enabled === false &&
            afterGlobal.steeringMode === undefined &&
            afterGlobal.followUpMode === undefined,
          JSON.stringify({ effective: rel.data?.effective, afterGlobal }),
        );
      } finally {
        rmSync(projSettingsPath, { force: true });
        await h.call("settings.reload");
      }
    }
  }

  // ---- 8. 退出 ----------------------------------------------------------
  await h.call("host.shutdown");
  const code = await new Promise((r) => (h.child.exitCode !== null ? r(h.child.exitCode) : h.child.once("exit", r)));
  expect("host.shutdown 干净退出", code === 0, `exit=${code}`);

  // ---- 9. 预编译单文件 host.bundle.mjs --android-extensions 零 jiti 冷启动验真 ----
  {
    const bundleEntry = join(hostDir, "host.bundle.mjs");
    expect("host.bundle.mjs 存在", existsSync(bundleEntry));
    const bundleText = existsSync(bundleEntry) ? readFileSync(bundleEntry, "utf8") : "";
    expect(
      'host.bundle.mjs 以 mode:"tui" 绑定扩展（与官方 interactive-mode 一致，且不再读取已删除的 cfg.mode）',
      bundleText.includes('mode:"tui"') && !bundleText.includes("cfg.mode"),
      "bundle 里 bindExtensions 的 mode 不是 \"tui\"",
    );
    const bundleAuditFile = join(repo, "build", `.bundle-audit-${process.pid}.log`);
    writeFileSync(bundleAuditFile, "");
    const b = startHost({
      hostEntry: bundleEntry,
      nodeArgs: ["--import", join(here, "fixtures/import-audit.mjs")],
      env: {
        PI_IMPORT_AUDIT_FILE: bundleAuditFile,
        ...(flag("no-bundle") ? { PI_HOST_NO_BUNDLE: "1" } : {}),
      },
      extraArgs: ["--pi-dir", pi, "--android-extensions"],
    });
    try {
      // 模拟 DeviceBridgeController 写入带 usableCapabilities 快照的 device-bridge.json（无 HTTP 桥运行，验证 0 HTTP 冷启动）
      writeFileSync(
        join(b.agentDir, "device-bridge.json"),
        JSON.stringify({
          service: "pi-android-device-bridge",
          port: 1,
          token: "test-token",
          usableCapabilities: ["media_library", "video_engine"],
        }),
      );
      const bReady = await b.waitFor(b.evt("host.ready"), 5000);
      expect(
        "bundle host.ready 内嵌握手载荷且包含完整命令表",
        bReady.data?.protocol === 1 && Array.isArray(bReady.data?.commands) && bReady.data.commands.length >= 100,
        JSON.stringify({ protocol: bReady.data?.protocol, cmds: bReady.data?.commands?.length }),
      );
      const bOpen = await b.call("session.open", { session: { mode: "new" } }, 60000);
      expect("bundle session.open 成功", bOpen.ok === true, JSON.stringify(bOpen.error));
      const bBound = await b.waitFor(b.evt("ext.bound"), 15000).catch(() => null);
      expect("bundle ext.bound 成功送达", !!bBound && bBound.data?.ok === true, JSON.stringify(bBound?.data));
      const activeTools = bOpen.data?.state?.tools?.active ?? [];
      expect(
        "bundle 从 device-bridge.json 快照零 HTTP 激活对应工具（未启用的能力不激活）",
        activeTools.includes("media_library") &&
          activeTools.includes("studio") &&
          !activeTools.includes("android_shizuku") &&
          !activeTools.includes("web_browser") &&
          !activeTools.includes("video_compose") &&
          !activeTools.includes("web_render") &&
          !activeTools.includes("shader_render"),
        JSON.stringify(activeTools),
      );
      const bTools = await b.call("catalog.tools", {}, 15000);
      const webBrowserMeta = (bTools.data?.all ?? []).find((t) => t?.name === "web_browser");
      expect(
        "web_browser 以标准 direct 工具注册（随 gpu_renderer 开关激活，无需 deferred/tool_search）",
        webBrowserMeta?.exposure === "direct",
        JSON.stringify(webBrowserMeta ?? null),
      );
      const bLoaded = await b.call("resources.loaded", {}, 15000);
      const loadedPaths = (bLoaded.data?.extensions ?? []).map((e) => e.path);
      const loadedSkillNames = (bLoaded.data?.skills ?? []).map((s) => s.name ?? s.path ?? "");
      expect(
        "bundle 仅以官方 builtin:pi-android-bridge 注册设备桥（不再带 permission-gate / highlight / 冗余设备技能）",
        loadedPaths.includes("builtin:pi-android-bridge") &&
          !loadedPaths.includes("builtin:pi-android-permission-gate") &&
          !loadedPaths.includes("builtin:pi-highlight") &&
          !loadedSkillNames.some((n) => String(n).includes("pi-android-device")),
        JSON.stringify({ extensions: loadedPaths, skills: loadedSkillNames }),
      );
      const bCmds = await b.call("catalog.commands", {}, 15000);
      const cmdNames = (bCmds.data?.commands ?? []).map((c) => c.name);
      expect(
        "bundle 不再注册已废弃的 RPC 补丁命令与冗余 pi-android-device 技能命令",
        !cmdNames.includes("device-reload") &&
          !cmdNames.includes("pi-android-navigate") &&
          !cmdNames.includes("skill:pi-android-device"),
        JSON.stringify(cmdNames.filter((n) => n.includes("device") || n.includes("navigate"))),
      );
      const bList = await b.call("resources.list", {}, 15000);
      const listPaths = (bList.data?.global ?? [])
        .flatMap((g) => g.subgroups ?? [])
        .flatMap((s) => s.items ?? [])
        .map((i) => i.path);
      expect(
        "bundle resources.list 暴露 builtin:pi-android-bridge 支持开关（无已移除扩展）",
        listPaths.includes("builtin:pi-android-bridge") &&
          !listPaths.includes("builtin:pi-android-permission-gate") &&
          !listPaths.includes("builtin:pi-highlight"),
        JSON.stringify(listPaths.filter((p) => p.includes("android") || p.includes("highlight"))),
      );
      const auditLines = readFileSync(bundleAuditFile, "utf8").split("\n").filter(Boolean);
      const forbidden = auditLines.filter(
        (u) =>
          u.includes("jiti") ||
          u.includes("babel") ||
          u.includes("http-dispatcher") ||
          u.includes("undici") ||
          u.includes("core/keybindings.js") ||
          u.includes("typebox/compile"),
      );
      expect(
        "bundle 冷启动（含 catalog.commands）零 jiti / Babel / undici / http-dispatcher / keybindings.js 导入",
        forbidden.length === 0,
        forbidden.slice(0, 5).join(", "),
      );
      await b.call("host.shutdown");
    } finally {
      b.stop();
      rmSync(b.root, { recursive: true, force: true });
      rmSync(bundleAuditFile, { force: true });
    }

    // ---- 9b. 通用 jiti 扩展加速器 + 快捷键真懒加载 + 缓存自愈验证 ----
    const jitiTmpDir = mkdtempSync(join(tmpdir(), "pi-jiti-accel-test-"));
    const extRoot = join(jitiTmpDir, "multi-ts-ext");
    mkdirSync(join(extRoot, "subpkg"), { recursive: true });
    mkdirSync(join(extRoot, "pkgmod"), { recursive: true });
    writeFileSync(join(extRoot, "sub.ts"), "export const SUB_VAL = \"from-ts\";\n");
    writeFileSync(join(extRoot, "helper.ts"), "export const HELPER_VAL = \"helper-ok\";\n");
    writeFileSync(join(extRoot, "subpkg", "index.ts"), "export const SUBPKG_VAL = \"subpkg-ok\";\n");
    writeFileSync(join(extRoot, "pkgmod", "package.json"), JSON.stringify({ name: "pkgmod", main: "./entry.js" }));
    writeFileSync(join(extRoot, "pkgmod", "entry.js"), "module.exports = { PKG_VAL: \"pkgmod-ok\" };\n");
    writeFileSync(
      join(extRoot, "index.ts"),
      [
        "import { SUB_VAL } from \"./sub.js\";",
        "import { HELPER_VAL } from \"./helper\";",
        "import { SUBPKG_VAL } from \"./subpkg\";",
        "import pkgmod from \"./pkgmod\";",
        "export default function (pi: any) {",
        "  pi.registerCommand(\"accel-check\", {",
        "    description: \"verify jiti-accel\",",
        "    handler: async (_args: string, ctx: any) => {",
        "      ctx.ui.notify([SUB_VAL, HELPER_VAL, SUBPKG_VAL, pkgmod.PKG_VAL].join(\"|\"), \"info\");",
        "    },",
        "  });",
        "  pi.registerShortcut(\"ctrl+c\", { description: \"should conflict\", handler: async () => {} });",
        "  pi.registerShortcut(\"alt+shift+k\", { description: \"valid accel shortcut\", handler: async () => {} });",
        "}",
      ].join("\n"),
    );

    const runAccelHost = async (auditFilePath) => {
      writeFileSync(auditFilePath, "");
      const h2 = startHost({
        hostEntry: bundleEntry,
        nodeArgs: ["--import", join(here, "fixtures/import-audit.mjs")],
        extensions: [extRoot],
        env: {
          TMPDIR: jitiTmpDir,
          PI_IMPORT_AUDIT_FILE: auditFilePath,
          ...(flag("no-bundle") ? { PI_HOST_NO_BUNDLE: "1" } : {}),
        },
        extraArgs: ["--pi-dir", pi],
      });
      try {
        await h2.waitFor(h2.evt("host.ready"), 15000);
        const o2 = await h2.call("session.open", { session: { mode: "new" } }, 60000);
        await h2.waitFor(h2.evt("ext.bound"), 15000);
        const cmds2 = await h2.call("catalog.commands", {}, 15000);
        const diag2 = await h2.call("catalog.diagnostics", {}, 15000);
        const m2 = h2.frames.length;
        await h2.call("chat.send", { message: "/accel-check" }, 15000);
        const note2 = await h2.waitFor(
          (f) => h2.frames.indexOf(f) >= m2 && h2.evt("ui.notify", (d) => String(d.message ?? "").includes("helper-ok"))(f),
          10000,
        ).catch(() => null);
        await h2.call("host.shutdown");
        return { open: o2, cmds: cmds2, diag: diag2, note: note2?.data?.message ?? null };
      } finally {
        h2.stop();
        rmSync(h2.root, { recursive: true, force: true });
      }
    };

    const coldAudit = join(jitiTmpDir, "cold-audit.log");
    const warmAudit = join(jitiTmpDir, "warm-audit.log");
    const healAudit = join(jitiTmpDir, "heal-audit.log");
    try {
      // Run 1: Cold compile populates pi-jiti-cache-v1
      const rCold = await runAccelHost(coldAudit);
      expect(
        "jiti-accel 冷启动完整加载 .js->.ts / 无后缀 / 目录index / package.json 子包",
        rCold.open.ok && rCold.note === "from-ts|helper-ok|subpkg-ok|pkgmod-ok",
        JSON.stringify({ ok: rCold.open.ok, note: rCold.note }),
      );
      const shortcuts = rCold.cmds.data?.shortcuts ?? [];
      expect(
        "无 keybindings.json 时仍用官方默认保留键拦截 ctrl+c 且保留 alt+shift+k",
        shortcuts.some((sc) => sc.shortcut === "alt+shift+k") && !shortcuts.some((sc) => sc.shortcut === "ctrl+c"),
        JSON.stringify(shortcuts),
      );
      const coldAuditLines = readFileSync(coldAudit, "utf8").split("\n").filter(Boolean);
      expect(
        "有扩展快捷键但无自定义 keybindings.json 时不加载 dist/core/keybindings.js",
        !coldAuditLines.some((u) => u.includes("core/keybindings.js") || u.includes("typebox/compile")),
        coldAuditLines.filter((u) => u.includes("keybindings") || u.includes("typebox/compile")).slice(0, 5).join(", "),
      );
      const cacheDir = join(jitiTmpDir, "pi-jiti-cache-v1");
      const cachedFiles = existsSync(cacheDir) ? readdirSync(cacheDir) : [];
      const indexCacheFile = cachedFiles.find((f) => f.startsWith("multi-ts-ext-index."));
      const indexCacheBody = indexCacheFile ? readFileSync(join(cacheDir, indexCacheFile), "utf8") : "";
      expect(
        "jiti-accel 缓存产物已将相对 .js/无后缀 导入直连为真实 .ts（且保留 package.json 子包原样）",
        indexCacheBody.includes("\"./sub.ts\"") &&
          indexCacheBody.includes("\"./helper.ts\"") &&
          indexCacheBody.includes("\"./subpkg/index.ts\"") &&
          indexCacheBody.includes("\"./pkgmod\""),
        indexCacheBody.slice(0, 300),
      );

      // Run 2: Warm boot must hit cache with ZERO babel.cjs load
      const rWarm = await runAccelHost(warmAudit);
      const warmAuditLines = readFileSync(warmAudit, "utf8").split("\n").filter(Boolean);
      expect(
        "jiti-accel 二次热启动完整可用且零 Babel 加载",
        rWarm.open.ok && rWarm.note === "from-ts|helper-ok|subpkg-ok|pkgmod-ok" && !warmAuditLines.some((u) => u.includes("babel")),
        JSON.stringify({ note: rWarm.note, babel: warmAuditLines.filter((u) => u.includes("babel")) }),
      );

      // Run 3: Stale-cache self-healing — replace sub.ts with sub.js WITHOUT modifying index.ts
      rmSync(join(extRoot, "sub.ts"), { force: true });
      writeFileSync(join(extRoot, "sub.js"), "export const SUB_VAL = \"healed-from-js\";\n");
      const rHeal = await runAccelHost(healAudit);
      expect(
        "jiti-accel 缓存自愈：.ts 改名成 .js 且未改引用方时自动回退重建并加载成功",
        rHeal.open.ok && rHeal.note === "healed-from-js|helper-ok|subpkg-ok|pkgmod-ok",
        JSON.stringify({ ok: rHeal.open.ok, note: rHeal.note }),
      );

      // Run 4: Corrupted/truncated cache file self-healing (SyntaxError -> stock rebuildFsCache retry)
      const corruptAudit = join(jitiTmpDir, "corrupt-audit.log");
      if (indexCacheFile) {
        const fullCachePath = join(cacheDir, indexCacheFile);
        const origBody = readFileSync(fullCachePath, "utf8");
        const hashLineIdx = origBody.lastIndexOf("/* v");
        const hashSuffix = hashLineIdx >= 0 ? origBody.slice(hashLineIdx) : "";
        writeFileSync(fullCachePath, "function broken((( { " + hashSuffix, "utf8");
      }
      const rCorrupt = await runAccelHost(corruptAudit);
      expect(
        "jiti-accel 缓存写残自愈：损坏缓存报 SyntaxError 时自动重建并加载成功",
        rCorrupt.open.ok && rCorrupt.note === "healed-from-js|helper-ok|subpkg-ok|pkgmod-ok",
        JSON.stringify({ ok: rCorrupt.open.ok, note: rCorrupt.note }),
      );
    } finally {
      rmSync(jitiTmpDir, { recursive: true, force: true });
    }
  }

  // ---- 20. 统计容错 & preflight 永不静默挂起（回归测试） --------------------
  {
    const { Registry } = await import(join(repo, "app/src/main/assets/guest/sdk-host/commands/registry.mjs"));
    const { register: registerSessionCmds } = await import(join(repo, "app/src/main/assets/guest/sdk-host/commands/session.mjs"));
    const { safeSessionStats, snapshotOf } = await import(join(repo, "app/src/main/assets/guest/sdk-host/state.mjs"));

    const corruptSession = {
      sessionId: "corrupt-1",
      sessionFile: "/tmp/corrupt-1.jsonl",
      sessionName: "corrupt",
      model: { provider: "openai", id: "gpt-4o" },
      thinkingLevel: "off",
      scopedModels: [],
      isStreaming: false,
      isCompacting: false,
      steeringMode: "one-at-a-time",
      followUpMode: "one-at-a-time",
      autoCompactionEnabled: true,
      pendingMessageCount: 0,
      messages: [],
      getActiveToolNames: () => ["read"],
      getContextUsage: () => { throw new TypeError("corrupt context usage"); },
      getSessionStats: () => { throw new TypeError("Cannot read properties of undefined (reading 'total')"); },
      sessionManager: {
        getEntries: () => [
          { type: "usage", usage: { input: 100, output: 50, cacheRead: 0, cacheWrite: 0 } },
          { type: "message", message: { role: "user", content: "hi" } },
          {
            type: "message",
            message: {
              role: "assistant",
              content: [{ type: "toolCall", id: "tc1", name: "read" }],
              usage: { input: 20, output: 10, cacheRead: 5, cacheWrite: 0, cost: { total: 0.02 } },
            },
          },
        ],
      },
    };
    const stats = safeSessionStats(corruptSession);
    const snap = snapshotOf({
      requireSession: () => corruptSession,
      hub: { epoch: 1, seq: 1 },
      cwd: "/tmp",
      cfg: { agentDir: "/tmp/agent" },
      extensionsBound: true,
    });
    expect(
      "snapshotOf/safeSessionStats 在畸形 usage 记录导致 SDK getSessionStats 抛错时不崩且保留有效统计",
      stats.userMessages === 1 &&
        stats.assistantMessages === 1 &&
        stats.toolCalls === 1 &&
        stats.tokens.total === 185 &&
        stats.cost === 0.02 &&
        snap.tokens.total === 185 &&
        snap.contextUsage === null,
      JSON.stringify({ stats, snapTokens: snap.tokens }),
    );

    const replies = [];
    const mockHub = {
      epoch: 1,
      seq: 1,
      res: (id, ok, data) => replies.push({ id, ok, data }),
      emit: () => {},
    };
    let blowUpSnapshot = false;
    const mockReg = new Registry();
    registerSessionCmds(mockReg, {
      controller: {
        hub: mockHub,
        cwd: "/tmp",
        cfg: { agentDir: "/tmp/agent" },
        extensionsBound: true,
        requireSession() {
          if (blowUpSnapshot) throw new Error("session vanished mid-preflight");
          return {
            ...corruptSession,
            async prompt(_msg, opts) {
              blowUpSnapshot = true;
              opts.preflightResult?.("started");
              opts.preflightResult?.("started");
            },
          };
        },
      },
    });
    await mockReg.dispatch({ id: "c-preflight", cmd: "chat.send", args: { message: "hi" } }, mockHub);
    await new Promise((r) => setTimeout(r, 20));
    expect(
      "chat.send 在 preflight 期间快照异常时仍立即返回唯一应答（不再静默挂起 30s）",
      replies.length === 1 && replies[0].ok === true && replies[0].data.disposition === "started",
      JSON.stringify(replies),
    );
  }
} catch (error) {
  expect("测试过程没有异常", false, error?.stack ?? String(error));
  console.log("--- stderr tail ---\n" + h.stderrLines.join("").split("\n").slice(-15).join("\n"));
} finally {
  probeServer.close();
  h.stop();
  rmSync(h.root, { recursive: true, force: true });
  rmSync(importAuditFile, { force: true });
}

const failed = results.filter((r) => !r.ok);
console.log(failed.length ? `\n${failed.length} FAILED` : `\nharness: OK (sdk-host, ${results.length} checks)`);
process.exit(failed.length ? 1 : 0);
