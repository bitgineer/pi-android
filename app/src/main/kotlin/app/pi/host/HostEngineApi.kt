package app.pi.host

import app.pi.protocol.PiMessage
import app.pi.protocol.PiResponses
import app.pi.protocol.QueueMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 命令失败。[command] 是宿主命令名，[reason] 是给人看的原因，[code] 是协议错误码（可能为 null）。 */
class HostCommandException(
    val command: String?,
    val reason: String,
    val code: String? = null,
    val details: JsonElement? = null,
) : Exception("${command ?: "host"}: $reason")

/**
 * 聊天界面用的「引擎 API」：一条宿主命令一个具名 suspend 函数，返回**已有的**结果类型
 * （`PiResponses.*`），所以 ViewModel 只换类型、不重写调用点。
 *
 * 数据形状不是靠猜的：宿主命令的返回与 `PiResponses` 的读取器期望的 `data` 形状逐条对过，
 * 见 `HostApiCheck`（回放真宿主录下的应答，让 `PiResponses` 的读取器去读）。
 * 对不上的两处在这里适配，且都在注释里写明：
 *  - `model.cycle` 的 `result` 对应 `PiResponses.cycleModel`；
 *  - `thinking.cycle` 的 `level` 为 null 表示只有一个可选等级。
 *
 * 状态：`getState` 从宿主的 `state` 快照取，**不是**轮询 —— 宿主已经主动推（[HostCommands.stateStore]）。
 */
class HostEngineApi(private val commands: HostCommands) {

    // ---- 读 ----

    /** 现在的会话状态。其实是一次对账（`session.snapshot`），UI 平时应直接吃 `stateStore`。 */
    suspend fun getState(): PiResponses.SessionState =
        required("session.snapshot", PiResponses.sessionState(guarded("session.snapshot") { commands.snapshot() }))

    suspend fun getMessages(): List<PiMessage> = PiResponses.messages(read("session.messages"))

    suspend fun getEntries(since: String? = null): PiResponses.EntriesPage =
        required("session.entries", PiResponses.sessionEntries(read("session.entries", obj { since?.let { put("since", JsonPrimitive(it)) } })))

    suspend fun getEntriesRaw(since: String? = null): RawEntriesPage {
        val data = guarded("session.entries") {
            commands.client.callObject("session.entries", obj { since?.let { put("since", JsonPrimitive(it)) } })
        }
        val entries = (data["entries"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val leafId = (data["leafId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return RawEntriesPage(entries, leafId)
    }

    /**
     * 按官方 Pi SDK `sessionManager.getBranch()` 倒序游标分页读取**当前活跃分支**的历史记录：
     *  - `branchOnly = true`：天然过滤已废弃的 `/tree` 分支，只返回根到 `leafId` 路径；
     *  - `beforeId = null`：取最新一页（普通会话 1 次调用拿全量，超长/多图会话按安全预算切片）；
     *  - `beforeId != null`：无缝向更早翻页，绝不碰磁盘物理字节偏移，Ubuntu/Termux 双系统一致。
     */
    suspend fun getBranchPage(
        beforeId: String? = null,
        limit: Int = 120,
        maxChars: Int = 6_000_000,
    ): RawEntriesPage {
        val data = guarded("session.entries") {
            commands.client.callObject(
                "session.entries",
                obj {
                    put("branchOnly", JsonPrimitive(true))
                    beforeId?.let { put("beforeId", JsonPrimitive(it)) }
                    put("limit", JsonPrimitive(limit))
                    put("maxChars", JsonPrimitive(maxChars))
                },
            )
        }
        val entries = (data["entries"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val leafId = (data["leafId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val hasMore = (data["hasMore"] as? JsonPrimitive)?.content == "true"
        val nextBeforeId = (data["nextBeforeId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val totalCount = (data["totalCount"] as? JsonPrimitive)?.content?.toIntOrNull() ?: entries.size
        return RawEntriesPage(
            entries = entries,
            leafId = leafId,
            hasMore = hasMore,
            nextBeforeId = nextBeforeId,
            totalCount = totalCount,
        )
    }

    suspend fun getTree(): PiResponses.TreePage {
        val raw = read(
            "session.tree",
            obj { put("flat", JsonPrimitive(true)) },
            timeoutMs = HostCommands.LONG_TIMEOUT_MS,
        )
        val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            PiResponses.tree(raw)
        }
        return required("session.tree", parsed)
    }

    suspend fun getForkMessages(): List<PiResponses.ForkMessage> = PiResponses.forkMessages(read("session.forkMessages"))

    suspend fun getLastAssistantText(): String? = PiResponses.lastAssistantText(read("session.lastText"))

    suspend fun getSessionStats(): PiResponses.SessionStats =
        required("session.stats", PiResponses.sessionStats(read("session.stats")))

    suspend fun getAvailableModels(): List<PiResponses.ModelInfo> = PiResponses.availableModels(read("model.list"))

    /**
     * 目录里**全部**模型（含还没配置凭据的供应商，`getModels`），[provider] 非空只取那一家。
     * 与 [getAvailableModels] 同一个解析器；多出来的 `available` 字段它不读，可用性由
     * 供应商的 `configured` 决定（`hasConfiguredAuth` 同一来源）。
     */
    suspend fun getModelCatalog(provider: String? = null): List<PiResponses.ModelInfo> =
        PiResponses.availableModels(
            read("model.list", obj { put("all", JsonPrimitive(true)); if (provider != null) put("provider", JsonPrimitive(provider)) }),
        )

    /** 按官方模型类型查询模型目录（`"chat"` | `"image"` | `"classifier"`，调用 SDK `getAvailableOfType` / `getModelsOfType`）。 */
    suspend fun getModelsOfType(
        type: String,
        all: Boolean = false,
        provider: String? = null,
    ): List<PiResponses.ModelInfo> =
        PiResponses.availableModels(
            read(
                "model.list",
                obj {
                    put("type", JsonPrimitive(type))
                    if (all) put("all", JsonPrimitive(true))
                    if (provider != null) put("provider", JsonPrimitive(provider))
                },
            ),
        )

    suspend fun getAvailableThinkingLevels(): List<String> = PiResponses.thinkingLevels(read("thinking.levels"))

    suspend fun getCommands(): List<PiResponses.SlashCommand> = PiResponses.slashCommands(read("catalog.commands"))

    /** 扩展命令对当前已敲参数前缀给出的补全；扩展没给或出错时为空表。 */
    suspend fun getCommandCompletions(name: String, prefix: String): List<PiResponses.CommandCompletion> =
        PiResponses.commandCompletions(
            read("catalog.commandCompletions", obj { put("name", JsonPrimitive(name)); put("prefix", JsonPrimitive(prefix)) }),
        )

    /** 命令面板的全部原料：扩展/模板/技能命令，加 pi 自己的内建命令表 + 扩展快捷键表（一次请求）。 */
    suspend fun getCommandCatalog(): PiResponses.CommandCatalog = PiResponses.commandCatalog(read("catalog.commands"))

    /** 触屏触发扩展通过 `pi.registerShortcut` 注册的快捷键处理器。 */
    suspend fun triggerShortcut(shortcut: String) {
        guarded("catalog.triggerShortcut") { commands.triggerShortcut(shortcut) }
    }

    // ---- 模型 / 思考 / 队列 ----

    /**
     * [persist] 是 SDK 的 `ModelMutationOptions.persist`：默认只改本会话，true 才写进全局默认
     * （`defaultProvider` / `defaultModel`）。
     */
    suspend fun setModel(provider: String, modelId: String, persist: Boolean = false): PiResponses.ModelInfo {
        val r = write("model.set", obj {
            put("provider", JsonPrimitive(provider)); put("modelId", JsonPrimitive(modelId))
            if (persist) put("persist", JsonPrimitive(true))
        })
        // 宿主应答 {model, state}；读取器直接读 model 对象。
        return required("model.set", PiResponses.setModel(r.data["model"]))
    }

    /**
     * `/model <引用>`：官方 `findExactModelReferenceMatch`（宿主 `model.resolve`）。精确命中返回
     * (provider, id)，没有精确匹配返回 null —— 调用方据此开选择器并预填搜索词。
     */
    suspend fun resolveModel(query: String): Pair<String, String>? {
        val r = write("model.resolve", obj { put("query", JsonPrimitive(query)) })
        val model = r.data["model"] as? JsonObject ?: return null
        val provider = (model["provider"] as? JsonPrimitive)?.content ?: return null
        val id = (model["id"] as? JsonPrimitive)?.content ?: return null
        return provider to id
    }

    /** 只有一个可选模型时为 null。 */
    suspend fun cycleModel(): PiResponses.CycleModelResult? {
        val r = write("model.cycle")
        val result = r.data["result"]
        if (result == null || result is JsonNull) return null
        return required("model.cycle", PiResponses.cycleModel(result))
    }

    suspend fun setThinkingLevel(level: String, persist: Boolean = false) {
        write("thinking.set", obj {
            put("level", JsonPrimitive(level))
            if (persist) put("persist", JsonPrimitive(true))
        })
    }

    suspend fun cycleThinkingLevel(): PiResponses.CycleThinkingResult? {
        val level = write("thinking.cycle").data["level"]
        if (level == null || level is JsonNull) return null
        return required("thinking.cycle", PiResponses.cycleThinkingLevel(obj { put("level", level) }))
    }

    suspend fun setSteeringMode(mode: QueueMode) { write("queue.steeringMode", obj { put("mode", JsonPrimitive(mode.wire)) }) }
    suspend fun setFollowUpMode(mode: QueueMode) { write("queue.followUpMode", obj { put("mode", JsonPrimitive(mode.wire)) }) }

    suspend fun clearQueue(): PiResponses.ClearQueueResult =
        required("session.clearQueue", PiResponses.clearQueueResult(write("session.clearQueue").data))

    // ---- 压缩 / 重试 ----

    suspend fun compact(customInstructions: String? = null): PiResponses.CompactionResult =
        required(
            "session.compact",
            PiResponses.compactionResult(
                write("session.compact", obj { customInstructions?.let { put("customInstructions", JsonPrimitive(it)) } }, HostCommands.LONG_TIMEOUT_MS).data,
            ),
        )

    suspend fun setAutoCompaction(enabled: Boolean) { write("session.autoCompaction", obj { put("enabled", JsonPrimitive(enabled)) }) }
    suspend fun setAutoRetry(enabled: Boolean) { write("session.retry", obj { put("enabled", JsonPrimitive(enabled)) }) }
    suspend fun abortRetry() { write("session.retry", obj { put("abort", JsonPrimitive(true)) }) }

    // ---- bash / 中止 / 导出 ----

    suspend fun bash(command: String, excludeFromContext: Boolean? = null): PiResponses.BashResult =
        required(
            "session.bash",
            PiResponses.bashResult(
                write(
                    "session.bash",
                    obj {
                        put("command", JsonPrimitive(command))
                        excludeFromContext?.let { put("excludeFromContext", JsonPrimitive(it)) }
                    },
                    HostCommands.LONG_TIMEOUT_MS,
                ).data,
            ),
        )

    suspend fun abortBash() { write("session.abortBash") }

    /** 中止当前这一轮。 */
    suspend fun abort() { write("session.abort") }

    /** @return 导出文件的路径（宿主按 `outputPath` 或默认命名，并遵循当前激活主题）。 */
    suspend fun exportHtml(outputPath: String? = null, themeName: String? = null): String =
        PiResponses.exportResult(
            read(
                "session.export",
                obj {
                    outputPath?.let { put("outputPath", JsonPrimitive(it)) }
                    themeName?.takeIf { it.isNotBlank() }?.let { put("themeName", JsonPrimitive(it)) }
                },
                HostCommands.LONG_TIMEOUT_MS,
            ),
        )?.path ?: throw HostCommandException("session.export", app.pi.i18n.tr("宿主没有返回导出路径", "Host did not return an export path"))

    /** 直接调用官方 SDK `session.exportToJsonl(outputPath)` 导出 JSONL 会话文件。 */
    suspend fun exportJsonl(outputPath: String): String =
        PiResponses.exportResult(
            read(
                "session.export",
                obj {
                    put("outputPath", JsonPrimitive(outputPath))
                    put("format", JsonPrimitive("jsonl"))
                },
                HostCommands.LONG_TIMEOUT_MS,
            ),
        )?.path ?: throw HostCommandException("session.export", app.pi.i18n.tr("宿主没有返回导出路径", "Host did not return an export path"))

    // ---- 会话 ----

    /** [cwd]（guest 路径）非空 = 在那个项目里开新会话，宿主不重启（SDK 的 cwd 是会话的属性）。 */
    suspend fun newSession(parentSession: String? = null, cwd: String? = null): PiResponses.CancelledResult =
        required("session.new", PiResponses.cancelledResult(write("session.new", obj {
            parentSession?.let { put("parentSession", JsonPrimitive(it)) }
            cwd?.let { put("cwd", JsonPrimitive(it)) }
        }, HostCommands.LONG_TIMEOUT_MS).data))

    suspend fun switchSession(sessionPath: String, cwd: String? = null): PiResponses.CancelledResult =
        required("session.switch", PiResponses.cancelledResult(write("session.switch", obj {
            put("sessionPath", JsonPrimitive(sessionPath))
            cwd?.let { put("cwd", JsonPrimitive(it)) }
        }, HostCommands.LONG_TIMEOUT_MS).data))

    data class ForkFromResult(val cancelled: Boolean, val sessionFile: String?)

    /** 从任意会话文件创建分支并切换到新会话（SDK `SessionManager.forkFrom` + `switchSession`）。 */
    suspend fun forkFrom(sourcePath: String, cwd: String? = null): ForkFromResult {
        val data = write("session.forkFrom", obj {
            put("sourcePath", JsonPrimitive(sourcePath))
            cwd?.let { put("cwd", JsonPrimitive(it)) }
        }, HostCommands.LONG_TIMEOUT_MS).data
        return ForkFromResult(
            cancelled = (data["cancelled"] as? JsonPrimitive)?.content == "true",
            sessionFile = (data["sessionFile"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        )
    }

    /** 导入外部 `.jsonl` 会话文件并切换到它（SDK `runtime.importFromJsonl`）。 */
    suspend fun importSessionFile(path: String, cwd: String? = null): PiResponses.CancelledResult =
        required("session.import", PiResponses.cancelledResult(write("session.import", obj {
            put("path", JsonPrimitive(path))
            cwd?.let { put("cwd", JsonPrimitive(it)) }
        }, HostCommands.LONG_TIMEOUT_MS).data))

    suspend fun fork(entryId: String): PiResponses.ForkResult =
        required("session.fork", PiResponses.forkResult(write("session.fork", obj { put("entryId", JsonPrimitive(entryId)) }, HostCommands.LONG_TIMEOUT_MS).data))

    suspend fun cloneSession(): PiResponses.CancelledResult =
        required("session.clone", PiResponses.cancelledResult(write("session.clone", timeoutMs = HostCommands.LONG_TIMEOUT_MS).data))

    suspend fun setSessionName(name: String) { write("session.name", obj { put("name", JsonPrimitive(name)) }) }

    // ---- 内部 ----

    private suspend fun read(cmd: String, args: JsonObject = EMPTY, timeoutMs: Long? = null): JsonElement? =
        guarded(cmd) { commands.client.callObject(cmd, args, timeoutMs) }

    private suspend fun write(cmd: String, args: JsonObject = EMPTY, timeoutMs: Long? = null): HostReply =
        guarded(cmd) { commands.call(cmd, args, timeoutMs) }

    private fun <T : Any> required(cmd: String, value: T?): T =
        value ?: throw HostCommandException(cmd, app.pi.i18n.tr("宿主的应答里没有可读的数据", "Host reply contained no readable data"))

    private suspend fun <T> guarded(cmd: String, block: suspend () -> T): T = try {
        block()
    } catch (e: HostException) {
        throw HostCommandException(cmd, e.message ?: e.code, e.code, e.details)
    }

    companion object {
        private val EMPTY = JsonObject(emptyMap())

        /** 普通命令的时限。 */
        const val DEFAULT_TIMEOUT_MS = 120_000L

        /** 会跑 LLM 摘要、或可能卡在扩展对话框等用户回答的命令。 */
        const val SLOW_TIMEOUT_MS = 600_000L
    }
}

/** [HostEngineApi.getEntriesRaw] / [HostEngineApi.getBranchPage] 的答案：pi 原始条目与分页游标。 */
data class RawEntriesPage(
    val entries: List<JsonObject>,
    val leafId: String?,
    val hasMore: Boolean = false,
    val nextBeforeId: String? = null,
    val totalCount: Int = entries.size,
)

private inline fun obj(build: MutableMap<String, JsonElement>.() -> Unit): JsonObject =
    JsonObject(LinkedHashMap<String, JsonElement>().apply(build))

