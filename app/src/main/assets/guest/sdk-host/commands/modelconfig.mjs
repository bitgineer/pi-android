/**
 * 自定义供应商（`<agentDir>/models.json`）。
 *
 * 官方做法就是编辑 `models.json`，然后让 `ModelRuntime.refresh()` 重读；文件不合法时 SDK 不会抛异常，
 * 而是把原因挂在 `modelRuntime.getError()` 上。所以所有写操作都是事务性的：
 *   写临时文件 → 原子替换 → `refresh()` → 若 `getError()` 有值就恢复旧文件再 `refresh()`，把原话抛给 App。
 *
 * 命令：
 *   models.config.get            读文件（支持官方 JSONC 注释）+ SDK 当前的加载错误（文件损坏时 config=null）
 *   models.config.set            整份替换
 *   models.config.setProvider    增 / 改一个供应商
 *   models.config.removeProvider 删一个供应商
 *   models.config.probe          从上游端点拉取可用模型列表，并按 Pi 内置模型目录自动补全缺失能力（不写盘）
 *   models.config.matchCatalog   按模型 ID 批量查询 Pi 内置模型目录能力，用于手动添加与 JSON 导入一键补全
 *
 * 只动 `providers` 下的条目，文件里其他顶层字段原样保留（SDK 以后加字段不会被我们抹掉）。
 * 写入成功后若当前会话正在使用被更新的模型，会自动热同步内存里的 `session.model`，无需重启或重切模型。
 */

import { execSync } from "node:child_process";
import { existsSync } from "node:fs";
import { readFile, rename, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { ERR, HostError, bad, bool, optStr, str } from "../protocol.mjs";

const PROBE_TIMEOUT_MS = 12_000;
const PROBE_TOTAL_TIMEOUT_MS = 18_000;
const PROBE_MAX_BODY_BYTES = 8 * 1024 * 1024;
const ENV_NAME_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;
const DOLLAR_ENV_RE = /^\$([A-Za-z_][A-Za-z0-9_]*)$/;

/**
 * 剥离 JSONC 注释（`//` 行注释与块注释，严格跳过字符串字面量内部），
 * 对齐 Pi SDK `core/model-config.ts` 的 `stripJsonComments` 读盘语义。
 */
export function stripJsonComments(text) {
  if (typeof text !== "string" || (!text.includes("//") && !text.includes("/*"))) {
    return typeof text === "string" ? text : "";
  }
  let out = "";
  let inString = false;
  let escaped = false;
  let i = 0;
  const len = text.length;
  while (i < len) {
    const ch = text[i];
    if (inString) {
      out += ch;
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === '"') {
        inString = false;
      }
      i++;
      continue;
    }
    if (ch === '"') {
      inString = true;
      out += ch;
      i++;
      continue;
    }
    if (ch === "/" && i + 1 < len && text[i + 1] === "/") {
      i += 2;
      while (i < len && text[i] !== "\n") i++;
      continue;
    }
    if (ch === "/" && i + 1 < len && text[i + 1] === "*") {
      i += 2;
      while (i + 1 < len && !(text[i] === "*" && text[i + 1] === "/")) {
        if (text[i] === "\n") out += "\n";
        i++;
      }
      i = i + 1 < len ? i + 2 : len;
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

/**
 * 对齐 Pi 的 `resolve-config-value` 语义解析表单里的 `apiKey` / header 值：
 * - `!shell cmd`：执行命令取 stdout（5 秒超时）；
 * - `$ENV_VAR` 或 `ENV_VAR`：若环境变量存在且非空，取其值；
 * - 其余按字面量返回。
 */
export function resolveConfigValue(raw, env = process.env) {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim();
  if (!trimmed) return "";

  if (trimmed.startsWith("!")) {
    const cmd = trimmed.slice(1).trim();
    if (!cmd) return "";
    try {
      const out = execSync(cmd, {
        encoding: "utf8",
        timeout: 5_000,
        stdio: ["ignore", "pipe", "pipe"],
      });
      return String(out ?? "").trim();
    } catch (err) {
      const detail = String(err?.stderr ?? err?.message ?? "").trim().split("\n")[0]?.slice(0, 120);
      throw new HostError(
        ERR.REJECTED,
        detail ? `执行凭据命令失败：${detail}` : "执行凭据命令失败，请检查 !命令 是否可执行。",
      );
    }
  }

  const dollar = DOLLAR_ENV_RE.exec(trimmed);
  if (dollar) {
    const v = env?.[dollar[1]];
    if (typeof v === "string" && v.trim()) return v.trim();
    return "";
  }

  if (ENV_NAME_RE.test(trimmed)) {
    const v = env?.[trimmed];
    if (typeof v === "string" && v.trim()) return v.trim();
  }

  return trimmed;
}

function hasHeaderCI(headers, name) {
  const lower = name.toLowerCase();
  return Object.keys(headers).some((k) => k.toLowerCase() === lower);
}

/**
 * 按协议与 Base URL 规划模型列表探测 URL（含 404 回退）与请求头。
 * 纯函数，便于单测直接验证各协议分支。
 */
export function buildProbePlan({ baseUrl, api = "", apiKey = "", authHeader = false, headers = {} }) {
  const rawBase = typeof baseUrl === "string" ? baseUrl.trim() : "";
  if (!rawBase) throw bad("请先填写 Base URL 再拉取模型。");

  let parsed;
  try {
    parsed = new URL(rawBase);
  } catch {
    throw bad(`Base URL 格式无效：${rawBase}`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw bad("Base URL 必须以 http:// 或 https:// 开头。");
  }

  const proto = typeof api === "string" ? api.trim().toLowerCase() : "";
  if (proto === "bedrock-converse-stream") {
    throw new HostError(
      ERR.UNSUPPORTED,
      "AWS Bedrock 协议需要 SigV4 签名，不支持直接拉取模型列表，请手动添加模型 ID。",
    );
  }

  const basePathname = parsed.pathname.replace(/\/+$/, "");
  const endsWithModels = /\/models$/i.test(basePathname);
  const endsWithVersion = /\/v\d+(beta\d*|alpha\d*)?$/i.test(basePathname);
  const joinPath = (suffix) => {
    const u = new URL(parsed.href);
    u.hash = "";
    u.pathname = suffix ? `${basePathname}${suffix}` : (basePathname || "/");
    return u.href;
  };

  const reqHeaders = {};
  if (headers && typeof headers === "object" && !Array.isArray(headers)) {
    for (const [k, v] of Object.entries(headers)) {
      const key = String(k ?? "").trim();
      if (!key) continue;
      reqHeaders[key] = typeof v === "string" ? v : String(v ?? "");
    }
  }
  if (!hasHeaderCI(reqHeaders, "Accept")) {
    reqHeaders.Accept = "application/json";
  }

  const urls = [];
  const pushUrl = (u) => {
    if (u && !urls.includes(u)) urls.push(u);
  };

  const isAnthropic = proto === "anthropic-messages";
  const isGemini =
    proto === "google-generative-ai" ||
    proto === "google-interactions" ||
    proto === "google-gemini-cli" ||
    proto === "google-vertex";

  if (isAnthropic) {
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else if (endsWithVersion) {
      pushUrl(joinPath("/models"));
    } else {
      pushUrl(joinPath("/v1/models"));
      pushUrl(joinPath("/models"));
    }
    if (!hasHeaderCI(reqHeaders, "anthropic-version")) {
      reqHeaders["anthropic-version"] = "2023-06-01";
    }
    if (apiKey) {
      if (authHeader) {
        if (!hasHeaderCI(reqHeaders, "Authorization")) reqHeaders.Authorization = `Bearer ${apiKey}`;
      } else if (!hasHeaderCI(reqHeaders, "x-api-key") && !hasHeaderCI(reqHeaders, "Authorization")) {
        reqHeaders["x-api-key"] = apiKey;
      }
    }
  } else if (isGemini) {
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else if (endsWithVersion) {
      pushUrl(joinPath("/models"));
    } else {
      pushUrl(joinPath("/v1beta/models"));
      pushUrl(joinPath("/models"));
      pushUrl(joinPath("/v1/models"));
    }
    if (apiKey) {
      if (authHeader) {
        if (!hasHeaderCI(reqHeaders, "Authorization")) reqHeaders.Authorization = `Bearer ${apiKey}`;
      } else if (!hasHeaderCI(reqHeaders, "x-goog-api-key") && !hasHeaderCI(reqHeaders, "Authorization")) {
        reqHeaders["x-goog-api-key"] = apiKey;
      }
    }
  } else {
    // OpenAI-compatible（openai-completions / openai-responses / azure-openai-responses / 默认留空）
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else {
      pushUrl(joinPath("/models"));
      if (!endsWithVersion) {
        pushUrl(joinPath("/v1/models"));
      }
    }
    if (apiKey && !hasHeaderCI(reqHeaders, "Authorization")) {
      reqHeaders.Authorization = `Bearer ${apiKey}`;
    }
  }

  return { urls, headers: reqHeaders };
}

function positiveInt(...candidates) {
  for (const c of candidates) {
    const n = typeof c === "number" ? c : typeof c === "string" && /^\d+$/.test(c.trim()) ? Number(c.trim()) : NaN;
    if (Number.isFinite(n) && n > 0 && n <= 100_000_000) return Math.floor(n);
  }
  return null;
}

function nonNegativeNum(v) {
  if (typeof v === "number") return Number.isFinite(v) && v >= 0 ? v : null;
  if (typeof v === "string" && v.trim() !== "") {
    const n = Number(v.trim());
    return Number.isFinite(n) && n >= 0 ? n : null;
  }
  return null;
}

function roundPrice(v) {
  if (!Number.isFinite(v) || v < 0) return 0;
  return Math.round(v * 1_000_000) / 1_000_000;
}

const PI_THINKING_LEVELS = ["off", "minimal", "low", "medium", "high", "xhigh", "max"];
const PI_THINKING_LEVEL_SET = new Set(PI_THINKING_LEVELS);
const OFF_THINKING_ALIASES = new Set(["none", "disabled", "false", "0"]);
const DEGRADED_THINKING_ALIASES = { ultra: "high" };

function resolveEffectiveThinkingLevels(map) {
  return PI_THINKING_LEVELS.filter((level) => {
    const mapped = map && typeof map === "object" ? map[level] : undefined;
    if (mapped === null) return false;
    if (level === "xhigh" || level === "max") return mapped !== undefined;
    return true;
  });
}

function extractLevelToken(entry) {
  if (typeof entry === "string") return entry.trim();
  if (entry && typeof entry === "object") {
    for (const key of ["effort", "level", "id", "name", "value"]) {
      if (typeof entry[key] === "string" && entry[key].trim()) return entry[key].trim();
    }
  }
  return "";
}

/**
 * 解析上游 `/models` 返回的推理档位元数据，生成符合 Pi SDK 1.7.0 `ThinkingLevelMapSchema` 的映射。
 * 兼容：
 * - 直接下发的 `thinkingLevelMap` / `thinking_level_map`（保留合法字符串值与 null 隐藏项）
 * - `reasoning_levels` / `reasoningLevels` / `supported_reasoning_levels` / `thinking_levels` / `reasoning_effort_levels`
 * - 别名与降级：`none` → `off: "none"`，`disabled` → 识别为 `off`，`ultra` → 降级至 `high` 并记入 `thinkingDegraded`，
 *   其他私有档位名（如 `light` / `balanced` / `deep`）记入 `thinkingUnmapped` 并保留 Pi 默认 5 档。
 */
export function parseThinkingMetadata(item) {
  const empty = {
    hasThinkingMeta: false,
    thinkingLevelMap: null,
    thinkingLevels: null,
    thinkingDegraded: null,
    thinkingUnmapped: null,
  };
  if (!item || typeof item !== "object") return empty;

  const rawMap =
    (item.thinkingLevelMap && typeof item.thinkingLevelMap === "object" && !Array.isArray(item.thinkingLevelMap)
      ? item.thinkingLevelMap
      : null) ??
    (item.thinking_level_map && typeof item.thinking_level_map === "object" && !Array.isArray(item.thinking_level_map)
      ? item.thinking_level_map
      : null);

  if (rawMap) {
    const cleaned = {};
    let hasPositive = false;
    for (const lvl of PI_THINKING_LEVELS) {
      if (!(lvl in rawMap)) continue;
      const v = rawMap[lvl];
      if (v === null) {
        cleaned[lvl] = null;
      } else if (typeof v === "string" && v.trim()) {
        cleaned[lvl] = v.trim();
        hasPositive = true;
      }
    }
    if (Object.keys(cleaned).length > 0) {
      return {
        hasThinkingMeta: hasPositive,
        thinkingLevelMap: cleaned,
        thinkingLevels: resolveEffectiveThinkingLevels(cleaned),
        thinkingDegraded: null,
        thinkingUnmapped: null,
      };
    }
  }

  const rawLists = [
    item.reasoning_levels,
    item.reasoningLevels,
    item.supported_reasoning_levels,
    item.supportedReasoningLevels,
    item.reasoning_effort_levels,
    item.reasoningEffortLevels,
    item.supported_reasoning_efforts,
    item.thinking_levels,
    item.thinkingLevels,
    item.thinking_efforts,
    item.capabilities?.reasoning_levels,
    item.capabilities?.supported_reasoning_levels,
    item.capabilities?.reasoning_effort_levels,
    item.capabilities?.thinking_levels,
  ];
  const rawList = rawLists.find((x) => Array.isArray(x) && x.length > 0);
  if (!rawList) return empty;

  const map = {};
  const degraded = [];
  const unmapped = [];
  const seenDegraded = new Set();
  const seenUnmapped = new Set();
  let tokenCount = 0;

  for (const entry of rawList) {
    const raw = extractLevelToken(entry);
    if (!raw) continue;
    tokenCount++;
    const lower = raw.toLowerCase();
    if (PI_THINKING_LEVEL_SET.has(lower)) {
      if (lower === "xhigh" || lower === "max") {
        map[lower] = lower;
      }
      continue;
    }
    if (OFF_THINKING_ALIASES.has(lower)) {
      if (lower === "none" && !("off" in map)) {
        map.off = "none";
      }
      continue;
    }
    if (lower in DEGRADED_THINKING_ALIASES) {
      const target = DEGRADED_THINKING_ALIASES[lower];
      const tag = `${raw}→${target}`;
      if (!seenDegraded.has(lower)) {
        seenDegraded.add(lower);
        degraded.push(tag);
      }
      continue;
    }
    if (!seenUnmapped.has(lower)) {
      seenUnmapped.add(lower);
      unmapped.push(raw);
    }
  }

  if (tokenCount === 0) return empty;
  const hasMapEntries = Object.keys(map).length > 0;
  return {
    hasThinkingMeta: true,
    thinkingLevelMap: hasMapEntries ? map : null,
    thinkingLevels: resolveEffectiveThinkingLevels(hasMapEntries ? map : null),
    thinkingDegraded: degraded.length > 0 ? degraded : null,
    thinkingUnmapped: unmapped.length > 0 ? unmapped : null,
  };
}

function normalizedStringArray(arr) {
  if (!Array.isArray(arr)) return [];
  return arr
    .map((x) => (typeof x === "string" ? x.trim().toLowerCase() : ""))
    .filter(Boolean);
}

const IMAGE_MODALITY_TOKENS = new Set(["image", "images", "vision", "image_url", "multimodal"]);

function detectReasoning(item, hasThinkingMeta = false) {
  if (!item || typeof item !== "object") return null;
  const trueFlags = [
    item.reasoning,
    item.thinking,
    item.supports_reasoning,
    item.supportsReasoning,
    item.supports_thinking,
    item.supportsThinking,
    item.reasoning_model,
    item.is_reasoning,
    item.capabilities?.reasoning,
    item.capabilities?.thinking,
    item.capabilities?.supports_reasoning,
    item.capabilities?.supports_thinking,
    item.capabilities?.reasoning_effort === true,
  ];
  if (trueFlags.some((v) => v === true)) return true;

  const params = normalizedStringArray(item.supported_parameters);
  if (
    params.includes("reasoning") ||
    params.includes("include_reasoning") ||
    params.includes("reasoning_effort") ||
    params.includes("thinking")
  ) {
    return true;
  }

  if (typeof item.reasoning_effort === "string") {
    const eff = item.reasoning_effort.trim().toLowerCase();
    if (eff && !OFF_THINKING_ALIASES.has(eff) && eff !== "off") return true;
  } else if (Array.isArray(item.reasoning_effort) && item.reasoning_effort.length > 0) {
    return true;
  }

  const tags = [...normalizedStringArray(item.tags), ...normalizedStringArray(item.features)];
  if (tags.includes("reasoning") || tags.includes("thinking")) return true;

  const explicitFalse = [
    item.reasoning,
    item.thinking,
    item.supports_reasoning,
    item.supportsReasoning,
    item.supports_thinking,
    item.supportsThinking,
    item.capabilities?.reasoning,
    item.capabilities?.thinking,
    item.capabilities?.supports_reasoning,
    item.capabilities?.supports_thinking,
  ].some((v) => v === false);

  if (hasThinkingMeta && !explicitFalse) return true;
  if (explicitFalse) return false;
  return null;
}

/**
 * 全面识别上游 `/models` 返回的图片/多模态能力声明。
 * 兼容：
 * - `supports_images` / `supportsImages` / `supports_vision` / `supportsVision` / `vision` / `multimodal`
 * - `capabilities.{vision, image, images, supports_images, supports_vision, multimodal, input_modalities, modalities}`
 * - `modalities.input`（models.dev / OpenCode / LiteLLM / 聚合反代）与 `modalities[]`
 * - `input` / `input_modalities` / `inputModalities` / `supported_input_modalities`
 * - `architecture.input_modalities` / `architecture.modalities` / `architecture.modality`
 * - `tags` / `features` / `supported_parameters`
 */
function detectImages(item) {
  if (!item || typeof item !== "object") return null;

  const boolFields = [
    item.supports_images,
    item.supportsImages,
    item.supports_image,
    item.supportsImage,
    item.supports_vision,
    item.supportsVision,
    item.vision,
    item.image,
    item.multimodal,
    item.supports_multimodal,
    item.supportsMultimodal,
    item.capabilities?.vision,
    item.capabilities?.image,
    item.capabilities?.images,
    item.capabilities?.supports_images,
    item.capabilities?.supports_vision,
    item.capabilities?.multimodal,
  ];
  if (boolFields.some((v) => v === true)) return true;

  const modalityArrays = [
    item.input,
    item.input_modalities,
    item.inputModalities,
    item.supported_input_modalities,
    item.modalities && !Array.isArray(item.modalities) ? item.modalities.input : null,
    Array.isArray(item.modalities) ? item.modalities : null,
    item.capabilities?.input_modalities,
    item.capabilities?.modalities && !Array.isArray(item.capabilities.modalities)
      ? item.capabilities.modalities.input
      : null,
    Array.isArray(item.capabilities?.modalities) ? item.capabilities.modalities : null,
    item.architecture?.input_modalities,
    item.architecture?.modalities && !Array.isArray(item.architecture.modalities)
      ? item.architecture.modalities.input
      : null,
    Array.isArray(item.architecture?.modalities) ? item.architecture.modalities : null,
  ];

  let sawNonEmptyModalities = false;
  for (const rawArr of modalityArrays) {
    const tokens = normalizedStringArray(rawArr);
    if (tokens.length === 0) continue;
    sawNonEmptyModalities = true;
    if (tokens.some((t) => IMAGE_MODALITY_TOKENS.has(t))) return true;
  }

  if (typeof item.architecture?.modality === "string" && item.architecture.modality.trim()) {
    const mod = item.architecture.modality.toLowerCase();
    const inputSide = mod.includes("->") ? mod.split("->")[0] : mod;
    if (inputSide.includes("image") || inputSide.includes("vision") || inputSide.includes("multimodal")) {
      return true;
    }
    if (inputSide.includes("text")) sawNonEmptyModalities = true;
  }

  const extraTags = [
    ...normalizedStringArray(item.tags),
    ...normalizedStringArray(item.features),
    ...normalizedStringArray(item.supported_parameters),
  ];
  if (extraTags.some((t) => t === "vision" || t === "image" || t === "images" || t === "multimodal")) {
    return true;
  }

  const explicitFalse = [
    item.supports_images,
    item.supportsImages,
    item.supports_image,
    item.supportsImage,
    item.supports_vision,
    item.supportsVision,
    item.vision,
    item.capabilities?.vision,
    item.capabilities?.image,
    item.capabilities?.supports_images,
    item.capabilities?.supports_vision,
  ].some((v) => v === false);

  if (explicitFalse || sawNonEmptyModalities) return false;
  return null;
}

/**
 * 解析上游价格字段：
 * - `cost: { input, output, cacheRead, cacheWrite, imageOutput }`（美元 / 百万 token，Pi / models.dev 格式）
 * - `pricing: { prompt, completion, input_cache_read, input_cache_write, image }`（美元 / token，OpenRouter / LiteLLM 格式）
 */
export function parseCostMetadata(item) {
  if (!item || typeof item !== "object") return null;

  const costObj = item.cost && typeof item.cost === "object" && !Array.isArray(item.cost) ? item.cost : null;
  if (costObj) {
    const input = nonNegativeNum(costObj.input ?? costObj.prompt);
    const output = nonNegativeNum(costObj.output ?? costObj.completion);
    if (input !== null && output !== null) {
      const cacheRead = nonNegativeNum(costObj.cacheRead ?? costObj.cache_read ?? costObj.input_cache_read) ?? 0;
      const cacheWrite = nonNegativeNum(costObj.cacheWrite ?? costObj.cache_write ?? costObj.input_cache_write) ?? 0;
      const imageOutput = nonNegativeNum(costObj.imageOutput ?? costObj.image_output);
      return {
        input: roundPrice(input),
        output: roundPrice(output),
        cacheRead: roundPrice(cacheRead),
        cacheWrite: roundPrice(cacheWrite),
        ...(imageOutput !== null ? { imageOutput: roundPrice(imageOutput) } : {}),
      };
    }
  }

  const pricing = item.pricing && typeof item.pricing === "object" && !Array.isArray(item.pricing) ? item.pricing : null;
  if (pricing) {
    const usesPerTokenKeys = pricing.prompt !== undefined || pricing.completion !== undefined;
    const rawIn = nonNegativeNum(pricing.prompt ?? pricing.input);
    const rawOut = nonNegativeNum(pricing.completion ?? pricing.output);
    if (rawIn !== null && rawOut !== null) {
      const scale =
        usesPerTokenKeys || ((rawIn > 0 && rawIn < 0.001) || (rawOut > 0 && rawOut < 0.001)) ? 1_000_000 : 1;
      const rawCacheRead = nonNegativeNum(pricing.input_cache_read ?? pricing.cache_read ?? pricing.cacheRead);
      const rawCacheWrite = nonNegativeNum(pricing.input_cache_write ?? pricing.cache_write ?? pricing.cacheWrite);
      const rawImgOut = nonNegativeNum(pricing.image_output ?? pricing.imageOutput);
      return {
        input: roundPrice(rawIn * scale),
        output: roundPrice(rawOut * scale),
        cacheRead: roundPrice((rawCacheRead ?? 0) * scale),
        cacheWrite: roundPrice((rawCacheWrite ?? 0) * scale),
        ...(rawImgOut !== null ? { imageOutput: roundPrice(rawImgOut * scale) } : {}),
      };
    }
  }

  return null;
}

function parseInputLimits(item) {
  if (!item || typeof item !== "object") return null;
  const raw = item.inputLimits ?? item.input_limits;
  if (!raw || typeof raw !== "object" || Array.isArray(raw) || Object.keys(raw).length === 0) return null;
  try {
    return JSON.parse(JSON.stringify(raw));
  } catch {
    return null;
  }
}

/**
 * 解析上游 `/models` 响应（兼容 OpenAI / OpenRouter / One-API / New-API / LiteLLM / models.dev / Anthropic / Gemini / Ollama）。
 * 返回按上游顺序去重后的模型数组；仅在接口明确提供元数据时填充能力字段，不臆测覆盖。
 */
export function parseProbedModels(payload) {
  let list = null;
  if (Array.isArray(payload)) list = payload;
  else if (payload && typeof payload === "object") {
    if (Array.isArray(payload.data)) list = payload.data;
    else if (Array.isArray(payload.models)) list = payload.models;
    else if (Array.isArray(payload.items)) list = payload.items;
    else if (Array.isArray(payload.result)) list = payload.result;
  }
  if (!list) return null;

  const seen = new Set();
  const out = [];
  for (const item of list) {
    if (typeof item === "string") {
      const id = item.trim().replace(/^models\//, "");
      if (!id || seen.has(id)) continue;
      seen.add(id);
      out.push({
        id,
        name: null,
        contextWindow: null,
        maxTokens: null,
        reasoning: null,
        acceptsImages: null,
        thinkingLevelMap: null,
        thinkingLevels: null,
        thinkingDegraded: null,
        thinkingUnmapped: null,
        cost: null,
        inputLimits: null,
        metadataSource: null,
        matchedCatalogId: null,
      });
      continue;
    }
    if (!item || typeof item !== "object") continue;

    const rawId =
      typeof item.id === "string" && item.id.trim()
        ? item.id.trim()
        : typeof item.model === "string" && item.model.trim()
          ? item.model.trim()
          : typeof item.name === "string" && item.name.trim()
            ? item.name.trim()
            : "";
    if (!rawId) continue;

    const id = rawId.startsWith("models/") ? rawId.slice("models/".length).trim() : rawId;
    if (!id || seen.has(id)) continue;
    seen.add(id);

    const rawDisplay =
      typeof item.display_name === "string" && item.display_name.trim()
        ? item.display_name.trim()
        : typeof item.displayName === "string" && item.displayName.trim()
          ? item.displayName.trim()
          : typeof item.name === "string" && item.name.trim() && item.name.trim() !== rawId
            ? item.name.trim()
            : null;
    const name = rawDisplay && rawDisplay !== id ? rawDisplay : null;

    const contextWindow = positiveInt(
      item.context_window,
      item.contextWindow,
      item.context_length,
      item.contextLength,
      item.max_context_length,
      item.max_context_tokens,
      item.context_size,
      item.n_ctx,
      item.max_input_tokens,
      item.maxInputTokens,
      item.inputTokenLimit,
      item.input_token_limit,
      item.limit?.context,
      item.limits?.context,
      item.limits?.max_context_window_tokens,
      item.limits?.max_prompt_tokens,
      item.capabilities?.limits?.max_context_window_tokens,
      item.capabilities?.limits?.max_prompt_tokens,
      item.top_provider?.context_length,
    );
    const maxTokens = positiveInt(
      item.max_completion_tokens,
      item.maxCompletionTokens,
      item.max_output_tokens,
      item.maxOutputTokens,
      item.max_tokens,
      item.maxTokens,
      item.outputTokenLimit,
      item.output_token_limit,
      item.limit?.output,
      item.limits?.output,
      item.limits?.max_output_tokens,
      item.capabilities?.limits?.max_output_tokens,
      item.top_provider?.max_completion_tokens,
    );
    const thinking = parseThinkingMetadata(item);
    const reasoning = detectReasoning(item, thinking.hasThinkingMeta);
    const acceptsImages = detectImages(item);
    const cost = parseCostMetadata(item);
    const inputLimits = parseInputLimits(item);

    const hasUpstreamMeta =
      contextWindow !== null ||
      maxTokens !== null ||
      reasoning !== null ||
      acceptsImages !== null ||
      thinking.thinkingLevelMap !== null ||
      cost !== null ||
      inputLimits !== null;

    out.push({
      id,
      name,
      contextWindow,
      maxTokens,
      reasoning,
      acceptsImages,
      thinkingLevelMap: reasoning === true ? thinking.thinkingLevelMap : null,
      thinkingLevels: reasoning === true ? thinking.thinkingLevels : null,
      thinkingDegraded: thinking.thinkingDegraded,
      thinkingUnmapped: thinking.thinkingUnmapped,
      cost,
      inputLimits,
      metadataSource: hasUpstreamMeta ? "upstream" : null,
      matchedCatalogId: null,
    });
  }
  return out;
}

// ------------------------------------------------------------------ Pi 内置模型目录匹配与能力补全

const ROUTING_COLON_PREFIX_RE = /^(?:global|us|eu|ap|cn|jp|sg|uk|au|in|vertex|bedrock|azure|gcp|aws|proxy|custom|local):/i;
const ROUTING_TAG_SUFFIX_RE = /:(?:free|beta|exacto|nitro|floor|thinking|extended|online)$/i;
const REGION_SUFFIX_RE = /-(?:sg|us|eu|cn|jp|uk|global|east|west)$/i;
const DATE_SUFFIX_RE = /(?:-20\d{2}-?\d{2}-?\d{2}|@20\d{6}|@latest|@default)$/i;

/** 剥离聚合反代常见的命名空间前缀（`global:`、`openai/`、`anthropic/`、`models/` 等）。 */
export function stripModelNamespaces(rawId) {
  let s = String(rawId ?? "").trim();
  if (!s) return "";
  for (let guard = 0; guard < 5; guard++) {
    const prev = s;
    s = s.replace(/^models\//i, "");
    s = s.replace(ROUTING_COLON_PREFIX_RE, "");
    const slashIdx = s.indexOf("/");
    if (slashIdx > 0 && slashIdx < s.length - 1) {
      s = s.slice(slashIdx + 1);
    }
    s = s.trim();
    if (s === prev) break;
  }
  return s;
}

/** 构造规范化比对键：剥离区域/日期/路由后缀，并把版本号分隔符 `.` 统一为 `-`（绝不做跨型号子串模糊匹配）。 */
export function canonicalModelKey(rawId, { stripDate = false, stripRegion = false } = {}) {
  let s = stripModelNamespaces(rawId).toLowerCase();
  if (!s) return "";
  s = s.replace(ROUTING_TAG_SUFFIX_RE, "");
  if (stripRegion) s = s.replace(REGION_SUFFIX_RE, "");
  if (stripDate) s = s.replace(DATE_SUFFIX_RE, "");
  // 仅统一数字之间的 `.` 与 `-`（如 claude-sonnet-4.5 <-> claude-sonnet-4-5、deepseek-v3.2 <-> deepseek-v3-2）
  s = s.replace(/(\d)\.(\d)/g, "$1-$2");
  return s.trim();
}

function scoreCatalogCandidate(candidate, { providerId, api, builtinIds }) {
  let score = 0;
  if (providerId && candidate.provider === providerId) score += 200;
  if (builtinIds && builtinIds.has(candidate.provider)) score += 100;
  if (api && candidate.api === api) score += 40;
  if (Array.isArray(candidate.input) && candidate.input.includes("image")) score += 8;
  if (candidate.reasoning === true) score += 4;
  if (candidate.thinkingLevelMap) score += 4;
  if (candidate.cost && typeof candidate.cost === "object") score += 4;
  if (candidate.inputLimits && typeof candidate.inputLimits === "object") score += 2;
  if (typeof candidate.contextWindow === "number" && candidate.contextWindow > 0) score += 2;
  return score;
}

/**
 * 预构建 Pi 内置目录索引，支持 O(1) 精确/去前缀/规范化反查。
 * 排除正在编辑的同 ID 自定义供应商条目，避免自己循环引用自己。
 */
export function buildCatalogIndex(catalogModels, { excludeProviderId = "", builtinIds = null } = {}) {
  const exact = new Map();
  const stripped = new Map();
  const canonical = new Map();
  const canonicalLoose = new Map();

  const push = (map, key, model) => {
    if (!key) return;
    let bucket = map.get(key);
    if (!bucket) {
      bucket = [];
      map.set(key, bucket);
    }
    bucket.push(model);
  };

  for (const m of catalogModels ?? []) {
    if (!m || typeof m !== "object" || typeof m.id !== "string" || !m.id.trim()) continue;
    if (excludeProviderId && m.provider === excludeProviderId && !(builtinIds && builtinIds.has(m.provider))) {
      continue;
    }
    const lowerId = m.id.trim().toLowerCase();
    push(exact, lowerId, m);

    const strippedId = stripModelNamespaces(m.id).toLowerCase();
    if (strippedId) push(stripped, strippedId, m);

    const cStrict = canonicalModelKey(m.id, { stripDate: false, stripRegion: false });
    if (cStrict) push(canonical, cStrict, m);

    const cLoose = canonicalModelKey(m.id, { stripDate: true, stripRegion: true });
    if (cLoose) push(canonicalLoose, cLoose, m);
  }

  return { exact, stripped, canonical, canonicalLoose, builtinIds };
}

function pickBestCandidate(candidates, opts) {
  if (!candidates || candidates.length === 0) return null;
  if (candidates.length === 1) return candidates[0];
  let best = candidates[0];
  let bestScore = scoreCatalogCandidate(best, opts);
  for (let i = 1; i < candidates.length; i++) {
    const sc = scoreCatalogCandidate(candidates[i], opts);
    if (sc > bestScore) {
      best = candidates[i];
      bestScore = sc;
    }
  }
  return best;
}

/**
 * 按「精确 ID → 去前缀 → 规范化（版本分隔符/路由标签）→ 去地区与日期后缀」四级查找 Pi 内置模型参考。
 * 不会把 `gpt-4o-mini` 错配到 `gpt-4o`。
 */
export function findCatalogReference(rawId, index, { providerId = "", api = "" } = {}) {
  if (!rawId || !index) return null;
  const opts = { providerId, api, builtinIds: index.builtinIds };
  const lower = String(rawId).trim().toLowerCase();
  if (!lower) return null;

  const hitExact = pickBestCandidate(index.exact.get(lower), opts);
  if (hitExact) return hitExact;

  const strippedId = stripModelNamespaces(lower).toLowerCase();
  if (strippedId) {
    const hitStripped =
      pickBestCandidate(index.exact.get(strippedId), opts) ??
      pickBestCandidate(index.stripped.get(strippedId), opts);
    if (hitStripped) return hitStripped;
  }

  const cStrict = canonicalModelKey(lower, { stripDate: false, stripRegion: false });
  if (cStrict) {
    const hitCanon = pickBestCandidate(index.canonical.get(cStrict), opts);
    if (hitCanon) return hitCanon;
  }

  const cLoose = canonicalModelKey(lower, { stripDate: true, stripRegion: true });
  if (cLoose) {
    const hitLoose =
      pickBestCandidate(index.canonical.get(cLoose), opts) ??
      pickBestCandidate(index.canonicalLoose.get(cLoose), opts);
    if (hitLoose) return hitLoose;
  }

  return null;
}

/**
 * 用 Pi 内置模型目录为探测结果补全上游省略的能力字段（上游明确声明的字段永远优先，绝不覆盖）。
 */
function extractClassifierCompat(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const out = {};
  if (typeof raw.imageInput === "string" && raw.imageInput.trim()) {
    out.imageInput = raw.imageInput.trim();
  }
  if (typeof raw.sendImageOptInHeader === "boolean") {
    out.sendImageOptInHeader = raw.sendImageOptInHeader;
  }
  return Object.keys(out).length > 0 ? out : null;
}

export function enrichProbedModels(
  probedModels,
  catalogModels,
  { providerId = "", api = "", builtinIds = null, type = "chat" } = {},
) {
  if (!Array.isArray(probedModels) || probedModels.length === 0) return [];
  if (!Array.isArray(catalogModels) || catalogModels.length === 0) return probedModels;

  const modelType = type === "image" || type === "classifier" ? type : "chat";
  const index = buildCatalogIndex(catalogModels, { excludeProviderId: providerId, builtinIds });
  return probedModels.map((item) => {
    const ref = findCatalogReference(item.id, index, { providerId, api });
    if (!ref) return item;

    const hadUpstream = item.metadataSource === "upstream";
    let filledAny = false;

    const refAcceptsImages = Array.isArray(ref.input) ? ref.input.includes("image") : null;
    const refCost = parseCostMetadata(ref);
    const refInputLimits = parseInputLimits(ref);
    const refDisplay =
      typeof ref.name === "string" && ref.name.trim() && ref.name.trim() !== ref.id && ref.name.trim() !== item.id
        ? ref.name.trim()
        : null;
    const refApi = typeof ref.api === "string" && ref.api.trim() ? ref.api.trim() : null;
    const matchedCatalogId = ref.provider ? `${ref.provider}/${ref.id}` : ref.id;

    let name = item.name;
    if (!name && refDisplay) {
      name = refDisplay;
    }

    let acceptsImages = item.acceptsImages;
    if (acceptsImages === null && refAcceptsImages !== null) {
      acceptsImages = refAcceptsImages;
      filledAny = true;
    }

    let cost = item.cost ?? null;
    if (cost === null && refCost !== null) {
      cost = refCost;
      filledAny = true;
    }

    let inputLimits = item.inputLimits ?? null;
    if (inputLimits === null && acceptsImages === true && refInputLimits !== null) {
      inputLimits = refInputLimits;
      filledAny = true;
    }

    if (modelType === "image") {
      const refOutput = Array.isArray(ref.output)
        ? ref.output.filter((x) => typeof x === "string" && x.trim()).map((x) => x.trim())
        : null;
      let resolvedApi = item.api ?? null;
      if (!resolvedApi && refApi) {
        resolvedApi = refApi;
        filledAny = true;
      }
      let output = Array.isArray(item.output) && item.output.length > 0 ? item.output : null;
      if (!output && refOutput && refOutput.length > 0) {
        output = refOutput;
        filledAny = true;
      }
      const metadataSource = filledAny ? (hadUpstream ? "merged" : "builtin") : item.metadataSource;
      return {
        ...item,
        type: "image",
        name,
        api: resolvedApi,
        contextWindow: null,
        maxTokens: null,
        reasoning: null,
        thinkingLevelMap: null,
        thinkingLevels: null,
        acceptsImages,
        output,
        cost,
        inputLimits,
        compat: null,
        metadataSource,
        matchedCatalogId,
      };
    }

    if (modelType === "classifier") {
      const refContext = positiveInt(ref.contextWindow);
      const refCompat = extractClassifierCompat(ref.compat);
      let resolvedApi = item.api ?? null;
      if (!resolvedApi && refApi) {
        resolvedApi = refApi;
        filledAny = true;
      }
      let contextWindow = item.contextWindow;
      if (contextWindow === null && refContext !== null) {
        contextWindow = refContext;
        filledAny = true;
      }
      let compat = item.compat ?? null;
      if (!compat && refCompat) {
        compat = refCompat;
        filledAny = true;
      }
      const metadataSource = filledAny ? (hadUpstream ? "merged" : "builtin") : item.metadataSource;
      return {
        ...item,
        type: "classifier",
        name,
        api: resolvedApi,
        contextWindow,
        maxTokens: null,
        reasoning: null,
        thinkingLevelMap: null,
        thinkingLevels: null,
        acceptsImages,
        output: null,
        cost,
        inputLimits,
        compat,
        metadataSource,
        matchedCatalogId,
      };
    }

    const refReasoning = typeof ref.reasoning === "boolean" ? ref.reasoning : null;
    const refContext = positiveInt(ref.contextWindow);
    const refMaxTokens = positiveInt(ref.maxTokens);
    const refThinking = parseThinkingMetadata(ref);

    let contextWindow = item.contextWindow;
    if (contextWindow === null && refContext !== null) {
      contextWindow = refContext;
      filledAny = true;
    }

    let maxTokens = item.maxTokens;
    if (maxTokens === null && refMaxTokens !== null) {
      maxTokens = refMaxTokens;
      filledAny = true;
    }

    let reasoning = item.reasoning;
    if (reasoning === null && refReasoning !== null) {
      reasoning = refReasoning;
      filledAny = true;
    }

    let thinkingLevelMap = item.thinkingLevelMap;
    let thinkingLevels = item.thinkingLevels;
    if (reasoning === true && thinkingLevelMap === null && refThinking.thinkingLevelMap !== null) {
      thinkingLevelMap = refThinking.thinkingLevelMap;
      thinkingLevels = refThinking.thinkingLevels;
      filledAny = true;
    }

    const metadataSource = filledAny ? (hadUpstream ? "merged" : "builtin") : item.metadataSource;

    return {
      ...item,
      type: "chat",
      name,
      contextWindow,
      maxTokens,
      reasoning,
      acceptsImages,
      thinkingLevelMap: reasoning === true ? thinkingLevelMap : null,
      thinkingLevels: reasoning === true ? thinkingLevels : null,
      cost,
      inputLimits,
      metadataSource,
      matchedCatalogId,
    };
  });
}

function extractUpstreamErrorMessage(bodyText) {
  if (!bodyText) return "";
  try {
    const parsed = JSON.parse(bodyText);
    const msg =
      parsed?.error?.message ??
      (typeof parsed?.error === "string" ? parsed.error : null) ??
      parsed?.message ??
      parsed?.detail;
    if (typeof msg === "string" && msg.trim()) return msg.trim().slice(0, 180);
  } catch {
    // plain text
  }
  const clean = bodyText.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();
  return clean.slice(0, 140);
}

function formatHttpProbeError(status, detail) {
  const suffix = detail ? `（${detail}）` : "";
  if (status === 401 || status === 403) {
    return `鉴权失败（HTTP ${status}）：请检查 API Key、外层凭据或自定义请求头${suffix}`;
  }
  if (status === 404 || status === 405) {
    return `该地址不支持模型列表接口（HTTP ${status}）：请检查 Base URL 是否缺少 /v1，或改用「添加模型」手动填写${suffix}`;
  }
  if (status === 429) {
    return `上游限流（HTTP ${status}）：请稍后重试${suffix}`;
  }
  return `拉取失败（HTTP ${status}）${suffix}`;
}

export function register(reg, { controller, hub }) {
  const path = () => join(controller.cfg.agentDir, "models.json");
  const authPath = () => join(controller.cfg.agentDir, "auth.json");
  const runtime = () => controller.requireSession().modelRuntime;

  function catalogSnapshot(type = "chat") {
    try {
      const rt = runtime();
      const models =
        type === "image" || type === "classifier"
          ? typeof rt?.getModelsOfType === "function"
            ? rt.getModelsOfType(type)
            : []
          : typeof rt?.getModels === "function"
            ? rt.getModels()
            : [];
      const builtinIds = rt?.builtins instanceof Set ? rt.builtins : null;
      return { models: Array.isArray(models) ? models : [], builtinIds };
    } catch {
      return { models: [], builtinIds: null };
    }
  }

  async function readFileConfig() {
    if (!existsSync(path())) return { text: null, config: { providers: {} } };
    const text = await readFile(path(), "utf8");
    try {
      // 对齐 Pi SDK core/model-config.ts：先剥 JSONC 注释再严格 JSON.parse
      const config = JSON.parse(stripJsonComments(text));
      return { text, config: config && typeof config === "object" && !Array.isArray(config) ? config : { providers: {} } };
    } catch {
      // 文件已经坏了：不替用户「修」它，也不在上面叠加 —— 让调用方看到错误，再决定整份替换。
      return { text, config: null };
    }
  }

  /** 若表单里留空 API Key，但指定了已有供应商 ID，尝试复用 Pi 已保存的凭据（外层 auth.json 或 runtime）。 */
  async function resolveStoredProviderKey(providerId) {
    if (!providerId) return "";
    try {
      const rt = runtime();
      if (typeof rt?.authStorage?.getApiKey === "function") {
        const k = await rt.authStorage.getApiKey(providerId);
        if (typeof k === "string" && k.trim()) return k.trim();
      }
      if (typeof rt?.getApiKey === "function") {
        const k = await rt.getApiKey(providerId);
        if (typeof k === "string" && k.trim()) return k.trim();
      }
    } catch {
      // fallback to auth.json below
    }
    try {
      if (!existsSync(authPath())) return "";
      const raw = JSON.parse(await readFile(authPath(), "utf8"));
      const entry = raw?.[providerId];
      if (!entry || typeof entry !== "object") return "";
      if (entry.type === "api_key" && typeof entry.key === "string") {
        return resolveConfigValue(entry.key);
      }
      if (entry.type === "oauth" && typeof entry.access === "string" && entry.access.trim()) {
        return entry.access.trim();
      }
    } catch {
      // ignore unreadable auth.json
    }
    return "";
  }

  /**
   * 写入 `models.json` 并刷新目录后，若当前会话正在使用某模型，自动把它热同步为刷新后的最新定义，
   * 这样改完视觉/思考/上下文/地址后在当前会话立即生效，无需重启或重切模型。
   */
  async function hotSyncActiveSessionModel(rt) {
    try {
      const s = controller.session;
      const cur = s?.model;
      if (!cur || !cur.provider || !cur.id || typeof s.setModel !== "function") return;
      const snapshot = typeof rt?.getAvailableSnapshot === "function" ? rt.getAvailableSnapshot() : [];
      const updated = snapshot.find((m) => m.provider === cur.provider && m.id === cur.id);
      if (!updated || updated === cur) return;
      await s.setModel(updated, { persist: false });
      controller.pushState?.("models.config");
    } catch {
      // Never fail a valid models.json save if session model hot-sync cannot run.
    }
  }

  /** 事务式写入：成功返回，失败回滚并抛 SDK 的原话。 */
  async function commit(next) {
    const before = await readFileConfig();
    const tmp = `${path()}.tmp-${process.pid}`;
    await writeFile(tmp, JSON.stringify(next, null, 2) + "\n", { mode: 0o600 });
    await rename(tmp, path());
    const rt = runtime();
    await rt.refresh();
    const error = rt.getError();
    if (error) {
      if (before.text === null) await rename(path(), `${path()}.rejected`).catch(() => {});
      else await writeFile(path(), before.text, { mode: 0o600 });
      await rt.refresh();
      throw new HostError(ERR.REJECTED, error);
    }
    await hotSyncActiveSessionModel(rt);
    hub.emit("models.changed", { providers: Object.keys(next.providers ?? {}) });
    return { providers: Object.keys(next.providers ?? {}) };
  }

  reg.add("models.config.get", async () => {
    const { text, config } = await readFileConfig();
    // 文件被外部改坏时，SDK 的加载错误还是上一次的：让它重读一次，才能给出带行列号的原话。
    if (config === null) await runtime().refresh();
    return { path: path(), exists: text !== null, config, error: runtime().getError() ?? null };
  });

  reg.add("models.config.set", async (args) => {
    if (!args.config || typeof args.config !== "object" || Array.isArray(args.config)) throw bad("config 必须是对象");
    return commit(args.config);
  });

  reg.add("models.config.setProvider", async (args) => {
    const id = str(args, "id");
    if (!id.trim()) throw bad("供应商 id 不能为空");
    if (!args.provider || typeof args.provider !== "object" || Array.isArray(args.provider)) throw bad("provider 必须是对象");
    const { config } = await readFileConfig();
    if (config === null) throw new HostError(ERR.REJECTED, "models.json 现在不是合法的 JSON，先用 models.config.set 整份替换");
    return commit({ ...config, providers: { ...(config.providers ?? {}), [id]: args.provider } });
  });

  reg.add("models.config.removeProvider", async (args) => {
    const id = str(args, "id");
    const { config } = await readFileConfig();
    if (config === null) throw new HostError(ERR.REJECTED, "models.json 现在不是合法的 JSON，先用 models.config.set 整份替换");
    if (!config.providers || !(id in config.providers)) throw new HostError(ERR.NOT_FOUND, `没有这个自定义供应商：${id}`);
    const { [id]: _gone, ...rest } = config.providers;
    return commit({ ...config, providers: rest });
  });

  /**
   * 按模型 ID 批量查询 Pi 内置目录中的已知能力（视觉、推理、思考档位、上下文、最大输出、价格、inputLimits）。
   * 供手动添加模型、自定义表单一键补全、以及批量导入 models.json 自动补全使用（不改写任何文件）。
   */
  reg.add("models.config.matchCatalog", (args) => {
    const rawIds = Array.isArray(args?.ids) ? args.ids : typeof args?.id === "string" ? [args.id] : null;
    if (!rawIds) throw bad("ids 必须是字符串数组");
    const providerId = (optStr(args, "providerId") ?? "").trim();
    const api = (optStr(args, "api") ?? "").trim();
    const rawType = (optStr(args, "type") ?? "chat").trim().toLowerCase();
    const modelType = rawType === "image" || rawType === "classifier" ? rawType : "chat";

    const seeds = [];
    const seen = new Set();
    for (const raw of rawIds) {
      if (typeof raw !== "string") continue;
      const id = raw.trim();
      if (!id || seen.has(id)) continue;
      seen.add(id);
      seeds.push({
        id,
        type: modelType,
        name: null,
        api: null,
        contextWindow: null,
        maxTokens: null,
        reasoning: null,
        acceptsImages: null,
        output: null,
        thinkingLevelMap: null,
        thinkingLevels: null,
        thinkingDegraded: null,
        thinkingUnmapped: null,
        cost: null,
        inputLimits: null,
        compat: null,
        metadataSource: null,
        matchedCatalogId: null,
      });
    }
    const { models: catalog, builtinIds } = catalogSnapshot(modelType);
    const matched = enrichProbedModels(seeds, catalog, { providerId, api, builtinIds, type: modelType }).filter(
      (m) => m.matchedCatalogId !== null,
    );
    return { matches: matched };
  });

  /**
   * 从上游供应商 `/models` 接口拉取模型列表（仅用于表单辅助填表，不修改任何配置文件）。
   * 尊重 HTTP 代理设置、Pi 的 `apiKey`/`headers` 环境变量与 `!cmd` 解析、以及已保存的外层凭据；
   * 上游未声明的能力字段自动按 Pi 内置模型目录补全（上游明确声明的始终优先）。
   */
  reg.add("models.config.probe", async (args) => {
    const baseUrl = str(args, "baseUrl");
    const api = optStr(args, "api") ?? "";
    const rawApiKey = optStr(args, "apiKey") ?? "";
    const providerId = (optStr(args, "providerId") ?? "").trim();
    const authHeader = bool(args, "authHeader", false);

    const rawHeaders = args?.headers;
    if (rawHeaders !== undefined && (typeof rawHeaders !== "object" || rawHeaders === null || Array.isArray(rawHeaders))) {
      throw bad("headers 必须是对象");
    }

    let resolvedKey = resolveConfigValue(rawApiKey);
    if (!resolvedKey && providerId) {
      resolvedKey = await resolveStoredProviderKey(providerId);
    }

    const resolvedHeaders = {};
    if (rawHeaders) {
      for (const [k, v] of Object.entries(rawHeaders)) {
        const name = String(k ?? "").trim();
        if (!name || typeof v !== "string") continue;
        resolvedHeaders[name] = resolveConfigValue(v);
      }
    }

    const plan = buildProbePlan({
      baseUrl,
      api,
      apiKey: resolvedKey,
      authHeader,
      headers: resolvedHeaders,
    });

    await controller.ensureHttpSettings?.();

    let lastStatus = null;
    let lastDetail = "";
    let lastUrl = plan.urls[0];
    const deadlineAt = Date.now() + PROBE_TOTAL_TIMEOUT_MS;

    for (let i = 0; i < plan.urls.length; i++) {
      const url = plan.urls[i];
      lastUrl = url;
      const remainingMs = deadlineAt - Date.now();
      if (remainingMs <= 500) {
        throw new HostError(ERR.REJECTED, "拉取模型超时，请检查网络、代理设置或 Base URL。");
      }
      const attemptTimeoutMs = Math.min(PROBE_TIMEOUT_MS, remainingMs);
      let res;
      try {
        res = await fetch(url, {
          method: "GET",
          headers: plan.headers,
          signal: AbortSignal.timeout(attemptTimeoutMs),
        });
      } catch (err) {
        const isTimeout = err?.name === "TimeoutError" || err?.name === "AbortError";
        if (isTimeout) {
          throw new HostError(ERR.REJECTED, "拉取模型超时，请检查网络、代理设置或 Base URL。");
        }
        const causeMsg = String(err?.cause?.message ?? err?.message ?? "").trim().slice(0, 160);
        throw new HostError(
          ERR.REJECTED,
          causeMsg ? `无法连接到该地址：${causeMsg}` : "无法连接到该地址，请检查网络或 Base URL。",
        );
      }

      const contentLen = Number(res.headers.get("content-length") ?? "0");
      if (Number.isFinite(contentLen) && contentLen > PROBE_MAX_BODY_BYTES) {
        throw new HostError(
          ERR.REJECTED,
          `接口 ${url} 返回内容过大（超过 8 MB），请检查 Base URL 是否指向模型列表接口。`,
        );
      }
      const bodyText = await res.text().catch(() => "");
      if (res.ok) {
        let json;
        try {
          json = JSON.parse(bodyText);
        } catch {
          throw new HostError(
            ERR.REJECTED,
            `接口 ${url} 返回的不是 JSON，请检查 Base URL 是否正确（或改用「添加模型」手动填写）。`,
          );
        }
        const parsedModels = parseProbedModels(json);
        if (parsedModels === null) {
          throw new HostError(
            ERR.REJECTED,
            `接口 ${url} 返回的 JSON 中未找到模型列表字段（data / models），请手动添加模型。`,
          );
        }
        const { models: catalog, builtinIds } = catalogSnapshot();
        const enriched = enrichProbedModels(parsedModels, catalog, { providerId, api, builtinIds });
        return { endpoint: url, models: enriched };
      }

      lastStatus = res.status;
      lastDetail = extractUpstreamErrorMessage(bodyText);
      // 仅在 404/405 且还有备选路径（例如补 /v1/models）时尝试下一个 URL；鉴权/限流/5xx 直接报错
      if ((res.status === 404 || res.status === 405) && i + 1 < plan.urls.length) {
        continue;
      }
      throw new HostError(ERR.REJECTED, formatHttpProbeError(res.status, lastDetail));
    }

    throw new HostError(ERR.REJECTED, formatHttpProbeError(lastStatus ?? 404, lastDetail || lastUrl));
  });
}
