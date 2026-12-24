package app.pi.models

import app.pi.i18n.tr
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 自定义供应商（`models.json` 的一个 provider）与表单之间的纯转换（对齐 Pi 1.11.0 `models.schema.json`）。
 *
 * 这里**不替 SDK 越权校验**：完整 schema 校验由 SDK `models.config.setProvider` / `ModelRuntime`
 * 执行，非法就回滚并带回字段精确的原话（如 `providers.mine.baseUrl: must be string`）。
 * 表单只负责三件事：
 *  1. 读出已有配置时**不丢字段**：认不得的键（`modelOverrides`、`imageModelOverrides`、`classifierModelOverrides`、
 *     `oauth`、`samplingParams`、`promptCache`、`compat` 其余高级项…）原样保留在 [extra] / [CompatForm.extra] / [ModelForm.costExtra]；
 *  2. 空的就不写（不写 `""`，不写 `NaN`），并严格按官方三类模型（`chat` / `image` / `classifier`）只写出合法字段；
 *  3. 数字、请求头、必填上下文或跨类型协议明显不合法时就地给出明确提示。
 */
data class ProviderForm(
    val id: String = "",
    /** 显示名（`name`）；空 = 用 id。 */
    val name: String = "",
    val baseUrl: String = "",
    val api: String = "",
    val apiKey: String = "",
    /**
     * `authHeader`：把解析出的 API Key 作为 `Authorization: Bearer …` 发出。要求 `apiKey` 存在
     * （SDK 在组装供应商时检查：`authHeader requires a resolved API key`，原话会被带回）。
     * 只有 true 才写；false 是 SDK 默认值，不写。
     */
    val authHeader: Boolean = false,
    /** 每行 `名称: 值`。 */
    val headersText: String = "",
    /** 兼容参数（`compat`）；未设的字段不写出，保留由 SDK 按 URL 自动探测。 */
    val compat: CompatForm = CompatForm(),
    val models: List<ModelForm> = emptyList(),
    val extra: JsonObject = JsonObject(emptyMap()),
) {
    /** 官方 Pi 1.11.0 `models.json` `models[].type` 判别类型。 */
    enum class ModelType(val wire: String) {
        Chat("chat"),
        Image("image"),
        Classifier("classifier"),
        ;

        companion object {
            fun fromWire(raw: String?): ModelType = when (raw?.trim()?.lowercase()) {
                "image" -> Image
                "classifier" -> Classifier
                else -> Chat
            }
        }
    }

    /**
     * 兼容参数（对齐 `@earendil-works/pi-ai` `ProviderCompat` 与 System One `SystemOneCompat`）。
     * 布尔项为三态：`null` = 自动探测（不写），`true` / `false` = 显式覆盖。
     * 表单未覆盖的高级 `compat` 键（如 `openRouterRouting`、`chatTemplateKwargs`）全部保留在 [extra]。
     */
    data class CompatForm(
        val thinkingFormat: String = "",
        val maxTokensField: String = "",
        val supportsDeveloperRole: Boolean? = null,
        val supportsReasoningEffort: Boolean? = null,
        val supportsStore: Boolean? = null,
        val supportsStrictMode: Boolean? = null,
        /** System One 决策模型图片入参格式：`"assets"` | `"images"` | `"state-image-urls"`（空 = 自动探测）。 */
        val imageInput: String = "",
        /** System One 决策模型携带图片时是否附带 `TypeSafe-Danger-Zone-Images: true` 请求头。 */
        val sendImageOptInHeader: Boolean? = null,
        val extra: JsonObject = JsonObject(emptyMap()),
    ) {
        val hasUiFields: Boolean
            get() = thinkingFormat.isNotBlank() || maxTokensField.isNotBlank() ||
                supportsDeveloperRole != null || supportsReasoningEffort != null ||
                supportsStore != null || supportsStrictMode != null ||
                imageInput.isNotBlank() || sendImageOptInHeader != null

        val hasClassifierUiFields: Boolean
            get() = imageInput.isNotBlank() || sendImageOptInHeader != null

        val isEmpty: Boolean get() = !hasUiFields && extra.isEmpty()

        fun toJsonObject(classifierOnly: Boolean = false): JsonObject? {
            val out = LinkedHashMap<String, JsonElement>()
            if (classifierOnly) {
                for ((k, v) in extra) {
                    if (k !in CHAT_ONLY_KEYS) out[k] = v
                }
                put(out, "imageInput", imageInput)
                if (sendImageOptInHeader != null) out["sendImageOptInHeader"] = JsonPrimitive(sendImageOptInHeader)
                else out.remove("sendImageOptInHeader")
                return if (out.isEmpty()) null else JsonObject(out)
            }
            if (isEmpty) return null
            out.putAll(extra)
            put(out, "thinkingFormat", thinkingFormat)
            put(out, "maxTokensField", maxTokensField)
            if (supportsDeveloperRole != null) out["supportsDeveloperRole"] = JsonPrimitive(supportsDeveloperRole)
            else out.remove("supportsDeveloperRole")
            if (supportsReasoningEffort != null) out["supportsReasoningEffort"] = JsonPrimitive(supportsReasoningEffort)
            else out.remove("supportsReasoningEffort")
            if (supportsStore != null) out["supportsStore"] = JsonPrimitive(supportsStore)
            else out.remove("supportsStore")
            if (supportsStrictMode != null) out["supportsStrictMode"] = JsonPrimitive(supportsStrictMode)
            else out.remove("supportsStrictMode")
            put(out, "imageInput", imageInput)
            if (sendImageOptInHeader != null) out["sendImageOptInHeader"] = JsonPrimitive(sendImageOptInHeader)
            else out.remove("sendImageOptInHeader")
            return if (out.isEmpty()) null else JsonObject(out)
        }

        companion object {
            private val CHAT_ONLY_KEYS = setOf(
                "thinkingFormat",
                "maxTokensField",
                "supportsDeveloperRole",
                "supportsReasoningEffort",
                "supportsStore",
                "supportsStrictMode",
            )
            private val KNOWN_KEYS = CHAT_ONLY_KEYS + setOf(
                "imageInput",
                "sendImageOptInHeader",
            )

            fun from(obj: JsonObject?): CompatForm {
                if (obj == null) return CompatForm()
                return CompatForm(
                    thinkingFormat = str(obj["thinkingFormat"]),
                    maxTokensField = str(obj["maxTokensField"]),
                    supportsDeveloperRole = (obj["supportsDeveloperRole"] as? JsonPrimitive)?.booleanOrNull,
                    supportsReasoningEffort = (obj["supportsReasoningEffort"] as? JsonPrimitive)?.booleanOrNull,
                    supportsStore = (obj["supportsStore"] as? JsonPrimitive)?.booleanOrNull,
                    supportsStrictMode = (obj["supportsStrictMode"] as? JsonPrimitive)?.booleanOrNull,
                    imageInput = str(obj["imageInput"]),
                    sendImageOptInHeader = (obj["sendImageOptInHeader"] as? JsonPrimitive)?.booleanOrNull,
                    extra = JsonObject(obj.filterKeys { it !in KNOWN_KEYS }),
                )
            }
        }
    }

    data class ModelForm(
        val id: String = "",
        /** 官方 `models[].type`：`Chat`（默认可省）/ `Image`（生图）/ `Classifier`（决策）。 */
        val type: ModelType = ModelType.Chat,
        val name: String = "",
        /**
         * 协议（`api`）：
         * - `Chat`：留空则沿用供应商顶层 `api`；
         * - `Image` / `Classifier`：不继承供应商顶层 `api`，须在模型级填写（覆盖同类型同 ID 内置模型时除外）。
         */
        val api: String = "",
        /** 可选单模型地址覆盖（留空则沿用供应商 `baseUrl`）。 */
        val baseUrl: String = "",
        val reasoning: Boolean = false,
        /**
         * 思考档位映射（`thinkingLevelMap`，仅 `Chat` 有效）：
         * - 键限定为 `off | minimal | low | medium | high | xhigh | max`；
         * - 值为非空字符串表示传给上游的档位值，`null` 表示隐藏该档位；
         * - 留空表示沿用 Pi 默认 5 档（`off..high`），`xhigh` / `max` 需显式映射才会开放。
         */
        val thinkingLevelMap: Map<String, String?> = emptyMap(),
        val acceptsImages: Boolean = false,
        /** `input` 数组中除 `text`/`image` 之外的其他模态，切换开关时原样保留。 */
        val extraInputModalities: List<String> = emptyList(),
        /** 仅 `Image` 有效：`output` 是否包含 `"text"`（官方默认 `["image"]`，开启后写出 `["image", "text"]`）。 */
        val outputsText: Boolean = false,
        /** 仅 `Image` 有效：`output` 数组中除 `image`/`text` 之外的其他模态，原样保留。 */
        val extraOutputModalities: List<String> = emptyList(),
        /** 上下文窗口（`Chat` 可选默认 128000；`Classifier` 必填正整数；`Image` 不适用）。 */
        val contextWindow: String = "",
        /** 最大输出 token（仅 `Chat` 有效）。 */
        val maxTokens: String = "",
        /** 单模型级自定义请求头（每行 `名称: 值`，对齐 `models.schema.json` `models[].headers`）。 */
        val headersText: String = "",
        /**
         * 价格，**美元 / 百万 token**（SDK 的 `ModelCostSchema`：`input` `output` `cacheRead` `cacheWrite`
         * 四项**全部必填**）。空 = 没写。只要写了其中任何一项，就必须有输入与输出；缓存读写不填按 0 写出。
         */
        val costInput: String = "",
        val costOutput: String = "",
        val costCacheRead: String = "",
        val costCacheWrite: String = "",
        /** 图片输出单价（美元 / 百万 token，留空则沿用 `output`）。 */
        val costImageOutput: String = "",
        /** `cost` 里表单没有界面的字段（`tiers` 分档价），原样带回。 */
        val costExtra: JsonObject = JsonObject(emptyMap()),
        /** 单模型级 `compat` 覆盖（`Chat` 用全部 compat；`Classifier` 仅 System One compat；`Image` 不适用）。 */
        val compat: CompatForm = CompatForm(),
        val extra: JsonObject = JsonObject(emptyMap()),
    ) {
        val hasCost: Boolean
            get() = listOf(costInput, costOutput, costCacheRead, costCacheWrite, costImageOutput).any { it.isNotBlank() }

        val hasCustomThinkingLevels: Boolean
            get() = thinkingLevelMap.isNotEmpty()

        /** 是否是点击「添加模型」后尚未填写任何字段的纯空白占位行。 */
        val isBlankPlaceholder: Boolean
            get() = id.isBlank() &&
                type == ModelType.Chat &&
                name.isBlank() &&
                api.isBlank() &&
                baseUrl.isBlank() &&
                !reasoning &&
                thinkingLevelMap.isEmpty() &&
                !acceptsImages &&
                extraInputModalities.isEmpty() &&
                !outputsText &&
                extraOutputModalities.isEmpty() &&
                contextWindow.isBlank() &&
                maxTokens.isBlank() &&
                headersText.isBlank() &&
                !hasCost &&
                costExtra.isEmpty() &&
                compat.isEmpty &&
                extra.isEmpty()
    }

    /** 若该 provider 在 `models.json` 里配置了 `modelOverrides` / `imageModelOverrides` / `classifierModelOverrides`，返回总覆盖条数。 */
    val modelOverridesCount: Int
        get() = ((extra["modelOverrides"] as? JsonObject)?.size ?: 0) +
            ((extra["imageModelOverrides"] as? JsonObject)?.size ?: 0) +
            ((extra["classifierModelOverrides"] as? JsonObject)?.size ?: 0)

    sealed interface Result {
        data class Ok(val json: JsonObject) : Result
        data class Invalid(val message: String) : Result
    }

    fun toJson(): Result {
        if (models.any { it.id.isBlank() }) return Result.Invalid(tr("有模型没有填 ID。", "A model is missing its ID."))
        // 官方允许同供应商下不同 type 共享同一个模型 ID（例如 chat + classifier 或 chat + image）；仅同 type 同 ID 才算重复。
        val seenKeys = HashSet<Pair<ModelType, String>>(models.size)
        for (m in models) {
            val key = m.type to m.id.trim()
            if (!seenKeys.add(key)) {
                val typeLabel = when (m.type) {
                    ModelType.Chat -> tr("对话", "chat")
                    ModelType.Image -> tr("生图", "image")
                    ModelType.Classifier -> tr("决策", "classifier")
                }
                return Result.Invalid(
                    tr("同一类型下模型 ID 重复（$typeLabel）：${key.second}", "Duplicate $typeLabel model ID: ${key.second}"),
                )
            }
        }
        val headers = parseHeaders(headersText)
            ?: return Result.Invalid(tr("请求头每行要写成「名称: 值」。", "Headers must be written as \"Name: Value\" per line."))

        val out = LinkedHashMap<String, JsonElement>(extra)
        put(out, "name", name)
        put(out, "baseUrl", baseUrl)
        put(out, "api", api)
        put(out, "apiKey", apiKey)
        if (authHeader) out["authHeader"] = JsonPrimitive(true) else out.remove("authHeader")
        if (headers.isEmpty()) out.remove("headers") else out["headers"] = JsonObject(headers.mapValues { JsonPrimitive(it.value) })
        if (!extra.containsKey("compat")) {
            val c = compat.toJsonObject()
            if (c == null) out.remove("compat") else out["compat"] = c
        }

        val modelJson = ArrayList<JsonElement>(models.size)
        for (m in models) {
            val modelId = m.id.trim()
            val modelApi = m.api.trim()
            // 严格对齐官方 provider-composer.js checkApiType：跨类型填写官方内置协议立即报错。
            apiTypeMismatchError(modelId, m.type, modelApi)?.let { return Result.Invalid(it) }
            val modelHeaders = parseHeaders(m.headersText)
                ?: return Result.Invalid(
                    tr("「$modelId」的请求头每行要写成「名称: 值」。", "Headers for \"$modelId\" must be \"Name: Value\" per line."),
                )

            val o = LinkedHashMap<String, JsonElement>(m.extra)
            o["id"] = JsonPrimitive(modelId)
            put(o, "name", m.name)
            put(o, "api", m.api)
            put(o, "baseUrl", m.baseUrl)
            if (modelHeaders.isEmpty()) o.remove("headers") else o["headers"] = JsonObject(modelHeaders.mapValues { JsonPrimitive(it.value) })

            // 共享 input 模态：若原始 input 非数组则保留在 extra；否则按开关 + 额外模态干净重组。
            if (!m.extra.containsKey("input")) {
                val extraMods = m.extraInputModalities.map { it.trim() }.filter { it.isNotEmpty() && it != "text" && it != "image" }.distinct()
                if (extraMods.isNotEmpty()) {
                    val assembled = buildList {
                        add(JsonPrimitive("text"))
                        if (m.acceptsImages) add(JsonPrimitive("image"))
                        extraMods.forEach { add(JsonPrimitive(it)) }
                    }
                    o["input"] = JsonArray(assembled)
                } else if (m.acceptsImages) {
                    o["input"] = JsonArray(listOf(JsonPrimitive("text"), JsonPrimitive("image")))
                } else {
                    o.remove("input")
                }
            }

            // 共享 cost：extra 里有 cost 表示非对象，原样留着。
            if (!m.extra.containsKey("cost")) {
                when (val cost = costJson(m)) {
                    is CostResult.Invalid -> return Result.Invalid(cost.message)
                    is CostResult.None -> o.remove("cost")
                    is CostResult.Value -> o["cost"] = cost.json
                }
            }

            when (m.type) {
                ModelType.Chat -> {
                    o.remove("type")
                    o.remove("output")
                    if (m.reasoning) o["reasoning"] = JsonPrimitive(true) else o.remove("reasoning")
                    if (!m.extra.containsKey("thinkingLevelMap")) {
                        val cleanedMap = orderedThinkingLevelMap(m.thinkingLevelMap)
                        if (m.reasoning && cleanedMap.isNotEmpty()) {
                            o["thinkingLevelMap"] = JsonObject(
                                cleanedMap.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) },
                            )
                        } else {
                            o.remove("thinkingLevelMap")
                        }
                    }
                    for ((key, label, text) in listOf(
                        Triple("contextWindow", tr("上下文窗口", "Context Window"), m.contextWindow),
                        Triple("maxTokens", tr("最大输出", "Max Output"), m.maxTokens),
                    )) {
                        val t = text.trim()
                        if (t.isEmpty()) {
                            o.remove(key)
                            continue
                        }
                        val n = t.toLongOrNull()?.takeIf { it > 0 }
                            ?: return Result.Invalid(tr("「$modelId」的$label 要是正整数。", "$label for \"$modelId\" must be a positive integer."))
                        o[key] = JsonPrimitive(n)
                    }
                    if (!m.extra.containsKey("compat")) {
                        val mc = m.compat.toJsonObject()
                        if (mc == null) o.remove("compat") else o["compat"] = mc
                    }
                }

                ModelType.Image -> {
                    o["type"] = JsonPrimitive(ModelType.Image.wire)
                    // 官方 ImageModelDefinitionSchema 不包含对话/决策字段，切换类型时彻底清掉避免 SDK 拒收。
                    for (forbidden in IMAGE_FORBIDDEN_KEYS) o.remove(forbidden)
                    if (!m.extra.containsKey("output")) {
                        val extraOut = m.extraOutputModalities.map { it.trim() }
                            .filter { it.isNotEmpty() && it != "image" && it != "text" }
                            .distinct()
                        if (m.outputsText || extraOut.isNotEmpty()) {
                            val assembled = buildList {
                                add(JsonPrimitive("image"))
                                if (m.outputsText) add(JsonPrimitive("text"))
                                extraOut.forEach { add(JsonPrimitive(it)) }
                            }
                            o["output"] = JsonArray(assembled)
                        } else {
                            // `["image"]` 是官方默认值，留空保持精简。
                            o.remove("output")
                        }
                    }
                }

                ModelType.Classifier -> {
                    o["type"] = JsonPrimitive(ModelType.Classifier.wire)
                    for (forbidden in CLASSIFIER_FORBIDDEN_KEYS) o.remove(forbidden)
                    val ctxText = m.contextWindow.trim()
                    val ctxNum = ctxText.toLongOrNull()?.takeIf { it > 0 }
                        ?: return Result.Invalid(
                            tr(
                                "决策模型「$modelId」必须填写正整数上下文窗口（contextWindow）。",
                                "Classifier model \"$modelId\" requires a positive integer contextWindow.",
                            ),
                        )
                    o["contextWindow"] = JsonPrimitive(ctxNum)
                    if (!m.extra.containsKey("compat")) {
                        val mc = m.compat.toJsonObject(classifierOnly = true)
                        if (mc == null) o.remove("compat") else o["compat"] = mc
                    }
                }
            }

            modelJson += JsonObject(o)
        }
        if (modelJson.isEmpty()) out.remove("models") else out["models"] = JsonArray(modelJson)
        return Result.Ok(JsonObject(out))
    }

    private sealed interface CostResult {
        data object None : CostResult
        data class Value(val json: JsonObject) : CostResult
        data class Invalid(val message: String) : CostResult
    }

    private fun costJson(m: ModelForm): CostResult {
        if (!m.hasCost) return CostResult.None
        val label = m.id.trim()
        fun parse(text: String, what: String): Any? {
            val t = text.trim()
            if (t.isEmpty()) return null
            val d = t.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                ?: return CostResult.Invalid(tr("「$label」的$what 要是不小于 0 的数字。", "$what for \"$label\" must be a number >= 0."))
            return d
        }
        val parsed = listOf(
            "input" to parse(m.costInput, tr("输入价格", "Input price")),
            "output" to parse(m.costOutput, tr("输出价格", "Output price")),
            "cacheRead" to parse(m.costCacheRead, tr("缓存读取价格", "Cache read price")),
            "cacheWrite" to parse(m.costCacheWrite, tr("缓存写入价格", "Cache write price")),
            "imageOutput" to parse(m.costImageOutput, tr("图片输出价格", "Image output price")),
        )
        parsed.forEach { (_, v) -> if (v is CostResult.Invalid) return v }
        val byKey = parsed.associate { (k, v) -> k to (v as Double?) }
        if (byKey["input"] == null || byKey["output"] == null) {
            return CostResult.Invalid(
                tr(
                    "「$label」的价格要同时填输入和输出（缓存读写不填按 0）。",
                    "Pricing for \"$label\" requires both input and output rates (cache rates default to 0).",
                ),
            )
        }
        val out = LinkedHashMap<String, JsonElement>(m.costExtra)
        for (key in listOf("input", "output", "cacheRead", "cacheWrite")) out[key] = number(byKey[key] ?: 0.0)
        val imgOut = byKey["imageOutput"]
        if (imgOut != null) out["imageOutput"] = number(imgOut) else out.remove("imageOutput")
        return CostResult.Value(JsonObject(out))
    }

    companion object {
        val MODEL_THINKING_LEVELS: List<String> = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
        private val MODEL_THINKING_LEVEL_SET: Set<String> = MODEL_THINKING_LEVELS.toSet()

        /** 官方 `@earendil-works/pi-ai@1.11.0` `KnownApi` / `KnownImageApi` / `KnownClassifierApi` 集合。 */
        val KNOWN_CHAT_APIS: Set<String> = setOf(
            "openai-completions",
            "openai-responses",
            "anthropic-messages",
            "google-generative-ai",
            "google-vertex",
            "google-interactions",
            "openai-codex-responses",
            "azure-openai-responses",
            "mistral-conversations",
            "bedrock-converse-stream",
            "pi-messages",
        )
        val KNOWN_IMAGE_APIS: Set<String> = setOf(
            "openrouter-images",
            "openrouter-chat-images",
            "pi-image",
        )
        val KNOWN_CLASSIFIER_APIS: Set<String> = setOf(
            "typesafe-system-one",
            "cloudflare-workers-ai-system-one",
            "openai-decisions",
            "llama-cpp-classify",
            "pi-decision",
        )

        private val IMAGE_FORBIDDEN_KEYS = setOf(
            "reasoning",
            "thinkingLevelMap",
            "contextWindow",
            "maxTokens",
            "compat",
            "promptCache",
            "samplingParams",
            "samplingParamsByThinkingLevel",
        )
        private val CLASSIFIER_FORBIDDEN_KEYS = setOf(
            "reasoning",
            "thinkingLevelMap",
            "maxTokens",
            "output",
            "promptCache",
            "samplingParams",
            "samplingParamsByThinkingLevel",
        )

        /** 校验显式填写的官方内置 `api` 是否与 `type` 匹配（对齐官方 `provider-composer.js#checkApiType`）。 */
        fun apiTypeMismatchError(modelId: String, type: ModelType, api: String): String? {
            val a = api.trim()
            if (a.isEmpty()) return null
            val expectedType = when (a) {
                in KNOWN_CHAT_APIS -> ModelType.Chat
                in KNOWN_IMAGE_APIS -> ModelType.Image
                in KNOWN_CLASSIFIER_APIS -> ModelType.Classifier
                else -> return null
            }
            if (expectedType == type) return null
            val targetName = when (expectedType) {
                ModelType.Chat -> tr("对话（chat）", "chat")
                ModelType.Image -> tr("生图（image）", "image")
                ModelType.Classifier -> tr("决策（classifier）", "classifier")
            }
            return tr(
                "「$modelId」的协议「$a」属于$targetName 协议，请将模型类型切换为$targetName 或更换匹配协议。",
                "API \"$a\" for \"$modelId\" is a $targetName API; switch model type to $targetName or pick a matching API.",
            )
        }

        /**
         * 计算该 `thinkingLevelMap` 在 Pi SDK 下实际生效的思考档位（严格对齐 `pi-ai/dist/models.js`）：
         * `off..high` 默认启用，仅在显式映射为 `null` 时隐藏；`xhigh` / `max` 仅在映射到非 null 字符串时启用。
         */
        fun effectiveThinkingLevels(map: Map<String, String?>): List<String> =
            MODEL_THINKING_LEVELS.filter { level ->
                val hasKey = map.containsKey(level)
                val value = map[level]
                when {
                    hasKey && value == null -> false
                    level == "xhigh" || level == "max" -> value != null
                    else -> true
                }
            }

        /**
         * 切换单个思考档位：
         * - 至少保留 1 个有效档位；
         * - 保留其余档位已自定义的 wire 映射值；
         * - 全部回到默认 5 档时收敛为空 Map。
         */
        fun toggleThinkingLevel(map: Map<String, String?>, level: String): Map<String, String?> {
            if (level !in MODEL_THINKING_LEVEL_SET) return map
            val effective = effectiveThinkingLevels(map)
            val enabled = level in effective
            if (enabled && effective.size <= 1) return map
            val next = LinkedHashMap<String, String?>(map)
            if (level == "xhigh" || level == "max") {
                if (enabled) next.remove(level) else next[level] = level
            } else {
                if (enabled) next[level] = null else next.remove(level)
            }
            return orderedThinkingLevelMap(next)
        }

        private fun orderedThinkingLevelMap(raw: Map<String, String?>): Map<String, String?> {
            if (raw.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String?>()
            for (lvl in MODEL_THINKING_LEVELS) {
                if (!raw.containsKey(lvl)) continue
                val v = raw[lvl]
                if (v == null) out[lvl] = null
                else if (v.isNotBlank()) out[lvl] = v.trim()
            }
            return out
        }

        /** 整数价格写成整数（`3` 而不是 `3.0`），其余按原值。 */
        private fun number(d: Double): JsonPrimitive =
            if (d == Math.floor(d) && Math.abs(d) < 1e15) JsonPrimitive(d.toLong()) else JsonPrimitive(d)

        /** 已有 provider → 表单。认得的字段进表单，其余进 extra。 */
        fun from(id: String, provider: JsonObject): ProviderForm {
            val known = setOf("name", "baseUrl", "api", "apiKey", "authHeader", "headers", "compat", "models")
            val compatObj = provider["compat"] as? JsonObject
            val headers = (provider["headers"] as? JsonObject)?.entries
                ?.joinToString("\n") { (k, v) -> "$k: ${(v as? JsonPrimitive)?.content ?: v}" }.orEmpty()
            val models = (provider["models"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { m ->
                val knownModel = setOf(
                    "id",
                    "type",
                    "name",
                    "api",
                    "baseUrl",
                    "reasoning",
                    "thinkingLevelMap",
                    "input",
                    "output",
                    "contextWindow",
                    "maxTokens",
                    "headers",
                    "cost",
                    "compat",
                )
                val modelType = ModelType.fromWire(str(m["type"]))
                val costObj = m["cost"] as? JsonObject
                val mCompatObj = m["compat"] as? JsonObject
                val mHeadersObj = m["headers"] as? JsonObject
                val mHeadersText = mHeadersObj?.entries
                    ?.joinToString("\n") { (k, v) -> "$k: ${(v as? JsonPrimitive)?.content ?: v}" }.orEmpty()
                val tMapObj = m["thinkingLevelMap"] as? JsonObject
                val tMapIsPlain = tMapObj != null && tMapObj.entries.all { (k, v) ->
                    k in MODEL_THINKING_LEVEL_SET &&
                        (v is JsonNull || (v is JsonPrimitive && v.isString && v.content.isNotBlank()))
                }
                val parsedThinkingMap = if (tMapObj != null && tMapIsPlain) {
                    orderedThinkingLevelMap(
                        tMapObj.mapValues { (_, v) ->
                            when (v) {
                                is JsonNull -> null
                                is JsonPrimitive -> v.content.trim()
                                else -> null
                            }
                        },
                    )
                } else {
                    emptyMap()
                }
                val inputEl = m["input"]
                val inputArr = inputEl as? JsonArray
                val inputIsValidArray = inputEl == null || (
                    inputArr != null && inputArr.all { it is JsonPrimitive && it.isString }
                    )
                val inputModalities = if (inputIsValidArray) {
                    inputArr.orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) }
                } else {
                    emptyList()
                }
                val outputEl = m["output"]
                val outputArr = outputEl as? JsonArray
                val outputIsValidArray = outputEl == null || (
                    outputArr != null && outputArr.all { it is JsonPrimitive && it.isString }
                    )
                val outputModalities = if (outputIsValidArray) {
                    outputArr.orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) }
                } else {
                    emptyList()
                }
                val costKeys = setOf("input", "output", "cacheRead", "cacheWrite", "imageOutput")
                ModelForm(
                    id = str(m["id"]),
                    type = modelType,
                    name = str(m["name"]),
                    api = str(m["api"]),
                    baseUrl = str(m["baseUrl"]),
                    reasoning = modelType == ModelType.Chat && (m["reasoning"] as? JsonPrimitive)?.content == "true",
                    thinkingLevelMap = if (modelType == ModelType.Chat) parsedThinkingMap else emptyMap(),
                    acceptsImages = inputModalities.contains("image"),
                    extraInputModalities = inputModalities.filter { it != "text" && it != "image" }.distinct(),
                    outputsText = modelType == ModelType.Image && outputModalities.contains("text"),
                    extraOutputModalities = if (modelType == ModelType.Image) {
                        outputModalities.filter { it != "image" && it != "text" }.distinct()
                    } else {
                        emptyList()
                    },
                    contextWindow = str(m["contextWindow"]),
                    maxTokens = if (modelType == ModelType.Chat) str(m["maxTokens"]) else "",
                    headersText = mHeadersText,
                    costInput = str(costObj?.get("input")),
                    costOutput = str(costObj?.get("output")),
                    costCacheRead = str(costObj?.get("cacheRead")),
                    costCacheWrite = str(costObj?.get("cacheWrite")),
                    costImageOutput = str(costObj?.get("imageOutput")),
                    costExtra = JsonObject(costObj?.filterKeys { it !in costKeys }.orEmpty()),
                    compat = CompatForm.from(mCompatObj),
                    extra = JsonObject(
                        m.filterKeys {
                            it !in knownModel ||
                                (it == "input" && !inputIsValidArray) ||
                                (it == "output" && !outputIsValidArray) ||
                                (it == "headers" && mHeadersObj == null) ||
                                (it == "cost" && costObj == null) ||
                                (it == "compat" && mCompatObj == null) ||
                                (it == "thinkingLevelMap" && !tMapIsPlain)
                        },
                    ),
                )
            }
            return ProviderForm(
                id = id,
                name = str(provider["name"]),
                baseUrl = str(provider["baseUrl"]),
                api = str(provider["api"]),
                apiKey = str(provider["apiKey"]),
                authHeader = (provider["authHeader"] as? JsonPrimitive)?.content == "true",
                headersText = headers,
                compat = CompatForm.from(compatObj),
                models = models,
                extra = JsonObject(
                    provider.filterKeys {
                        it !in known || (it == "compat" && compatObj == null)
                    },
                ),
            )
        }

        /** `名称: 值` 逐行；空行忽略；任何一行没有冒号或名称为空就整体不合法（null）。 */
        fun parseHeaders(text: String): Map<String, String>? {
            val out = LinkedHashMap<String, String>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val at = line.indexOf(':')
                if (at <= 0) return null
                out[line.substring(0, at).trim()] = line.substring(at + 1).trim()
            }
            return out
        }

        private fun put(into: MutableMap<String, JsonElement>, key: String, value: String) {
            val v = value.trim()
            if (v.isEmpty()) into.remove(key) else into[key] = JsonPrimitive(v)
        }

        /**
         * 对齐 Pi 1.11.0 `provider-composer.js` (`applyModelsJson`) 的硬校验规则：
         * 仅填 `name` 或顶层 `api` 对内置供应商无效，至少必须提供以下字段之一：
         * `baseUrl`、`headers`、`compat`、`modelOverrides`、`imageModelOverrides`、`classifierModelOverrides`、`models`、`apiKey`、`oauth`、`authHeader`。
         */
        fun hasEffectiveOverride(json: JsonObject): Boolean {
            val models = json["models"] as? JsonArray
            val overrides = json["modelOverrides"] as? JsonObject
            val imageOverrides = json["imageModelOverrides"] as? JsonObject
            val classifierOverrides = json["classifierModelOverrides"] as? JsonObject
            return !models.isNullOrEmpty() ||
                json.containsKey("baseUrl") ||
                json.containsKey("headers") ||
                json.containsKey("compat") ||
                !overrides.isNullOrEmpty() ||
                !imageOverrides.isNullOrEmpty() ||
                !classifierOverrides.isNullOrEmpty() ||
                json.containsKey("apiKey") ||
                json.containsKey("oauth") ||
                json.containsKey("authHeader")
        }

        /**
         * 清理 Pi SDK 返回的重复前缀（如 `Provider "deepseek": Provider deepseek: ...`）
         * 并把高频校验错误翻译成可操作的中文 / 英文提示（兼容 Pi 1.7.0 – 1.11.0）。
         */
        fun formatSdkProviderError(
            raw: String?,
            providerId: String,
            overriding: Boolean,
            hasExistingOverride: Boolean,
        ): String {
            val cleaned = raw.orEmpty()
                .trim()
                .replace(Regex("""^Provider\s+"?[^":]+"?:\s*Provider\s+"?[^":]+"?:\s*"""), "")
                .replace(Regex("""^Provider\s+"?[^":]+"?:\s*"""), "")
                .trim()
            return when {
                cleaned.contains("must specify \"baseUrl\", \"headers\", \"compat\", \"modelOverrides\"") -> {
                    val base = if (overriding) {
                        tr(
                            "Pi 要求至少填写 Base URL、请求头、兼容参数、API Key 或自定义模型中的一项。注意：单独修改显示名或顶层「接口协议 (api)」不会改变「$providerId」的内置模型；如需为某个内置模型更换协议，请在下方「添加模型」填入同名模型 ID 并指定协议。",
                            "Pi requires at least one of Base URL, headers, compat, API key, or custom models. Note: changing only Display Name or top-level API does not change built-in models for \"$providerId\" — add a model entry below with the same ID to override a built-in model's protocol.",
                        )
                    } else {
                        tr(
                            "至少需要填写 Base URL、请求头、兼容参数、API Key 或自定义模型中的一项。",
                            "Specify at least one of Base URL, headers, compat, API key, or custom models.",
                        )
                    }
                    if (hasExistingOverride) {
                        base + tr(" 如需恢复内置默认，请点左下角「移除覆盖」。", " To restore defaults, tap \"Remove\" at the bottom left.")
                    } else {
                        base
                    }
                }
                cleaned.contains("authHeader requires a resolved API key") -> tr(
                    "已开启「Authorization Bearer 头发密钥」，但当前未能解析出 API Key。请在外层凭据或上方 API Key 中填写密钥，或关闭该开关。",
                    "\"Authorization Bearer\" requires a resolved API key. Add one in credentials/above, or turn this switch off.",
                )
                cleaned.contains("\"baseUrl\" is required when defining custom models") -> tr(
                    "定义了自定义模型时，必须填写供应商 Base URL（或在每个模型的高级配置中填写单模型 Base URL）。",
                    "\"Base URL\" is required when defining custom models (either at provider level or per model).",
                )
                cleaned.contains("no \"api\" specified") -> tr(
                    "有模型未指定协议（api）。注意：生图（image）和决策（classifier）模型不会继承供应商顶层 api，必须在模型本身填写协议。",
                    "A model is missing its \"api\". Note: image and classifier models do not inherit provider-level api and must set api on the model itself.",
                )
                cleaned.contains("is an image API") -> tr(
                    "该协议属于生图（image）协议，请将对应模型的类型切换为「生图（image）」。",
                    "This API is an image API. Set the model's type to \"image\".",
                )
                cleaned.contains("is a classifier API") -> tr(
                    "该协议属于决策（classifier）协议，请将对应模型的类型切换为「决策（classifier）」。",
                    "This API is a classifier API. Set the model's type to \"classifier\".",
                )
                cleaned.contains("is a chat API") -> tr(
                    "该协议属于对话（chat）协议，请将对应模型的类型切换为「对话（chat）」。",
                    "This API is a chat API. Set the model's type to \"chat\".",
                )
                cleaned.isNotEmpty() -> cleaned
                else -> tr("保存失败，请检查配置。", "Save failed. Please check your configuration.")
            }
        }

        private fun formatPrice(d: Double?): String {
            if (d == null || !d.isFinite() || d < 0.0) return ""
            return java.math.BigDecimal.valueOf(d).stripTrailingZeros().let {
                if (it.scale() < 0) it.setScale(0) else it
            }.toPlainString()
        }

        /** 将上游接口探测（含内置目录补全）到的模型映射为表单条目；按模型类型无损保留对应能力与 `inputLimits`。 */
        fun fromProbedModel(
            id: String,
            name: String? = null,
            contextWindow: Int? = null,
            maxTokens: Int? = null,
            reasoning: Boolean? = null,
            acceptsImages: Boolean? = null,
            thinkingLevelMap: Map<String, String?>? = null,
            costInput: Double? = null,
            costOutput: Double? = null,
            costCacheRead: Double? = null,
            costCacheWrite: Double? = null,
            costImageOutput: Double? = null,
            inputLimits: JsonObject? = null,
            type: String = "chat",
            api: String? = null,
            output: List<String>? = null,
            compat: JsonObject? = null,
        ): ModelForm {
            val cleanId = id.trim()
            val modelType = ModelType.fromWire(type)
            val cleanName = name?.trim()?.takeIf { it.isNotEmpty() && it != cleanId }.orEmpty()
            val cleanApi = api?.trim().orEmpty()
            val cleanedMap = if (modelType == ModelType.Chat) orderedThinkingLevelMap(thinkingLevelMap.orEmpty()) else emptyMap()
            val effectiveReasoning = modelType == ModelType.Chat && (reasoning ?: cleanedMap.values.any { it != null })
            val hasValidCost = costInput != null && costOutput != null &&
                costInput.isFinite() && costOutput.isFinite() && costInput >= 0.0 && costOutput >= 0.0
            val extraMap = buildMap<String, JsonElement> {
                if (inputLimits != null && inputLimits.isNotEmpty()) {
                    put("inputLimits", inputLimits)
                }
            }
            val cleanOutput = output.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            return ModelForm(
                id = cleanId,
                type = modelType,
                name = cleanName,
                api = if (modelType != ModelType.Chat) cleanApi else "",
                reasoning = effectiveReasoning,
                thinkingLevelMap = if (effectiveReasoning) cleanedMap else emptyMap(),
                acceptsImages = acceptsImages == true,
                outputsText = modelType == ModelType.Image && cleanOutput.contains("text"),
                extraOutputModalities = if (modelType == ModelType.Image) {
                    cleanOutput.filter { it != "image" && it != "text" }.distinct()
                } else {
                    emptyList()
                },
                contextWindow = if (modelType != ModelType.Image) {
                    contextWindow?.takeIf { it > 0 }?.toString().orEmpty()
                } else {
                    ""
                },
                maxTokens = if (modelType == ModelType.Chat) {
                    maxTokens?.takeIf { it > 0 }?.toString().orEmpty()
                } else {
                    ""
                },
                costInput = if (hasValidCost) formatPrice(costInput) else "",
                costOutput = if (hasValidCost) formatPrice(costOutput) else "",
                costCacheRead = if (hasValidCost && (costCacheRead ?: 0.0) > 0.0) formatPrice(costCacheRead) else "",
                costCacheWrite = if (hasValidCost && (costCacheWrite ?: 0.0) > 0.0) formatPrice(costCacheWrite) else "",
                costImageOutput = if (hasValidCost && costImageOutput != null) formatPrice(costImageOutput) else "",
                compat = if (modelType == ModelType.Classifier) CompatForm.from(compat) else CompatForm(),
                extra = JsonObject(extraMap),
            )
        }

        /**
         * 用参考能力（上游探测或 Pi 内置目录）为已有 [ModelForm] 做**非破坏性补全**：
         * 严格按 `type` 隔离（绝不把 chat 字段写入 image/classifier），只填充空白/未开启项，保留用户已手调项。
         */
        fun enrichModel(current: ModelForm, reference: ModelForm): Pair<ModelForm, Int> {
            if (current.type != reference.type) return current to 0
            var changed = 0
            var next = current
            if (next.name.isBlank() && reference.name.isNotBlank() && reference.name != next.id.trim()) {
                next = next.copy(name = reference.name)
                changed++
            }
            if (!next.acceptsImages && reference.acceptsImages && !next.extra.containsKey("input")) {
                next = next.copy(acceptsImages = true)
                changed++
            }
            if (!next.hasCost && !next.extra.containsKey("cost") && reference.hasCost) {
                next = next.copy(
                    costInput = reference.costInput,
                    costOutput = reference.costOutput,
                    costCacheRead = reference.costCacheRead,
                    costCacheWrite = reference.costCacheWrite,
                    costImageOutput = reference.costImageOutput,
                )
                changed++
            }
            val refLimits = reference.extra["inputLimits"] as? JsonObject
            if (next.acceptsImages && !next.extra.containsKey("inputLimits") && refLimits != null && refLimits.isNotEmpty()) {
                val mergedExtra = LinkedHashMap<String, JsonElement>(next.extra).apply {
                    put("inputLimits", refLimits)
                }
                next = next.copy(extra = JsonObject(mergedExtra))
                changed++
            }

            when (next.type) {
                ModelType.Chat -> {
                    if (next.contextWindow.isBlank() && reference.contextWindow.isNotBlank()) {
                        next = next.copy(contextWindow = reference.contextWindow)
                        changed++
                    }
                    if (next.maxTokens.isBlank() && reference.maxTokens.isNotBlank()) {
                        next = next.copy(maxTokens = reference.maxTokens)
                        changed++
                    }
                    if (!next.reasoning && reference.reasoning) {
                        next = next.copy(reasoning = true)
                        changed++
                    }
                    if (next.reasoning && next.thinkingLevelMap.isEmpty() && reference.thinkingLevelMap.isNotEmpty() && !next.extra.containsKey("thinkingLevelMap")) {
                        next = next.copy(thinkingLevelMap = reference.thinkingLevelMap)
                        changed++
                    }
                }

                ModelType.Image -> {
                    if (next.api.isBlank() && reference.api.isNotBlank()) {
                        next = next.copy(api = reference.api)
                        changed++
                    }
                    if (!next.outputsText && reference.outputsText && !next.extra.containsKey("output")) {
                        next = next.copy(outputsText = true)
                        changed++
                    }
                }

                ModelType.Classifier -> {
                    if (next.api.isBlank() && reference.api.isNotBlank()) {
                        next = next.copy(api = reference.api)
                        changed++
                    }
                    if (next.contextWindow.isBlank() && reference.contextWindow.isNotBlank()) {
                        next = next.copy(contextWindow = reference.contextWindow)
                        changed++
                    }
                    if (!next.extra.containsKey("compat")) {
                        var nextCompat = next.compat
                        if (nextCompat.imageInput.isBlank() && reference.compat.imageInput.isNotBlank()) {
                            nextCompat = nextCompat.copy(imageInput = reference.compat.imageInput)
                            changed++
                        }
                        if (nextCompat.sendImageOptInHeader == null && reference.compat.sendImageOptInHeader != null) {
                            nextCompat = nextCompat.copy(sendImageOptInHeader = reference.compat.sendImageOptInHeader)
                            changed++
                        }
                        if (nextCompat != next.compat) {
                            next = next.copy(compat = nextCompat)
                        }
                    }
                }
            }
            return next to changed
        }

        fun canEnrich(current: ModelForm, reference: ModelForm): Boolean =
            enrichModel(current, reference).second > 0

        data class EnrichModelsResult(
            val models: List<ModelForm>,
            val enrichedModelCount: Int,
            val enrichedFieldCount: Int,
        )

        /** 批量为表单中已有模型补全缺失能力（按 `(type, id)` 精确匹配），保留原有顺序与全部用户手调项。 */
        fun enrichExistingModels(
            existing: List<ModelForm>,
            references: List<ModelForm>,
        ): EnrichModelsResult {
            if (existing.isEmpty() || references.isEmpty()) {
                return EnrichModelsResult(existing, 0, 0)
            }
            val byKey = LinkedHashMap<Pair<ModelType, String>, ModelForm>()
            for (r in references) {
                val id = r.id.trim()
                val key = r.type to id
                if (id.isNotEmpty() && key !in byKey) byKey[key] = r
            }
            var modelCount = 0
            var fieldCount = 0
            val out = existing.map { m ->
                val ref = byKey[m.type to m.id.trim()] ?: return@map m
                val (updated, delta) = enrichModel(m, ref)
                if (delta > 0) {
                    modelCount++
                    fieldCount += delta
                }
                updated
            }
            return EnrichModelsResult(out, modelCount, fieldCount)
        }

        /**
         * 批量为整份 `models.json` 对象中所有供应商的 `models[]` 非破坏性补全缺失能力：
         * 严格按 `(type, id)` 匹配并隔离，绝不跨类型污染，也不覆盖用户显式写出的 `input` / `output` / `reasoning` 等配置。
         */
        fun enrichModelsConfigJson(
            root: JsonObject,
            referencesById: Map<String, ModelForm>,
        ): Pair<JsonObject, Int> = enrichModelsConfigJson(root, referencesById.values.toList())

        fun enrichModelsConfigJson(
            root: JsonObject,
            references: List<ModelForm>,
        ): Pair<JsonObject, Int> {
            val providers = root["providers"] as? JsonObject ?: return root to 0
            if (references.isEmpty()) return root to 0
            val byKey = LinkedHashMap<Pair<ModelType, String>, ModelForm>(references.size)
            for (r in references) {
                val id = r.id.trim()
                val key = r.type to id
                if (id.isNotEmpty() && key !in byKey) byKey[key] = r
            }
            var totalEnrichedModels = 0
            val nextProviders = LinkedHashMap<String, JsonElement>(providers.size)
            for ((pid, pEl) in providers) {
                val pObj = pEl as? JsonObject
                val rawModels = pObj?.get("models") as? JsonArray
                if (pObj == null || rawModels == null) {
                    nextProviders[pid] = pEl
                    continue
                }
                val rawByKey = LinkedHashMap<Pair<ModelType, String>, JsonObject>(rawModels.size)
                for (item in rawModels) {
                    val mObj = item as? JsonObject ?: continue
                    val id = str(mObj["id"]).trim()
                    val t = ModelType.fromWire(str(mObj["type"]))
                    val key = t to id
                    if (id.isNotEmpty() && key !in rawByKey) rawByKey[key] = mObj
                }
                val parsed = from(pid, pObj)
                var providerEnriched = 0
                val updatedModels = parsed.models.map { cur ->
                    val key = cur.type to cur.id.trim()
                    val ref = byKey[key] ?: return@map cur
                    val (enriched, delta) = enrichModel(cur, ref)
                    if (delta == 0) return@map cur
                    val raw = rawByKey[key]
                    val keepInput = raw?.containsKey("input") == true
                    val keepOutput = raw?.containsKey("output") == true
                    val keepReasoning = raw?.containsKey("reasoning") == true
                    val finalModel = enriched.copy(
                        acceptsImages = if (keepInput) cur.acceptsImages else enriched.acceptsImages,
                        outputsText = if (keepOutput) cur.outputsText else enriched.outputsText,
                        reasoning = if (keepReasoning) cur.reasoning else enriched.reasoning,
                        thinkingLevelMap = if (keepReasoning && !cur.reasoning) cur.thinkingLevelMap else enriched.thinkingLevelMap,
                        extra = if (keepInput && !cur.acceptsImages && !cur.extra.containsKey("inputLimits")) {
                            JsonObject(enriched.extra - "inputLimits")
                        } else {
                            enriched.extra
                        },
                    )
                    if (finalModel != cur) {
                        providerEnriched++
                        finalModel
                    } else {
                        cur
                    }
                }
                if (providerEnriched == 0) {
                    nextProviders[pid] = pEl
                    continue
                }
                val updatedForm = parsed.copy(models = updatedModels)
                val serialized = updatedForm.toJson()
                if (serialized is Result.Ok) {
                    nextProviders[pid] = serialized.json
                    totalEnrichedModels += providerEnriched
                } else {
                    nextProviders[pid] = pEl
                }
            }
            if (totalEnrichedModels == 0) return root to 0
            val nextRoot = LinkedHashMap<String, JsonElement>(root).apply {
                put("providers", JsonObject(nextProviders))
            }
            return JsonObject(nextRoot) to totalEnrichedModels
        }

        /**
         * 将探测勾选的模型追加进已有模型列表：
         * - 已存在的模型（按 `(type, id)` 匹配）原样保留，绝不覆盖用户已手调的参数；
         * - 忽略空白 ID，并对本次勾选列表自身去重；
         * - 导入至少 1 个新模型时，自动清理此前误点「添加模型」留下的纯空白占位行。
         */
        fun mergeProbedModels(
            existing: List<ModelForm>,
            incoming: List<ModelForm>,
        ): List<ModelForm> {
            val seen = existing
                .mapNotNull { m -> m.id.trim().takeIf(String::isNotEmpty)?.let { m.type to it } }
                .toMutableSet()
            val added = ArrayList<ModelForm>(incoming.size)
            for (m in incoming) {
                val id = m.id.trim()
                if (id.isEmpty() || !seen.add(m.type to id)) continue
                added += m.copy(id = id)
            }
            if (added.isEmpty()) return existing
            val base = existing.filterNot { it.isBlankPlaceholder }
            return base + added
        }

        private fun str(e: JsonElement?): String = (e as? JsonPrimitive)?.content.orEmpty()
    }
}
