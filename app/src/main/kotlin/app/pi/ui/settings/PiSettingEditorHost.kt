package app.pi.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.PiUiScale
import kotlinx.serialization.json.JsonPrimitive

/**
 * Picks the level-2 editor for a row (spec §6.1).
 *
 * Switch rows are edited in place and action rows are confirmed by the caller, so
 * only the four value-bearing kinds reach this point. Every write goes through
 * [PiSettingsStore.write] with the value the user actually chose — the store, not
 * this layer, is responsible for landing it in `settings.json`.
 *
 * [knownThemes] is passed in rather than derived here: the names pi can actually
 * load come from the file system (the agent dir's `themes` directory and the
 * project's `.pi/themes`), not from the `themes` setting alone, so the caller —
 * which owns the resolved theme — is the one authority for the list.
 */
@Composable
fun PiSettingEditorSheet(
    setting: PiSetting,
    store: PiSettingsStore,
    onDismiss: () -> Unit,
    knownThemes: List<PiThemeEntry> = emptyList(),
    themeNotes: List<String> = emptyList(),
    themeError: String? = null,
    /**
     * Values that do not live in the store, by key: the read-only 运行时 rows, which the
     * host reads from the runtime tree and the foreground service (see `RuntimeFacts`).
     *
     * The row already renders these instead of the store value, so an editor that read the
     * store would show a **different** value from the row the user tapped — the empty sheet
     * over a row reading the engine version of the day (`0.85.1`) that
     * `docs/settings-audit-impl.md` §B4 records. Text rows
     * therefore start from the override, exactly like the row does.
     */
    valueOverrides: Map<String, String> = emptyMap(),
    /**
     * 「选项来自清单」的选择器需要的四件东西，只有「模型与供应商」一屏的默认模型 / 默认厂商
     * 两行会用（默认全关，其余枚举选择器一个像素都不变）。
     *
     * 选项列表与 `presets` **不**在这里再开一个入口：调用方用
     * `setting.copy(options = …)` / `setting.copy(presets = …)` 传进来，于是"这一行为什么
     * 列这些项"只有一处（清单），编辑器不必知道清单的存在。理由：`defaultModel` 注册在
     * `PiSettingsRegistry.kt:403-414` 时 `options` 是空的，选择器里只剩一个「自定义值」输入框，
     * 用户只能手打 —— 而手打一个不存在的模型，pi 不报错、静默退回占位模型
     * （`docs/engine-exit-review.md:55`）。
     */
    pickerSearchHint: String? = null,
    /** 选择器正文里的一行警告（写前提示，例如厂商与模型对不上）；null = 不显示。 */
    pickerWarning: String? = null,
    /** 手输值的写前校验：返回要显示的那句话（此时不落盘）；null = 这个值可以直接用。 */
    pickerCustomCheck: ((String) -> String?)? = null,
    /** 底部「清除 / 跟随默认」动作的文案；null = 没有这个动作。 */
    pickerClearLabel: String? = null,
    /** 选项标签是「分组 / 名字」时按分组排版（默认模型）。 */
    pickerGrouped: Boolean = false,
    /** 来自 SDK `model.list` 的可用模型列表，供 `compaction.modelOverrides` 等结构化选择器使用。 */
    availableModels: List<app.pi.protocol.PiResponses.ModelInfo> = emptyList(),
    onLoadAvailableModels: () -> Unit = {},
    onWritten: (PiSetting) -> Unit = {},
) {
    when (setting.kind) {
        PiRowKind.Switch, PiRowKind.Action -> Unit

        PiRowKind.Value -> {
            PiOptionPickerSheet(
                title = setting.title,
                description = setting.description,
                options = setting.options,
                currentWire = setting.textIn(store, ""),
                allowCustom = setting.allowCustom,
                onPick = { value ->
                    store.write(setting.key, setting.wireElement(value))
                    onWritten(setting)
                },
                onDismiss = onDismiss,
                searchHint = pickerSearchHint,
                warning = pickerWarning,
                customCheck = pickerCustomCheck,
                clearLabel = pickerClearLabel,
                grouped = pickerGrouped,
                onClear = if (pickerClearLabel != null) {
                    {
                        store.remove(setting.key)
                        onWritten(setting)
                    }
                } else {
                    null
                },
            )
        }

        PiRowKind.Number -> {
            val context = LocalContext.current
            if (setting.key == PiUiScale.SETTING_KEY) {
                PiNumberEditorSheet(
                    setting = setting,
                    initial = PiUiScale.scalePercent,
                    onSet = { value ->
                        PiUiScale.setScalePercent(context, value ?: PiUiScale.DEFAULT_PERCENT)
                        onWritten(setting)
                    },
                    onDismiss = onDismiss,
                )
            } else {
                val rawEl = store.read(setting.key)
                val initialNum = rawEl?.intValueOrNull() ?: (rawEl as? JsonPrimitive)
                    ?.takeIf { it.isString && it.content.equals("disabled", ignoreCase = true) }
                    ?.let { 0 }
                PiNumberEditorSheet(
                    setting = setting,
                    initial = initialNum,
                    onSet = { value ->
                        if (value == null) store.remove(setting.key) else store.write(setting.key, JsonPrimitive(value))
                        onWritten(setting)
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        PiRowKind.Text -> PiTextEditorSheet(
            setting = setting,
            initial = valueOverrides[setting.key] ?: setting.textIn(store, ""),
            onSet = { value ->
                if (value.isEmpty()) store.remove(setting.key) else store.write(setting.key, JsonPrimitive(value))
                onWritten(setting)
            },
            onDismiss = onDismiss,
        )

        PiRowKind.List -> {
            val initialEntries = setting.editableEntries(store.read(setting.key) ?: setting.defaultValue)
            val saveEntries: (List<String>) -> Unit = { entries ->
                if (entries.isEmpty()) {
                    store.remove(setting.key)
                } else {
                    store.write(setting.key, setting.elementFromEntries(entries))
                }
                onWritten(setting)
            }
            when (setting.key) {
                "thinkingBudgets" -> PiThinkingBudgetsSheet(
                    title = setting.title,
                    description = setting.description,
                    initialEntries = initialEntries,
                    onSet = saveEntries,
                    onDismiss = onDismiss,
                )
                "compaction.modelOverrides" -> PiCompactionOverridesSheet(
                    title = setting.title,
                    description = setting.description,
                    initialEntries = initialEntries,
                    availableModels = availableModels,
                    onLoadAvailableModels = onLoadAvailableModels,
                    onSet = saveEntries,
                    onDismiss = onDismiss,
                )
                else -> PiListEditorSheet(
                    setting = setting,
                    initialEntries = initialEntries,
                    validate = { entries -> setting.validateEntries(entries) },
                    onSet = saveEntries,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}
