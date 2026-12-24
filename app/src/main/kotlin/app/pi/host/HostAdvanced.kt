package app.pi.host

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 宿主上「AgentSession / 扩展 / models.json」这一批高级命令的**类型化**入口（`commands/agent.mjs`、
 * `catalog.mjs`、`modelconfig.mjs`）。界面只用这里的方法和数据类，不碰 JSON。
 *
 * 失败一律是 [app.pi.host.HostException]（宿主的 `code` + 原话）；这里不吞、不改写 ——
 * 尤其 [setProvider]：校验错误是 SDK 的原话（精确到字段），界面应当原样显示。
 */
class HostAdvanced(private val commands: HostCommands) {

    // ---- 作用域模型（循环切换只在这几个里转） ----
    data class ModelRef(val provider: String, val id: String, val name: String? = null, val thinkingLevel: String? = null)

    suspend fun scopedModels(): List<ModelRef> =
        rows(commands.call("models.scoped").data["models"]).map(::modelRef)

    /** 空列表 = 取消作用域。 */
    suspend fun setScopedModels(models: List<ModelRef>): Int {
        val arr = JsonArray(models.map {
            JsonObject(buildMap {
                put("provider", JsonPrimitive(it.provider)); put("id", JsonPrimitive(it.id))
                it.thinkingLevel?.let { l -> put("thinkingLevel", JsonPrimitive(l)) }
            })
        })
        return int(commands.call("models.setScoped", JsonObject(mapOf("models" to arr))).data["count"]) ?: 0
    }

    // ---- 缓存预热 ----
    data class CacheStatus(val mode: String, val state: String?, val reason: String?, val nextWarmAt: Long?)

    suspend fun cacheStatus(): CacheStatus = cacheOf(commands.call("cache.status").data)
    suspend fun setCacheMode(mode: String): CacheStatus = cacheOf(commands.call("cache.setMode", JsonObject(mapOf("mode" to JsonPrimitive(mode)))).data)

    // ---- 中止 / 查看 / 导出 / 报告 ----
    suspend fun abortCompaction(): Boolean = bool(commands.call("session.abortCompaction").data["wasCompacting"])
    suspend fun abortBranchSummary() { commands.call("session.abortBranchSummary") }
    suspend fun systemPrompt(): String = str(commands.call("session.systemPrompt").data["text"]).orEmpty()
    suspend fun exportJsonl(path: String? = null): String =
        str(commands.call("session.exportJsonl", JsonObject(path?.let { mapOf("path" to JsonPrimitive(it)) } ?: emptyMap())).data["path"].orEmptyElement()).orEmpty()
    suspend fun bugReport(hint: String? = null): String =
        str(commands.call("session.bugReport", JsonObject(hint?.let { mapOf("hint" to JsonPrimitive(it)) } ?: emptyMap()), LONG_MS).data["text"]).orEmpty()
    suspend fun cancelBugReport(): Boolean = bool(commands.call("session.bugReportCancel").data["wasRunning"])

    // ---- 待发队列内容 ----
    data class QueueMessages(val steering: List<String>, val followUp: List<String>)
    suspend fun queueMessages(): QueueMessages {
        val d = commands.call("queue.messages").data
        return QueueMessages(strings(d["steering"]), strings(d["followUp"]))
    }

    // ---- 工具 ----
    data class ToolDetail(
        val name: String,
        val description: String,
        val active: Boolean,
        val callable: Boolean,
        val exposure: String?,
        val source: String?,
        /** JSON Schema 原样（界面「工具详情」展示用）。 */
        val parameters: JsonElement?,
    )

    suspend fun tools(): List<ToolDetail> {
        val d = commands.call("catalog.tools").data
        val active = strings(d["active"]).toSet()
        val callable = strings(d["callable"]).toSet()
        return rows(d["all"]).map { t ->
            val name = str(t["name"]).orEmpty()
            ToolDetail(
                name = name,
                description = str(t["description"]).orEmpty(),
                active = name in active,
                callable = name in callable,
                exposure = str(t["exposure"]),
                source = ((t["sourceInfo"] as? JsonObject)?.get("path") ?: (t["sourceInfo"] as? JsonObject)?.get("source"))?.let(::str),
                parameters = t["parameters"]?.takeIf { it !is JsonNull },
            )
        }
    }

    suspend fun setActiveTools(names: List<String>) {
        commands.call("catalog.setTools", JsonObject(mapOf("names" to JsonArray(names.map(::JsonPrimitive)))))
    }

    // ---- 扩展 flag ----
    data class ExtensionFlag(val name: String, val description: String?, val isBoolean: Boolean, val value: JsonElement?, val extensionPath: String)

    suspend fun flags(): List<ExtensionFlag> = rows(commands.call("catalog.flags").data["flags"]).map {
        ExtensionFlag(str(it["name"]).orEmpty(), str(it["description"]), str(it["type"]) == "boolean", it["value"]?.takeIf { v -> v !is JsonNull }, str(it["extensionPath"]).orEmpty())
    }

    suspend fun setFlag(name: String, value: Boolean) { commands.call("catalog.setFlag", JsonObject(mapOf("name" to JsonPrimitive(name), "value" to JsonPrimitive(value)))) }
    suspend fun setFlag(name: String, value: String) { commands.call("catalog.setFlag", JsonObject(mapOf("name" to JsonPrimitive(name), "value" to JsonPrimitive(value)))) }

    // ---- 自定义供应商（models.json） ----
    data class ModelsConfig(val path: String, val exists: Boolean, val providers: Map<String, JsonObject>, val error: String?)

    suspend fun modelsConfig(): ModelsConfig {
        val d = commands.call("models.config.get").data
        val providers = ((d["config"] as? JsonObject)?.get("providers") as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap().orEmpty()
        return ModelsConfig(str(d["path"]).orEmpty(), bool(d["exists"]), providers, str(d["error"]))
    }

    /** 保存完整 `models.json`（用于批量导入自定义供应商或修复损坏的 `models.json`），由宿主调官方 schema 校验落盘。 */
    suspend fun setModelsConfig(config: JsonObject) {
        commands.call("models.config.set", JsonObject(mapOf("config" to config)))
    }

    /** 保存一个自定义供应商。校验失败 → [HostException]，`message` 是 SDK 的原话；磁盘上仍是上一份配置。 */
    suspend fun setProvider(id: String, provider: JsonObject) {
        commands.call("models.config.setProvider", JsonObject(mapOf("id" to JsonPrimitive(id), "provider" to provider)))
    }

    suspend fun removeProvider(id: String) { commands.call("models.config.removeProvider", JsonObject(mapOf("id" to JsonPrimitive(id)))) }

    data class ProbedModelCost(
        val input: Double,
        val output: Double,
        val cacheRead: Double = 0.0,
        val cacheWrite: Double = 0.0,
        val imageOutput: Double? = null,
    )

    data class ProbedModel(
        val id: String,
        val type: String = "chat",
        val name: String? = null,
        val api: String? = null,
        val contextWindow: Int? = null,
        val maxTokens: Int? = null,
        val reasoning: Boolean? = null,
        val acceptsImages: Boolean? = null,
        val output: List<String>? = null,
        val thinkingLevelMap: Map<String, String?>? = null,
        val thinkingLevels: List<String>? = null,
        val thinkingDegraded: List<String>? = null,
        val thinkingUnmapped: List<String>? = null,
        val cost: ProbedModelCost? = null,
        val inputLimits: JsonObject? = null,
        val compat: JsonObject? = null,
        val metadataSource: String? = null,
        val matchedCatalogId: String? = null,
    )

    data class ProbeModelsResult(
        val endpoint: String,
        val models: List<ProbedModel>,
    )

    private fun parseProbedModel(row: JsonObject): ProbedModel? {
        val id = str(row["id"])?.trim().orEmpty()
        if (id.isEmpty()) return null
        val rawThinkingMap = row["thinkingLevelMap"] as? JsonObject
        val thinkingLevelMap = rawThinkingMap?.let { obj ->
            LinkedHashMap<String, String?>().apply {
                for ((k, v) in obj) {
                    when (v) {
                        is JsonNull -> put(k, null)
                        is JsonPrimitive -> if (v.isString && v.content.isNotBlank()) put(k, v.content.trim())
                        else -> Unit
                    }
                }
            }.takeIf { it.isNotEmpty() }
        }
        val costObj = row["cost"] as? JsonObject
        val cost = costObj?.let { c ->
            val input = dbl(c["input"])
            val output = dbl(c["output"])
            if (input != null && output != null) {
                ProbedModelCost(
                    input = input,
                    output = output,
                    cacheRead = dbl(c["cacheRead"]) ?: 0.0,
                    cacheWrite = dbl(c["cacheWrite"]) ?: 0.0,
                    imageOutput = dbl(c["imageOutput"]),
                )
            } else {
                null
            }
        }
        val inputLimits = (row["inputLimits"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val compat = (row["compat"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        return ProbedModel(
            id = id,
            type = str(row["type"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "chat",
            name = str(row["name"])?.trim()?.takeIf { it.isNotEmpty() },
            api = str(row["api"])?.trim()?.takeIf { it.isNotEmpty() },
            contextWindow = int(row["contextWindow"]),
            maxTokens = int(row["maxTokens"]),
            reasoning = (row["reasoning"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull(),
            acceptsImages = (row["acceptsImages"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull(),
            output = strings(row["output"]).takeIf { it.isNotEmpty() },
            thinkingLevelMap = thinkingLevelMap,
            thinkingLevels = strings(row["thinkingLevels"]).takeIf { it.isNotEmpty() },
            thinkingDegraded = strings(row["thinkingDegraded"]).takeIf { it.isNotEmpty() },
            thinkingUnmapped = strings(row["thinkingUnmapped"]).takeIf { it.isNotEmpty() },
            cost = cost,
            inputLimits = inputLimits,
            compat = compat,
            metadataSource = str(row["metadataSource"])?.trim()?.takeIf { it.isNotEmpty() },
            matchedCatalogId = str(row["matchedCatalogId"])?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /** 按模型 ID 批量反查 Pi 内置目录中的已知能力（视觉、推理、上下文、价格、inputLimits），不写盘。 */
    suspend fun matchCatalogModels(
        ids: List<String>,
        providerId: String? = null,
        api: String? = null,
        type: String = "chat",
    ): List<ProbedModel> {
        val cleanIds = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty()) return emptyList()
        val cleanType = type.trim().lowercase().takeIf { it == "image" || it == "classifier" } ?: "chat"
        val args = JsonObject(
            buildMap {
                put("ids", JsonArray(cleanIds.map(::JsonPrimitive)))
                providerId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("providerId", JsonPrimitive(it)) }
                api?.trim()?.takeIf { it.isNotEmpty() }?.let { put("api", JsonPrimitive(it)) }
                if (cleanType != "chat") put("type", JsonPrimitive(cleanType))
            },
        )
        val d = commands.call("models.config.matchCatalog", args).data
        return rows(d["matches"]).mapNotNull(::parseProbedModel)
    }

    /** 从上游供应商端点拉取可用模型列表（仅用于表单填表辅助，不写盘）。 */
    suspend fun probeProviderModels(
        baseUrl: String,
        api: String? = null,
        apiKey: String? = null,
        authHeader: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        providerId: String? = null,
    ): ProbeModelsResult {
        val args = JsonObject(
            buildMap {
                put("baseUrl", JsonPrimitive(baseUrl))
                api?.trim()?.takeIf { it.isNotEmpty() }?.let { put("api", JsonPrimitive(it)) }
                apiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { put("apiKey", JsonPrimitive(it)) }
                if (authHeader) put("authHeader", JsonPrimitive(true))
                if (headers.isNotEmpty()) {
                    put("headers", JsonObject(headers.mapValues { (_, v) -> JsonPrimitive(v) }))
                }
                providerId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("providerId", JsonPrimitive(it)) }
            },
        )
        val d = commands.call("models.config.probe", args, PROBE_MS).data
        val models = rows(d["models"]).mapNotNull(::parseProbedModel)
        return ProbeModelsResult(endpoint = str(d["endpoint"]).orEmpty(), models = models)
    }

    // ---- 命令与快捷键冲突诊断（catalog.diagnostics） ----
    data class CatalogDiagnostic(val kind: String, val message: String, val path: String?)

    suspend fun catalogDiagnostics(): List<CatalogDiagnostic> {
        val d = commands.call("catalog.diagnostics").data
        val out = ArrayList<CatalogDiagnostic>()
        fun collect(key: String, kind: String) {
            rows(d[key]).forEach { row ->
                val msg = str(row["message"]) ?: str(row["warning"]) ?: str(row["error"]) ?: return@forEach
                out += CatalogDiagnostic(kind = kind, message = msg, path = str(row["path"]) ?: str(row["extensionPath"]))
            }
        }
        collect("commands", "command")
        collect("shortcuts", "shortcut")
        collect("extensions", "extension")
        return out
    }

    // ---- 内部 ----
    private fun cacheOf(d: JsonObject): CacheStatus {
        val st = d["status"] as? JsonObject
        return CacheStatus(str(d["mode"]).orEmpty(), str(st?.get("state")), str(st?.get("reason")), (st?.get("nextWarmAt") as? JsonPrimitive)?.content?.toLongOrNull())
    }

    private fun modelRef(o: JsonObject) = ModelRef(str(o["provider"]).orEmpty(), str(o["id"]).orEmpty(), str(o["name"]), str(o["thinkingLevel"]))
    private fun rows(e: JsonElement?): List<JsonObject> = (e as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    private fun strings(e: JsonElement?): List<String> = (e as? JsonArray)?.mapNotNull { str(it) }.orEmpty()
    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun bool(e: JsonElement?): Boolean = (e as? JsonPrimitive)?.content == "true"
    private fun int(e: JsonElement?): Int? = (e as? JsonPrimitive)?.content?.toIntOrNull()
    private fun dbl(e: JsonElement?): Double? = (e as? JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }
    private fun JsonElement?.orEmptyElement(): JsonElement = this ?: JsonNull

    private companion object {
        const val LONG_MS = 180_000L
        const val PROBE_MS = 25_000L
    }
}
