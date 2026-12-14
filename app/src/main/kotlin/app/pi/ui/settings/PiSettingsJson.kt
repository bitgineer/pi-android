package app.pi.ui.settings

import app.pi.i18n.tr
import app.pi.ui.theme.PiUiScale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON shape helpers.
 *
 * Everything here is lossless in one direction only where that is safe: scalars
 * and arrays of scalars round-trip byte-for-byte through their raw text, so a
 * glob entry carrying an exclude marker, or a theme name pair such as
 * `"light/dark"`, is written back exactly as it was read.
 *
 * pi's schema is not uniformly string-valued, and pretending otherwise would
 * corrupt the file:
 *
 *  - `terminal.hyperlinks` and `terminal.trueColor` are `boolean | "auto"`, so
 *    "force on" has to write a real JSON `true`, not the string `"true"`.
 *  - `terminal.images` is `"kitty" | "iterm2" | "auto" | false`.
 *  - `outputPad` is `0 | 1`, i.e. numbers.
 *  - `compaction.modelOverrides` maps a model to an object, and `packages` may
 *    hold objects next to strings.
 *
 * So a list entry's value part is parsed as JSON when it looks like JSON (starts
 * with a brace or bracket) and as a typed scalar otherwise. Nested values are
 * rendered back as compact JSON, which is exactly what pi reads.
 */

private val jsonParser = Json {
    isLenient = false
    allowTrailingComma = false
    allowSpecialFloatingPointValues = true
}

internal fun JsonElement?.primitiveText(): String? = when (this) {
    null, is JsonNull -> null
    is JsonPrimitive -> content
    else -> null
}

internal fun JsonElement?.boolValue(fallback: Boolean): Boolean =
    when (val text = primitiveText()) {
        null -> fallback
        else -> text.toBooleanStrictOrNull() ?: fallback
    }

internal fun JsonElement?.intValueOrNull(): Int? =
    primitiveText()?.let { text -> text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt() }

internal fun JsonElement?.intValue(fallback: Int): Int = intValueOrNull() ?: fallback

/** `true` / `false` for booleans, a number for numerics, otherwise the text. */
internal fun scalarOf(text: String): JsonElement {
    val trimmed = text.trim()
    return when {
        trimmed.equals("true", ignoreCase = true) -> JsonPrimitive(true)
        trimmed.equals("false", ignoreCase = true) -> JsonPrimitive(false)
        trimmed.toLongOrNull() != null -> JsonPrimitive(trimmed.toLong())
        trimmed.toDoubleOrNull() != null -> JsonPrimitive(trimmed.toDouble())
        else -> JsonPrimitive(text)
    }
}

/**
 * Parses the value half of an editor line.
 *
 * Text that opens with a brace or bracket is JSON and is kept as JSON, so an
 * object-valued entry such as a per-model compaction override or a filtered
 * `packages` entry survives editing instead of being flattened into a string.
 * Everything else goes through [scalarOf].
 */
internal fun valueElementOf(text: String): JsonElement {
    val trimmed = text.trim()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        val parsed = runCatching { jsonParser.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed != null) return parsed
    }
    return scalarOf(trimmed)
}

/** Compact JSON for nested values, raw text for scalars and null. */
internal fun elementText(element: JsonElement): String = when (element) {
    is JsonNull -> "null"
    is JsonPrimitive -> element.content
    else -> element.toString()
}

/**
 * Raw, user-editable lines for a list-valued setting.
 *
 * Array settings yield one line per element (glob markers intact, object
 * elements kept as compact JSON). Object settings yield `key = value` lines in
 * their declared order.
 */
internal fun PiSetting.editableEntries(element: JsonElement?): List<String> = when (container) {
    PiValueContainer.Array -> (element as? JsonArray)?.map { elementText(it) } ?: emptyList()
    PiValueContainer.Object ->
        (element as? JsonObject)?.entries?.map { (name, value) -> "$name = ${elementText(value)}" }
            ?: emptyList()
}

/**
 * Rebuilds the value from edited lines. Blank lines are dropped; everything else
 * is preserved exactly, including exclusion markers and JSON sub-objects.
 */
internal fun PiSetting.elementFromEntries(entries: List<String>): JsonElement = when (container) {
    PiValueContainer.Array ->
        JsonArray(entries.map { it.trim() }.filter { it.isNotEmpty() }.map { valueElementOf(it) })

    PiValueContainer.Object ->
        JsonObject(
            entries.mapNotNull { line ->
                val text = line.trim()
                if (text.isEmpty()) return@mapNotNull null
                val separator = text.indexOf('=')
                if (separator <= 0) return@mapNotNull null
                val name = text.substring(0, separator).trim()
                val value = text.substring(separator + 1).trim()
                if (name.isEmpty()) null else name to valueElementOf(value)
            }.toMap(),
        )
}

/** Short human-readable rendering of a value, used by rows, summaries and search. */
internal fun PiSetting.display(element: JsonElement?): String {
    val present = element != null && element !is JsonNull
    return when (kind) {
        PiRowKind.Switch -> if (element.boolValue(defaultValue?.boolValue(false) ?: false)) tr("开", "On") else tr("关", "Off")

        PiRowKind.Value -> {
            if (!present) {
                tr("未设置", "Not set")
            } else {
                val raw = element.primitiveText() ?: element.toString()
                val option = options.firstOrNull { it.wire == raw }
                option?.label ?: raw.ifEmpty { tr("未设置", "Not set") }
            }
        }

        PiRowKind.Number -> {
            if (key == PiUiScale.SETTING_KEY) {
                return formatSettingNumber(key, PiUiScale.scalePercent, unit)
            }
            if (isTimeoutSettingKey(key)) {
                val raw = element.primitiveText()?.trim()
                if (raw != null && raw.equals("disabled", ignoreCase = true)) {
                    return if (key == KEY_WEBSOCKET_CONNECT_TIMEOUT_MS) {
                        tr("不限时", "Disabled")
                    } else {
                        tr("不超时", "Disabled")
                    }
                }
            }
            val number = element.intValueOrNull()
            if (number == null) {
                tr("未设置", "Not set")
            } else {
                formatSettingNumber(key, number, unit)
            }
        }

        PiRowKind.Text -> {
            val text = element.primitiveText()
            when {
                text.isNullOrEmpty() -> tr("未设置", "Not set")
                // 多行文本（系统提示词那两行）不能把整段塞进行尾：几万字的粘贴会把
                // 标题挤成 0 宽（用户报的「粘贴完返回，设置名都没了」）。行上只报字数。
                multiline -> tr("已填写 · ${text.length} 字", "Set · ${text.length} chars")
                else -> text
            }
        }

        PiRowKind.List -> {
            val count = when (container) {
                PiValueContainer.Array -> (element as? JsonArray)?.size ?: 0
                PiValueContainer.Object -> (element as? JsonObject)?.size ?: 0
            }
            if (count == 0) {
                emptyListLabel.ifEmpty { tr("空", "Empty") }
            } else {
                tr("$count 项", if (count == 1) "1 item" else "$count items")
            }
        }

        PiRowKind.Action -> ""
    }
}

/** The value a store holds for a setting, falling back to the registry default. */
internal fun PiSetting.current(store: PiSettingsStore): JsonElement? = store.read(key) ?: defaultValue

/** The value a store holds for a setting, or [fallback] when unset. */
internal fun PiSetting.boolIn(store: PiSettingsStore, fallback: Boolean = false): Boolean {
    val explicit = store.read(key)
    if (explicit != null) return explicit.boolValue(fallback)
    return defaultValue?.boolValue(fallback) ?: fallback
}

internal fun PiSetting.intIn(store: PiSettingsStore, fallback: Int): Int {
    val explicit = store.read(key)
    if (explicit != null) return explicit.intValue(fallback)
    return defaultValue?.intValue(fallback) ?: fallback
}

internal fun PiSetting.textIn(store: PiSettingsStore, fallback: String = ""): String =
    store.read(key)?.primitiveText() ?: defaultValue?.primitiveText() ?: fallback

internal fun PiSetting.isExplicit(store: PiSettingsStore): Boolean = store.read(key) != null

/**
 * Reads a Pi timeout setting (`httpIdleTimeoutMs` / `websocketConnectTimeoutMs`) normalized to ms,
 * where `"disabled"` maps to `0` (matching Pi 1.6.0 `parseTimeoutSetting`).
 */
internal fun PiSetting.timeoutMsIn(store: PiSettingsStore, fallback: Int): Int {
    val raw = store.read(key) ?: defaultValue ?: return fallback
    val text = raw.primitiveText()?.trim()
    if (text != null && text.equals("disabled", ignoreCase = true)) return 0
    return raw.intValueOrNull() ?: fallback
}

internal fun formatSettingNumber(key: String, value: Int, unit: String?): String = when (unit) {
    "ms" -> when {
        value == 0 && key == KEY_HTTP_IDLE_TIMEOUT_MS -> tr("不超时", "Disabled")
        value == 0 && key == KEY_WEBSOCKET_CONNECT_TIMEOUT_MS -> tr("不限时", "Disabled")
        value == 0 && key == "retry.provider.maxRetryDelayMs" -> tr("不限制", "Unlimited")
        else -> formatDurationMs(value)
    }

    "token" -> formatTokenCount(value)

    else -> value.toString() + (unit?.let { if (it == "×") it else " $it" } ?: "")
}

internal fun formatDurationMs(ms: Int): String = when {
    ms <= 0 -> "0 ms"
    ms >= 60_000 && ms % 60_000 == 0 -> {
        val mins = ms / 60_000
        tr("$mins 分钟", "$mins min")
    }
    ms >= 1_000 && ms % 1_000 == 0 -> {
        val secs = ms / 1_000
        tr("$secs 秒", "${secs}s")
    }
    ms >= 1_000 && ms % 100 == 0 -> {
        val secs = String.format(java.util.Locale.US, "%.1f", ms / 1000.0)
        tr("$secs 秒", "${secs}s")
    }
    else -> "$ms ms"
}

internal fun formatTokenCount(tokens: Int): String = when {
    tokens <= 0 -> "0"
    tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
    tokens >= 1024 && tokens % 1024 == 0 -> "${tokens / 1024}K"
    tokens >= 1000 && tokens % 1000 == 0 -> "${tokens / 1000}K"
    tokens >= 1000 && tokens % 500 == 0 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
    else -> String.format(java.util.Locale.US, "%,d", tokens)
}


/**
 * 对象型列表编辑器（`compaction.modelOverrides` / `thinkingBudgets` / `modelThinkingLevels`）
 * 里**一行**的判定，消息指到具体是哪一行。
 */
internal fun PiSetting.verdictForLine(name: String, value: JsonElement): PiValueVerdict =
    piObjectLineVerdict(key, name, value)

/**
 * 这个列表行当前的行文本能不能保存；返回要显示的问题句，能保存则返回 null。
 *
 * 两个来源的问题，都是"保存下去就坏"：
 *
 *  1. **pi 会 `throw` 的值** —— 交给 `PiSettingsValidation`（纯函数、有 bare-JVM harness）。
 *     例：`compaction.modelOverrides` 的 `x = abc` → pi 在每回合的压缩判定里抛
 *     （`core/settings-manager.ts:854-880` → `core/agent-session.ts:540`）。
 *  2. **我们自己会静默丢掉的行** —— 没有 `=` 的行、`=` 前为空的行。`elementFromEntries`
 *     现在把它们 `mapNotNull` 掉，用户敲的字就这么没了。这不是 pi 的规则，是我们自己的
 *     解析器的数据丢失，所以同样拒绝保存。
 *
 * `Suspicious` **不拦**：pi 接受它（数组/对象里多一个它不读的键、`thinkingBudgets` 里一个
 * 它只透传给厂商的值），把它做成硬错误就是发明一条 pi 没有的规范。
 */
internal fun PiSetting.validateEntries(entries: List<String>): String? {
    if (container != PiValueContainer.Object) return null
    entries.forEachIndexed { index, line ->
        val text = line.trim()
        if (text.isEmpty()) return@forEachIndexed
        val separator = text.indexOf('=')
        if (separator <= 0) {
            return tr(
                "第 ${index + 1} 行没有 `=`，保存下去它会被丢掉。写成 `名字 = 值`。",
                "Line ${index + 1} is missing `=` and would be dropped on save. Use `name = value`.",
            )
        }
        val name = text.substring(0, separator).trim()
        if (name.isEmpty()) {
            return tr(
                "第 ${index + 1} 行 `=` 前面没有名字，保存下去它会被丢掉。",
                "Line ${index + 1} has no name before `=` and would be dropped on save.",
            )
        }
        val value = valueElementOf(text.substring(separator + 1).trim())
        when (val verdict = verdictForLine(name, value)) {
            is PiValueVerdict.Rejected -> return verdict.message
            else -> Unit
        }
    }
    return null
}
