package app.pi.ui.models

import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.host.HostAdvanced
import app.pi.i18n.tr
import app.pi.models.ProviderForm
import app.pi.ui.chat.thinkingLabelOf
import app.pi.ui.components.LocalPiSheetDismiss
import app.pi.ui.components.PiChip
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiPrimaryButton
import app.pi.ui.components.PiSearchField
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiSheetChromeMetrics
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.settings.McpSegmentedTrack
import app.pi.ui.settings.PiSettingsDialog
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.PiSettingsToggleRow
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.launch

/** 内置供应商参考信息与外层凭据状态（从已加载的 SDK 状态透传，避免表单误导）。 */
internal data class BuiltinProviderHint(
    val defaultBaseUrl: String?,
    val defaultApi: String?,
    val externalAuthConfigured: Boolean,
    val externalAuthSource: String?,
)

private sealed interface ModelEditTarget {
    data object New : ModelEditTarget
    data class Existing(val index: Int) : ModelEditTarget
}

private enum class ProbeFilter { All, OnlyNew, Enrichable, Vision, Reasoning }

private val CONTEXT_PRESETS = listOf(
    "32K" to "32768",
    "64K" to "65536",
    "128K" to "128000",
    "200K" to "200000",
    "1M" to "1000000",
)

private val OUTPUT_PRESETS = listOf(
    "4K" to "4096",
    "8K" to "8192",
    "16K" to "16384",
    "32K" to "32768",
    "64K" to "65536",
)

internal fun probedToModelForm(m: HostAdvanced.ProbedModel): ProviderForm.ModelForm =
    ProviderForm.fromProbedModel(
        id = m.id,
        name = m.name,
        contextWindow = m.contextWindow,
        maxTokens = m.maxTokens,
        reasoning = m.reasoning,
        acceptsImages = m.acceptsImages,
        thinkingLevelMap = m.thinkingLevelMap,
        costInput = m.cost?.input,
        costOutput = m.cost?.output,
        costCacheRead = m.cost?.cacheRead,
        costCacheWrite = m.cost?.cacheWrite,
        costImageOutput = m.cost?.imageOutput,
        inputLimits = m.inputLimits,
    )

/**
 * 自定义供应商（`models.json`）表单：新增、编辑，以及覆盖内置供应商。
 * 字段严格对齐 Pi SDK `ProviderConfigSchema` / `ModelDefinitionSchema`：
 * `name` `baseUrl` `api` `apiKey` `authHeader` `headers` `compat` `models[]`（含视觉/多模态、推理档位、价格、单模型覆盖与 `inputLimits`），
 * 其余高级字段（`modelOverrides`、`oauth`、`samplingParams` 等）无损往返保留。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderFormSheet(
    initial: ProviderForm,
    isNew: Boolean,
    customIds: Set<String>,
    knownIds: Set<String>,
    providerHints: Map<String, BuiltinProviderHint> = emptyMap(),
    host: () -> ModelsHost?,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var f by remember(initial) { mutableStateOf(initial) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var editingModel by remember(initial) { mutableStateOf<ModelEditTarget?>(null) }
    var modelSearch by remember(initial) { mutableStateOf("") }
    var providerCompatOpen by remember(initial) { mutableStateOf(initial.compat.hasUiFields) }
    var probing by remember(initial) { mutableStateOf(false) }
    var enriching by remember(initial) { mutableStateOf(false) }
    var probeError by remember(initial) { mutableStateOf<String?>(null) }
    var probeNotice by remember(initial) { mutableStateOf<String?>(null) }
    var probeResult by remember(initial) { mutableStateOf<HostAdvanced.ProbeModelsResult?>(null) }

    val idCheck = if (isNew) checkNewProviderId(f.id, customIds, knownIds) else IdCheck.Ok
    val overriding = if (isNew) idCheck == IdCheck.OverridesBuiltin else initial.id in knownIds
    val activeId = (if (isNew) f.id else initial.id).trim()
    val activeHint = providerHints[activeId]
    val palette = PiTheme.palette

    val headersInvalid = remember(f.headersText) {
        f.headersText.isNotBlank() && ProviderForm.parseHeaders(f.headersText) == null
    }

    fun readClipboard(): String {
        val cm = context.getSystemService(ClipboardManager::class.java)
        return cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
    }

    PiSheet(onDismiss = onDismiss, fullHeight = true) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 顶部标题栏 ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(start = PiSpacing.small),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        when {
                            isNew && overriding -> tr("覆盖内置供应商", "Override Built-in Provider")
                            isNew -> tr("添加自定义供应商", "Add Custom Provider")
                            overriding -> tr("编辑内置覆盖：${initial.id}", "Edit Override: ${initial.id}")
                            else -> tr("编辑自定义供应商：${initial.id}", "Edit Provider: ${initial.id}")
                        },
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        tr("保存后热更新当前会话，无需重启或重选模型", "Hot-reloads the active session on save — no restart needed"),
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val sheetDismiss = LocalPiSheetDismiss.current
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = CircleShape,
                            containerColor = PiSheetChromeMetrics.sheetControlBg,
                            onClickLabel = tr("关闭", "Close"),
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { (sheetDismiss ?: onDismiss)() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭", "Close"),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (f.modelOverridesCount > 0) {
                FormBanner(
                    title = tr("保留内置模型覆盖", "Built-in modelOverrides Preserved"),
                    text = tr(
                        "该配置包含 ${f.modelOverridesCount} 条 modelOverrides，保存时完整保留；如需微调请使用「导入 / 编辑 models.json」。",
                        "Includes ${f.modelOverridesCount} modelOverrides entries preserved lossless on save. Edit them in \"Import / Edit models.json\" if needed.",
                    ),
                    tone = palette.accent,
                    icon = PiIcons.Info,
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }

            // ---- 1. 基本信息与端点 ----
            ModelsSectionLabel(tr("基本信息与端点", "Endpoint & Protocol"))
            ModelsCard {
                Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (isNew) {
                        LabeledField(
                            label = tr("供应商 ID", "Provider ID"),
                            value = f.id,
                            placeholder = tr("例如 my-proxy；与内置同名即覆盖它", "e.g. my-proxy; matches a built-in ID to override it"),
                            keyboardType = KeyboardType.Ascii,
                            clearable = true,
                            error = if (idCheck == IdCheck.AlreadyCustom) {
                                tr(
                                    "models.json 里已经有「${f.id.trim()}」了，请直接编辑它。",
                                    "models.json already defines \"${f.id.trim()}\". Please edit it directly.",
                                )
                            } else {
                                null
                            },
                        ) { f = f.copy(id = it) }
                    }
                    if (overriding) {
                        val defaultRef = buildList {
                            activeHint?.defaultBaseUrl?.let { add(tr("默认地址：$it", "Default URL: $it")) }
                            activeHint?.defaultApi?.let { add(tr("默认协议：$it", "Default API: $it")) }
                        }.joinToString(" · ").takeIf { it.isNotEmpty() }
                        FormBanner(
                            title = tr("覆盖内置供应商「$activeId」", "Overriding built-in \"$activeId\""),
                            text = tr(
                                "仅覆盖你填写的地址、请求头或兼容参数，内置模型及识图/推理能力照常保留；下方模型列表留空即可。",
                                "Overrides only the URL, headers, or compat you enter while preserving all built-in models and capabilities; leave the models list below empty.",
                            ),
                            monoDetail = defaultRef,
                            tone = palette.accent,
                            icon = PiIcons.Info,
                        )
                    }
                    LabeledField(
                        label = tr("显示名（可选）", "Display Name (optional)"),
                        value = f.name,
                        placeholder = tr("列表里展示的名称，留空则使用 ID", "Name shown in list; defaults to ID"),
                        monospace = false,
                        clearable = true,
                    ) { f = f.copy(name = it) }
                    LabeledField(
                        label = if (overriding) tr("Base URL（留空沿用内置默认）", "Base URL (blank = built-in default)") else "Base URL",
                        value = f.baseUrl,
                        placeholder = activeHint?.defaultBaseUrl ?: "https://api.example.com/v1",
                        keyboardType = KeyboardType.Uri,
                        clearable = true,
                        labelTrailing = {
                            FormActionChip(
                                label = tr("粘贴", "Paste"),
                                icon = PiIcons.Paste,
                                onClick = {
                                    val pasted = readClipboard()
                                    if (pasted.isNotEmpty()) f = f.copy(baseUrl = pasted)
                                },
                            )
                        },
                    ) { f = f.copy(baseUrl = it) }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (overriding) {
                                tr("自定义模型默认协议（api · 不影响内置模型）", "Default API for Custom Models (does not affect built-in)")
                            } else {
                                tr("接口协议（api）", "API Protocol")
                            },
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (c in COMMON_APIS) {
                                PiChip(
                                    text = c.label,
                                    selected = f.api == c.api,
                                    onClick = {
                                        f = f.copy(api = if (f.api == c.api) "" else c.api)
                                    },
                                )
                            }
                        }
                    }
                    LabeledField(
                        label = tr("协议标识（可自填或留空）", "Protocol Identifier (custom or blank)"),
                        value = f.api,
                        placeholder = activeHint?.defaultApi ?: "openai-completions",
                        keyboardType = KeyboardType.Ascii,
                        clearable = true,
                    ) { f = f.copy(api = it) }
                }
            }

            // ---- 2. 凭据与请求头 ----
            ModelsSectionLabel(tr("凭据与请求头", "Credentials & Headers"))
            ModelsCard {
                Column {
                    Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (activeHint?.externalAuthConfigured == true) {
                            FormBanner(
                                text = tr(
                                    "外层凭据已保存（优先级高于此处）· 下方 API Key 留空即可自动沿用。",
                                    "Credentials are already saved (takes priority over models.json) — leave API Key blank below.",
                                ),
                                tone = palette.success,
                                icon = PiIcons.CheckCircle,
                            )
                        }
                        LabeledField(
                            label = if (activeHint?.externalAuthConfigured == true) {
                                tr("API Key（可选 · 留空沿用外层凭据）", "API Key (optional · blank uses saved key)")
                            } else {
                                tr("API Key（可选）", "API Key (optional)")
                            },
                            value = f.apiKey,
                            placeholder = tr("直接粘贴密钥、环境变量名，或 !命令", "Paste key, env var name, or !command"),
                            secret = true,
                            labelTrailing = {
                                FormActionChip(
                                    label = tr("粘贴", "Paste"),
                                    icon = PiIcons.Paste,
                                    onClick = {
                                        val pasted = readClipboard()
                                        if (pasted.isNotEmpty()) f = f.copy(apiKey = pasted)
                                    },
                                )
                            },
                        ) { f = f.copy(apiKey = it) }
                        LabeledField(
                            label = tr("额外请求头（每行 名称: 值）", "Extra Headers (Name: Value per line)"),
                            value = f.headersText,
                            placeholder = "X-Org: my-org",
                            singleLine = false,
                            error = if (headersInvalid) {
                                tr("每行格式须为「名称: 值」（含英文冒号）", "Use one \"Name: Value\" per line")
                            } else {
                                null
                            },
                        ) { f = f.copy(headersText = it) }
                    }
                    ModelsDivider()
                    PiSettingsToggleRow(
                        title = tr("用 Authorization Bearer 头发密钥", "Send Key via Authorization Bearer"),
                        supporting = tr(
                            "对应 authHeader；开启需已配置 API Key（含外层凭据），无密钥本地服务请保持关闭",
                            "Maps to authHeader; requires a resolved API key (keep off for keyless local servers)",
                        ),
                        checked = f.authHeader,
                        onCheckedChange = { f = f.copy(authHeader = it) },
                    )
                }
            }

            // ---- 3. 兼容参数（compat，可折叠） ----
            ModelsCard(accent = providerCompatOpen) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Click,
                                onClick = { providerCompatOpen = !providerCompatOpen },
                            )
                            .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    tr("兼容参数（compat）", "Compatibility (compat)"),
                                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (f.compat.hasUiFields || f.compat.extra.isNotEmpty()) {
                                    TagPill(tr("已配置", "Configured"), tone = palette.accent)
                                }
                            }
                            Text(
                                tr("思考格式 · 最大输出字段 · developer 角色 · 推理力度（留空自动探测）", "Thinking format · max_tokens field · developer role · reasoning effort (auto-detected if blank)"),
                                style = PiTheme.text.meta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = if (providerCompatOpen) PiIcons.ExpandLess else PiIcons.ExpandMore,
                            contentDescription = null,
                            tint = if (providerCompatOpen) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    if (providerCompatOpen) {
                        ModelsDivider()
                        CompatEditorFields(
                            compat = f.compat,
                            onChange = { f = f.copy(compat = it) },
                            modifier = Modifier.padding(ModelsCardPadding),
                        )
                    }
                }
            }

            // ---- 4. 模型列表与能力补全 ----
            ModelsSectionLabel(
                if (overriding && f.models.isEmpty()) tr("模型（可选：沿用内置目录）", "Models (optional: inherits built-in)")
                else tr("模型（${f.models.size}）", "Models (${f.models.size})"),
                subtitle = if (f.models.isNotEmpty()) {
                    tr("轻点任意模型即可展开完整参数面板（支持视觉 / 推理 / 额度 / 价格）", "Tap any model to edit vision, reasoning, limits & pricing")
                } else {
                    null
                },
            )

            // 紧凑单排动作条：拉取模型 / 补全能力 / 添加模型（避免挤在段头右侧换行变形）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FormActionChip(
                    label = if (probing) tr("拉取中…", "Fetching…") else tr("拉取模型", "Fetch Models"),
                    icon = PiIcons.Refresh,
                    accent = true,
                    loading = probing,
                    enabled = !probing && !enriching && !saving,
                    onClick = {
                        probeError = null
                        probeNotice = null
                        val effectiveBaseUrl = f.baseUrl.trim().ifBlank { activeHint?.defaultBaseUrl.orEmpty().trim() }
                        if (effectiveBaseUrl.isEmpty()) {
                            probeError = tr("请先在上方填写 Base URL，再点「拉取模型」。", "Enter a Base URL above before fetching models.")
                            return@FormActionChip
                        }
                        val parsedHeaders = ProviderForm.parseHeaders(f.headersText)
                        if (parsedHeaders == null) {
                            probeError = tr("自定义请求头格式有误（需每行「名称: 值」），请修正后再拉取。", "Invalid custom headers (use one 'Name: Value' per line). Fix before fetching.")
                            return@FormActionChip
                        }
                        val h = host()
                        if (h == null) {
                            probeError = tr("引擎没在运行。", "Engine is not running.")
                            return@FormActionChip
                        }
                        val effectiveApi = f.api.trim().ifBlank { activeHint?.defaultApi.orEmpty().trim() }
                        probing = true
                        scope.launch {
                            runCatching {
                                h.advanced.probeProviderModels(
                                    baseUrl = effectiveBaseUrl,
                                    api = effectiveApi.ifBlank { null },
                                    apiKey = f.apiKey.trim().ifBlank { null },
                                    authHeader = f.authHeader,
                                    headers = parsedHeaders,
                                    providerId = activeId.ifBlank { null },
                                )
                            }.onSuccess { result ->
                                probing = false
                                if (result.models.isEmpty()) {
                                    probeNotice = tr(
                                        "接口未返回可用模型（${result.endpoint}），可点「添加模型」手动录入。",
                                        "Endpoint returned 0 models (${result.endpoint}). You can still add models manually.",
                                    )
                                } else {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    probeResult = result
                                }
                            }.onFailure { err ->
                                probing = false
                                probeError = err.message?.takeIf { it.isNotBlank() }
                                    ?: tr("拉取模型失败，可改用「添加模型」手动录入。", "Failed to fetch models. You can still add models manually.")
                            }
                        }
                    },
                )
                if (f.models.isNotEmpty()) {
                    FormActionChip(
                        label = if (enriching) tr("补全中…", "Enriching…") else tr("补全能力", "Auto-Fill Capabilities"),
                        icon = PiIcons.Magic,
                        loading = enriching,
                        enabled = !probing && !enriching && !saving,
                        onClick = {
                            probeError = null
                            probeNotice = null
                            val ids = f.models.mapNotNull { it.id.trim().takeIf(String::isNotEmpty) }
                            if (ids.isEmpty()) return@FormActionChip
                            val h = host()
                            if (h == null) {
                                probeError = tr("引擎没在运行。", "Engine is not running.")
                                return@FormActionChip
                            }
                            val effectiveApi = f.api.trim().ifBlank { activeHint?.defaultApi.orEmpty().trim() }
                            enriching = true
                            scope.launch {
                                runCatching {
                                    h.advanced.matchCatalogModels(
                                        ids = ids,
                                        providerId = activeId.ifBlank { null },
                                        api = effectiveApi.ifBlank { null },
                                    )
                                }.onSuccess { matches ->
                                    enriching = false
                                    val refs = matches.map(::probedToModelForm)
                                    val res = ProviderForm.enrichExistingModels(f.models, refs)
                                    if (res.enrichedModelCount > 0) {
                                        f = f.copy(models = res.models)
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        probeNotice = tr(
                                            "已为 ${res.enrichedModelCount} 个模型自动补全 ${res.enrichedFieldCount} 项能力（视觉 / 推理 / 上下文 / 价格），记得点「保存配置」生效。",
                                            "Auto-filled ${res.enrichedFieldCount} capability field(s) across ${res.enrichedModelCount} model(s). Tap Save to apply.",
                                        )
                                    } else {
                                        probeNotice = tr(
                                            "已有模型的能力参数已完整（或未在内置目录找到更多可补全字段），不会覆盖你手调的设置。",
                                            "All existing models are already complete (or no extra built-in fields matched). Custom settings untouched.",
                                        )
                                    }
                                }.onFailure { err ->
                                    enriching = false
                                    probeError = err.message ?: tr("能力匹配失败。", "Capability match failed.")
                                }
                            }
                        },
                    )
                }
                FormActionChip(
                    label = tr("添加模型", "Add Model"),
                    icon = PiIcons.Add,
                    enabled = !saving,
                    onClick = {
                        probeNotice = null
                        editingModel = ModelEditTarget.New
                    },
                )
            }

            probeError?.let { msg ->
                FormBanner(
                    text = msg,
                    tone = palette.error,
                    icon = PiIcons.Error,
                    onDismiss = { probeError = null },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }
            probeNotice?.let { msg ->
                FormBanner(
                    text = msg,
                    tone = palette.success,
                    icon = PiIcons.CheckCircle,
                    onDismiss = { probeNotice = null },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }

            if (f.models.isEmpty() && !overriding) {
                ModelsCard {
                    Column(
                        modifier = Modifier.padding(ModelsCardPadding),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            tr("还没有配置模型", "No models configured yet"),
                            style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            tr(
                                "填好 Base URL 后点「拉取模型」会自动识别上游视觉、推理、上下文与价格，并用 Pi 内置目录补全缺失能力；也可点「添加模型」手动录入。",
                                "Enter your Base URL and tap \"Fetch Models\" to auto-detect vision, reasoning, limits & pricing (with built-in catalog fallback), or tap \"Add Model\" manually.",
                            ),
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (f.models.isNotEmpty()) {
                if (f.models.size >= 5) {
                    Box(Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal)) {
                        PiSearchField(
                            value = modelSearch,
                            onValueChange = { modelSearch = it },
                            placeholder = tr("筛选已配置模型 (${f.models.size})", "Filter configured models (${f.models.size})"),
                        )
                    }
                }
                val indexedVisible = remember(f.models, modelSearch) {
                    val q = modelSearch.trim().lowercase()
                    f.models.mapIndexedNotNull { idx, m ->
                        if (q.isEmpty() || m.id.lowercase().contains(q) || m.name.lowercase().contains(q)) {
                            idx to m
                        } else {
                            null
                        }
                    }
                }
                if (indexedVisible.isEmpty()) {
                    ModelsCard {
                        Text(
                            tr("没有匹配「$modelSearch」的模型", "No models matching \"$modelSearch\""),
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(ModelsCardPadding),
                        )
                    }
                } else {
                    ModelsCard {
                        Column {
                            indexedVisible.forEachIndexed { pos, (realIndex, model) ->
                                if (pos > 0) ModelsDivider(startIndent = ModelsCardPadding)
                                ConfiguredModelRow(
                                    model = model,
                                    index = realIndex,
                                    onClick = { editingModel = ModelEditTarget.Existing(realIndex) },
                                )
                            }
                        }
                    }
                }
            }

            error?.let { msg ->
                FormBanner(
                    text = msg,
                    tone = palette.error,
                    icon = PiIcons.Error,
                    onDismiss = { error = null },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }
        }

        // ---- 吸底操作栏 ----
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RectangleShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isNew) {
                    PiSecondaryButton(
                        label = if (overriding) tr("移除覆盖", "Remove") else tr("删除", "Delete"),
                        tone = palette.error,
                        enabled = !saving,
                        onClick = { confirmDelete = true },
                    )
                }
                PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                PiPrimaryButton(
                    label = if (saving) tr("保存中…", "Saving…") else tr("保存配置", "Save"),
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val id = (if (isNew) f.id else initial.id).trim()
                        when {
                            id.isEmpty() -> {
                                error = tr("供应商 ID 不能为空。", "Provider ID cannot be empty.")
                                return@PiPrimaryButton
                            }
                            isNew && idCheck == IdCheck.AlreadyCustom -> {
                                error = tr("models.json 里已经有「$id」了，请直接编辑它。", "models.json already defines \"$id\". Please edit it directly.")
                                return@PiPrimaryButton
                            }
                        }
                        val h = host() ?: run {
                            error = tr("引擎没在运行。", "Engine is not running.")
                            return@PiPrimaryButton
                        }
                        when (val r = f.toJson()) {
                            is ProviderForm.Result.Invalid -> error = r.message
                            is ProviderForm.Result.Ok -> {
                                if (!ProviderForm.hasEffectiveOverride(r.json)) {
                                    error = ProviderForm.formatSdkProviderError(
                                        raw = "must specify \"baseUrl\", \"headers\", \"compat\", \"modelOverrides\", or \"models\"",
                                        providerId = id,
                                        overriding = overriding,
                                        hasExistingOverride = !isNew && overriding,
                                    )
                                    return@PiPrimaryButton
                                }
                                saving = true
                                error = null
                                scope.launch {
                                    runCatching { h.advanced.setProvider(id, r.json) }
                                        .onSuccess { onDone() }
                                        .onFailure {
                                            error = ProviderForm.formatSdkProviderError(
                                                raw = it.message,
                                                providerId = id,
                                                overriding = overriding,
                                                hasExistingOverride = !isNew && overriding,
                                            )
                                            saving = false
                                        }
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    // ---- 单模型独立编辑器 Sheet ----
    editingModel?.let { target ->
        val existingIdx = (target as? ModelEditTarget.Existing)?.index
        val initialModel = existingIdx?.let { f.models.getOrNull(it) } ?: ProviderForm.ModelForm()
        val otherModelIds = remember(f.models, existingIdx) {
            f.models.mapIndexedNotNull { idx, m ->
                if (idx == existingIdx) null else m.id.trim().takeIf(String::isNotEmpty)
            }.toSet()
        }
        ModelDetailEditorSheet(
            initial = initialModel,
            isNew = target is ModelEditTarget.New,
            providerApi = f.api.ifBlank { activeHint?.defaultApi.orEmpty() },
            providerId = activeId,
            otherModelIds = otherModelIds,
            host = host,
            onDismiss = { editingModel = null },
            onDelete = existingIdx?.let { idx ->
                {
                    f = f.copy(models = f.models.filterIndexed { j, _ -> j != idx })
                    editingModel = null
                }
            },
            onSave = { saved ->
                f = when (target) {
                    is ModelEditTarget.New -> f.copy(models = f.models.filterNot { it.isBlankPlaceholder } + saved)
                    is ModelEditTarget.Existing -> f.copy(
                        models = f.models.mapIndexed { j, m -> if (j == target.index) saved else m },
                    )
                }
                editingModel = null
            },
        )
    }

    // ---- 上游拉取多选 + 一键补全 Sheet ----
    probeResult?.let { result ->
        ProbeModelsPickerSheet(
            result = result,
            existingModels = f.models,
            onDismiss = { probeResult = null },
            onEnrichExisting = { toEnrich ->
                val refs = toEnrich.map(::probedToModelForm)
                val res = ProviderForm.enrichExistingModels(f.models, refs)
                if (res.enrichedModelCount > 0) {
                    f = f.copy(models = res.models)
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    probeNotice = tr(
                        "已为 ${res.enrichedModelCount} 个已有模型补全 ${res.enrichedFieldCount} 项缺失能力（视觉 / 推理 / 上下文 / 价格），点「保存配置」生效。",
                        "Enriched ${res.enrichedModelCount} existing model(s) with ${res.enrichedFieldCount} missing capability field(s). Tap Save to apply.",
                    )
                }
            },
            onConfirm = { picked ->
                val incoming = picked.map(::probedToModelForm)
                val beforeIds = f.models.mapNotNull { it.id.trim().takeIf(String::isNotEmpty) }.toSet()
                val merged = ProviderForm.mergeProbedModels(f.models, incoming)
                val addedModels = merged.filter { it.id.trim().isNotEmpty() && it.id.trim() !in beforeIds }
                val addedIds = addedModels.map { it.id.trim() }.toSet()
                val addedCount = addedModels.size
                val visionCount = addedModels.count { it.acceptsImages }
                val extendedCount = addedModels.count { m ->
                    val eff = ProviderForm.effectiveThinkingLevels(m.thinkingLevelMap)
                    m.reasoning && ("xhigh" in eff || "max" in eff)
                }
                val enrichedCount = picked.count {
                    it.id.trim() in addedIds && (it.metadataSource == "builtin" || it.metadataSource == "merged")
                }
                f = f.copy(models = merged)
                probeResult = null
                if (addedCount > 0) {
                    probeError = null
                    val detailParts = buildList {
                        if (visionCount > 0) add(tr("$visionCount 个支持视觉", "$visionCount vision"))
                        if (extendedCount > 0) add(tr("$extendedCount 个含 xhigh/max 档位", "$extendedCount xhigh/max"))
                        if (enrichedCount > 0) add(tr("$enrichedCount 个已自动补全内置能力", "$enrichedCount catalog-enriched"))
                    }
                    val detailSuffix = if (detailParts.isNotEmpty()) "（${detailParts.joinToString(" · ")}）" else ""
                    probeNotice = tr(
                        "已导入 $addedCount 个模型$detailSuffix，可轻点任意模型微调参数，最后点「保存配置」生效。",
                        "Imported $addedCount model(s)$detailSuffix. Tap any model to fine-tune, then tap Save.",
                    )
                }
            },
        )
    }

    if (confirmDelete && !isNew) {
        PiSettingsDialog(
            onDismissRequest = { confirmDelete = false },
            title = if (overriding) tr("移除「${initial.id}」的自定义覆盖？", "Remove override for \"${initial.id}\"?")
            else tr("删除自定义供应商「${initial.id}」？", "Delete provider \"${initial.id}\"?"),
            body = if (overriding) {
                tr("移除后将恢复使用该内置供应商的默认地址与模型目录。", "Restores the built-in provider's default endpoint and model catalog.")
            } else {
                tr("将从 models.json 中删除此供应商及其自定义模型。", "Removes this custom provider and its models from models.json.")
            },
            confirmationLabel = if (overriding) tr("移除覆盖", "Remove Override") else tr("删除", "Delete"),
            confirmationTone = palette.error,
            onConfirm = {
                confirmDelete = false
                val h = host() ?: return@PiSettingsDialog
                saving = true
                scope.launch {
                    runCatching { h.advanced.removeProvider(initial.id) }
                        .onSuccess { onDone() }
                        .onFailure { error = it.message; saving = false }
                }
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmDelete = false },
        )
    }
}

/** 供应商表单内的紧凑模型摘要行：一眼看清视觉/推理/上下文/价格，轻点进入独立编辑面板。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConfiguredModelRow(
    model: ProviderForm.ModelForm,
    index: Int,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val hasAdvanced = model.api.isNotBlank() ||
        model.baseUrl.isNotBlank() ||
        model.compat.hasUiFields ||
        model.compat.extra.isNotEmpty()
    val ctxLong = model.contextWindow.trim().toLongOrNull()?.takeIf { it > 0 }
    val maxOutLong = model.maxTokens.trim().toLongOrNull()?.takeIf { it > 0 }
    val costIn = model.costInput.trim().toDoubleOrNull()
    val costOut = model.costOutput.trim().toDoubleOrNull()
    val price = priceLabel(costIn, costOut)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = ModelsCardPadding, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                model.name.ifBlank { model.id }.ifBlank { tr("新模型 #${index + 1}", "New Model #${index + 1}") },
                style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.id.isNotBlank() && model.name.isNotBlank() && model.name != model.id) {
                Text(
                    model.id,
                    style = PiTheme.text.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val pills = buildList<Pair<String, Boolean>> {
                if (model.acceptsImages) add(tr("视觉", "Vision") to true)
                model.extraInputModalities.forEach { add(it to false) }
                if (model.reasoning) {
                    val eff = ProviderForm.effectiveThinkingLevels(model.thinkingLevelMap)
                    val ext = buildList {
                        if ("xhigh" in eff) add("xhigh")
                        if ("max" in eff) add("max")
                    }.joinToString("/")
                    val label = if (ext.isNotEmpty()) tr("推理 · $ext", "Reasoning · $ext") else tr("推理", "Reasoning")
                    add(label to true)
                }
                contextLabel(ctxLong)?.let { add(tr("$it 上下文", "$it ctx") to false) }
                contextLabel(maxOutLong)?.let { add(tr("输出 $it", "Out $it") to false) }
                price?.let { add("$it /M" to false) }
                if (hasAdvanced) add(tr("已调优", "Tuned") to false)
            }
            if (pills.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    pills.forEach { (label, highlight) ->
                        TagPill(label, tone = if (highlight) palette.accent else palette.muted)
                    }
                }
            } else {
                Text(
                    tr("仅文本 · 轻点配置能力或点上方「补全能力」", "Text only · tap to configure or use Auto-Fill"),
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = PiIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}

/** 独立的单模型详情编辑器：清晰分区、智能补全、数字键盘与一键额度预设，告别手风琴嵌套滚动。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelDetailEditorSheet(
    initial: ProviderForm.ModelForm,
    isNew: Boolean,
    providerApi: String,
    providerId: String,
    otherModelIds: Set<String>,
    host: () -> ModelsHost?,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (ProviderForm.ModelForm) -> Unit,
) {
    val palette = PiTheme.palette
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var draft by remember(initial) { mutableStateOf(initial) }
    val hasAdvancedInitially = remember(initial) {
        initial.api.isNotBlank() ||
            initial.baseUrl.isNotBlank() ||
            initial.hasCost ||
            initial.compat.hasUiFields ||
            initial.compat.extra.isNotEmpty()
    }
    var advancedOpen by remember(initial) { mutableStateOf(hasAdvancedInitially) }
    var matching by remember(initial) { mutableStateOf(false) }
    var matchNotice by remember(initial) { mutableStateOf<String?>(null) }
    var validationError by remember(initial) { mutableStateOf<String?>(null) }

    val hasAdvancedNow = draft.api.isNotBlank() ||
        draft.baseUrl.isNotBlank() ||
        draft.hasCost ||
        draft.compat.hasUiFields ||
        draft.compat.extra.isNotEmpty()

    PiSheet(onDismiss = onDismiss, fullHeight = true) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 顶部标题 + 实时能力预览 ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(start = PiSpacing.small),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (isNew) tr("添加模型", "Add Model")
                        else draft.name.ifBlank { draft.id }.ifBlank { tr("编辑模型", "Edit Model") },
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TagPill(
                            if (draft.acceptsImages) tr("视觉", "Vision") else tr("纯文本", "Text"),
                            tone = if (draft.acceptsImages) palette.accent else palette.muted,
                        )
                        if (draft.reasoning) {
                            TagPill(tr("深度思考", "Reasoning"), tone = palette.accent)
                        }
                        contextLabel(draft.contextWindow.trim().toLongOrNull())?.let {
                            TagPill(tr("$it 上下文", "$it ctx"))
                        }
                        contextLabel(draft.maxTokens.trim().toLongOrNull())?.let {
                            TagPill(tr("输出 $it", "Out $it"))
                        }
                    }
                }
                val sheetDismiss = LocalPiSheetDismiss.current
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = CircleShape,
                            containerColor = PiSheetChromeMetrics.sheetControlBg,
                            onClickLabel = tr("关闭", "Close"),
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { (sheetDismiss ?: onDismiss)() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭", "Close"),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ---- 1. 标识与名称 ----
            ModelsSectionLabel(tr("模型标识", "Identity"))
            ModelsCard {
                Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LabeledField(
                        label = tr("模型 ID", "Model ID"),
                        value = draft.id,
                        placeholder = "gpt-4o / claude-sonnet-4-5 / deepseek-r1",
                        keyboardType = KeyboardType.Ascii,
                        clearable = true,
                        error = if (draft.id.trim().isNotEmpty() && draft.id.trim() in otherModelIds) {
                            tr("当前供应商已存在同名模型 ID", "Duplicate model ID in this provider")
                        } else {
                            null
                        },
                        labelTrailing = {
                            FormActionChip(
                                label = if (matching) tr("匹配中…", "Matching…") else tr("智能补全", "Auto-Fill"),
                                icon = PiIcons.Magic,
                                accent = true,
                                loading = matching,
                                enabled = draft.id.isNotBlank() && !matching,
                                onClick = {
                                    matchNotice = null
                                    validationError = null
                                    val cleanId = draft.id.trim()
                                    if (cleanId.isEmpty()) return@FormActionChip
                                    val h = host()
                                    if (h == null) {
                                        validationError = tr("引擎没在运行。", "Engine is not running.")
                                        return@FormActionChip
                                    }
                                    matching = true
                                    scope.launch {
                                        runCatching {
                                            h.advanced.matchCatalogModels(
                                                ids = listOf(cleanId),
                                                providerId = providerId.ifBlank { null },
                                                api = providerApi.ifBlank { null },
                                            )
                                        }.onSuccess { matches ->
                                            matching = false
                                            val matched = matches.firstOrNull()
                                            if (matched == null) {
                                                matchNotice = tr(
                                                    "内置目录未找到「$cleanId」，请按实际情况在下方开启视觉 / 推理与上下文。",
                                                    "\"$cleanId\" was not found in the built-in catalog. Configure vision, reasoning & limits below.",
                                                )
                                            } else {
                                                val (enriched, delta) = ProviderForm.enrichModel(draft, probedToModelForm(matched))
                                                draft = enriched
                                                if (delta > 0) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    val refTag = matched.matchedCatalogId?.let { "（参考 $it）" }.orEmpty()
                                                    matchNotice = tr(
                                                        "已自动补全 $delta 项能力$refTag，不会覆盖你手填的值。",
                                                        "Auto-filled $delta capability field(s)$refTag without overwriting your edits.",
                                                    )
                                                } else {
                                                    matchNotice = tr(
                                                        "当前参数已完整，无需额外补全。",
                                                        "All known capabilities are already filled in.",
                                                    )
                                                }
                                            }
                                        }.onFailure { err ->
                                            matching = false
                                            validationError = err.message ?: tr("能力匹配失败。", "Capability match failed.")
                                        }
                                    }
                                },
                            )
                        },
                    ) { draft = draft.copy(id = it) }
                    LabeledField(
                        label = tr("显示名（可选）", "Display Name (optional)"),
                        value = draft.name,
                        placeholder = tr("留空则直接展示模型 ID", "Defaults to Model ID if blank"),
                        monospace = false,
                        clearable = true,
                    ) { draft = draft.copy(name = it) }
                }
            }

            matchNotice?.let { msg ->
                FormBanner(
                    text = msg,
                    tone = palette.accent,
                    icon = PiIcons.Magic,
                    onDismiss = { matchNotice = null },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }

            // ---- 2. 核心能力 ----
            ModelsSectionLabel(tr("核心能力", "Capabilities"))
            ModelsCard {
                Column {
                    val hasInputLimits = draft.extra.containsKey("inputLimits")
                    val visionSupporting = buildList {
                        if (draft.extraInputModalities.isNotEmpty()) {
                            add(tr("同时保留模态：${draft.extraInputModalities.joinToString(", ")}", "Preserves extra modalities: ${draft.extraInputModalities.joinToString(", ")}"))
                        }
                        if (hasInputLimits) {
                            add(tr("已附带图片压缩上限 (inputLimits)", "Includes image resize limits (inputLimits)"))
                        }
                        if (isEmpty()) {
                            add(tr("开启后允许发送图片给该模型（写入 input: [text, image]）", "Allows sending images to this model (writes input: [text, image])"))
                        }
                    }.joinToString(" · ")
                    PiSettingsToggleRow(
                        title = tr("支持视觉图片输入", "Accepts Images (Vision)"),
                        supporting = visionSupporting,
                        checked = draft.acceptsImages,
                        onCheckedChange = { draft = draft.copy(acceptsImages = it) },
                    )
                    ModelsDivider()
                    PiSettingsToggleRow(
                        title = tr("支持深度思考（推理模型）", "Reasoning Model"),
                        supporting = tr("开启后在聊天栏显示思考深度切换器", "Shows thinking effort selector in chat"),
                        checked = draft.reasoning,
                        onCheckedChange = { draft = draft.copy(reasoning = it) },
                    )
                    if (draft.reasoning) {
                        ModelsDivider()
                        val hasRawExtraThinking = draft.extra.containsKey("thinkingLevelMap")
                        val effectiveLevels = ProviderForm.effectiveThinkingLevels(draft.thinkingLevelMap)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = ModelsCardPadding, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    tr("思考档位（thinkingLevelMap）", "Thinking Levels (thinkingLevelMap)"),
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
                                )
                                if (!hasRawExtraThinking && draft.hasCustomThinkingLevels) {
                                    Text(
                                        tr("恢复默认", "Reset"),
                                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                        color = palette.accent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .piClickable(
                                                pressedScale = PiMotion.pressScale,
                                                haptic = PiHaptic.Tick,
                                                onClick = { draft = draft.copy(thinkingLevelMap = emptyMap()) },
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (hasRawExtraThinking) {
                                Text(
                                    tr(
                                        "该模型在 models.json 中含非标准 thinkingLevelMap，保存时将原样保留。",
                                        "This model has a custom thinkingLevelMap in models.json that will be preserved as-is.",
                                    ),
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    ProviderForm.MODEL_THINKING_LEVELS.forEach { lvl ->
                                        PiChip(
                                            text = thinkingLabelOf(lvl),
                                            selected = lvl in effectiveLevels,
                                            onClick = {
                                                draft = draft.copy(
                                                    thinkingLevelMap = ProviderForm.toggleThinkingLevel(draft.thinkingLevelMap, lvl),
                                                )
                                            },
                                        )
                                    }
                                }
                                val wireOverrides = draft.thinkingLevelMap.entries
                                    .filter { (k, v) -> v != null && v != k }
                                    .map { (k, v) -> "$k→$v" }
                                Text(
                                    if (wireOverrides.isNotEmpty()) {
                                        tr(
                                            "默认开启 off–high，点选 xhigh / max 可解锁扩展档位 · 映射：${wireOverrides.joinToString(", ")}",
                                            "off–high enabled by default; tap xhigh / max for extended tiers · Wire: ${wireOverrides.joinToString(", ")}",
                                        )
                                    } else {
                                        tr(
                                            "默认开启 off–high，点选 xhigh / max 可解锁扩展档位",
                                            "off–high enabled by default; tap xhigh / max to unlock extended tiers",
                                        )
                                    },
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // ---- 3. 上下文与输出额度 ----
            ModelsSectionLabel(tr("上下文与输出额度", "Context & Output Limits"))
            ModelsCard {
                Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LabeledField(
                            label = tr("上下文窗口（tokens）", "Context Window (tokens)"),
                            value = draft.contextWindow,
                            placeholder = "128000",
                            keyboardType = KeyboardType.Number,
                            clearable = true,
                        ) { draft = draft.copy(contextWindow = it) }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CONTEXT_PRESETS.forEach { (label, tokens) ->
                                PiChip(
                                    text = label,
                                    selected = draft.contextWindow.trim() == tokens,
                                    onClick = { draft = draft.copy(contextWindow = tokens) },
                                )
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LabeledField(
                            label = tr("最大输出（maxTokens）", "Max Output (maxTokens)"),
                            value = draft.maxTokens,
                            placeholder = "16384",
                            keyboardType = KeyboardType.Number,
                            clearable = true,
                        ) { draft = draft.copy(maxTokens = it) }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OUTPUT_PRESETS.forEach { (label, tokens) ->
                                PiChip(
                                    text = label,
                                    selected = draft.maxTokens.trim() == tokens,
                                    onClick = { draft = draft.copy(maxTokens = tokens) },
                                )
                            }
                        }
                    }
                }
            }

            // ---- 4. 进阶参数（折叠） ----
            ModelsCard(accent = advancedOpen) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Click,
                                onClick = { advancedOpen = !advancedOpen },
                            )
                            .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    tr("进阶参数（单模型覆盖 · 价格 · compat）", "Advanced (Overrides · Pricing · compat)"),
                                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (hasAdvancedNow) {
                                    TagPill(tr("已配置", "Configured"), tone = palette.accent)
                                }
                            }
                            Text(
                                tr("按需为单个模型覆盖协议/地址、填写百万 token 价格或兼容开关", "Override API/URL, USD/1M pricing, or compat per model"),
                                style = PiTheme.text.meta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (advancedOpen) PiIcons.ExpandLess else PiIcons.ExpandMore,
                            contentDescription = null,
                            tint = if (advancedOpen) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    if (advancedOpen) {
                        ModelsDivider()
                        Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                LabeledField(
                                    label = tr("协议覆盖", "API Override"),
                                    value = draft.api,
                                    placeholder = providerApi.ifBlank { "openai-completions" },
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Ascii,
                                    clearable = true,
                                ) { draft = draft.copy(api = it) }
                                LabeledField(
                                    label = tr("地址覆盖", "URL Override"),
                                    value = draft.baseUrl,
                                    placeholder = tr("沿用供应商", "Inherits"),
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Uri,
                                    clearable = true,
                                ) { draft = draft.copy(baseUrl = it) }
                            }
                            Text(
                                tr("价格（美元 / 百万 token，均可选；填价格需同时提供输入与输出）", "Pricing (USD / 1M tokens, optional; input & output required together)"),
                                style = PiTheme.text.meta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                LabeledField(
                                    label = tr("输入", "Input"),
                                    value = draft.costInput,
                                    placeholder = "3",
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Decimal,
                                    clearable = true,
                                ) { draft = draft.copy(costInput = it) }
                                LabeledField(
                                    label = tr("输出", "Output"),
                                    value = draft.costOutput,
                                    placeholder = "15",
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Decimal,
                                    clearable = true,
                                ) { draft = draft.copy(costOutput = it) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                LabeledField(
                                    label = tr("缓存读", "Cache Read"),
                                    value = draft.costCacheRead,
                                    placeholder = "0.3",
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Decimal,
                                    clearable = true,
                                ) { draft = draft.copy(costCacheRead = it) }
                                LabeledField(
                                    label = tr("缓存写", "Cache Write"),
                                    value = draft.costCacheWrite,
                                    placeholder = "3.75",
                                    modifier = Modifier.weight(1f),
                                    keyboardType = KeyboardType.Decimal,
                                    clearable = true,
                                ) { draft = draft.copy(costCacheWrite = it) }
                            }
                            LabeledField(
                                label = tr("图片输出（可选 · imageOutput）", "Image Output (optional · imageOutput)"),
                                value = draft.costImageOutput,
                                placeholder = tr("留空沿用输出价", "Defaults to output rate"),
                                keyboardType = KeyboardType.Decimal,
                                clearable = true,
                            ) { draft = draft.copy(costImageOutput = it) }
                        }
                        ModelsDivider()
                        CompatEditorFields(
                            compat = draft.compat,
                            onChange = { draft = draft.copy(compat = it) },
                            modifier = Modifier.padding(ModelsCardPadding),
                        )
                    }
                }
            }

            validationError?.let { msg ->
                FormBanner(
                    text = msg,
                    tone = palette.error,
                    icon = PiIcons.Error,
                    onDismiss = { validationError = null },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }
        }

        // ---- 吸底按钮栏 ----
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RectangleShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    PiSecondaryButton(
                        label = tr("删除", "Delete"),
                        tone = palette.error,
                        onClick = onDelete,
                    )
                }
                PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                PiPrimaryButton(
                    label = if (isNew) tr("添加到列表", "Add Model") else tr("完成编辑", "Done"),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val cleanId = draft.id.trim()
                        if (cleanId.isEmpty()) {
                            validationError = tr("模型 ID 不能为空。", "Model ID cannot be empty.")
                            return@PiPrimaryButton
                        }
                        if (cleanId in otherModelIds) {
                            validationError = tr("当前供应商已存在同名模型「$cleanId」。", "Duplicate model ID \"$cleanId\" in this provider.")
                            return@PiPrimaryButton
                        }
                        val check = ProviderForm(id = "check", models = listOf(draft.copy(id = cleanId))).toJson()
                        if (check is ProviderForm.Result.Invalid) {
                            validationError = check.message
                            return@PiPrimaryButton
                        }
                        onSave(draft.copy(id = cleanId))
                    },
                )
            }
        }
    }
}

/** 供应商与单模型共用的 `compat` 参数编辑块（对齐 `@earendil-works/pi-ai/providers/compat-schema`）。 */
@Composable
private fun CompatEditorFields(
    compat: ProviderForm.CompatForm,
    onChange: (ProviderForm.CompatForm) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("思考参数格式（thinkingFormat）", "Thinking Format (thinkingFormat)"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                COMMON_THINKING_FORMATS.forEach { (value, label) ->
                    PiChip(
                        text = label,
                        selected = compat.thinkingFormat == value,
                        onClick = { onChange(compat.copy(thinkingFormat = value)) },
                    )
                }
            }
            LabeledField(
                label = tr("自定义格式名（留空 = 自动探测）", "Custom Format (blank = auto-detect)"),
                value = compat.thinkingFormat,
                placeholder = "openai / deepseek / qwen / zai / together / chat-template",
                keyboardType = KeyboardType.Ascii,
                clearable = true,
            ) { onChange(compat.copy(thinkingFormat = it)) }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("最大输出字段（maxTokensField）", "Max Tokens Field (maxTokensField)"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
            )
            val options = MAX_TOKENS_FIELD_OPTIONS
            val selectedIndex = options.indexOfFirst { it.first == compat.maxTokensField }.coerceAtLeast(0)
            McpSegmentedTrack(
                options = listOf(tr("自动", "Auto"), "max_completion", "max_tokens"),
                selectedIndex = selectedIndex,
                onSelect = { idx -> onChange(compat.copy(maxTokensField = options[idx].first)) },
            )
        }

        CompatTriStateRow(
            label = tr("支持 developer 角色（supportsDeveloperRole）", "Developer Role (supportsDeveloperRole)"),
            value = compat.supportsDeveloperRole,
            onChange = { onChange(compat.copy(supportsDeveloperRole = it)) },
        )
        CompatTriStateRow(
            label = tr("支持 reasoning_effort（supportsReasoningEffort）", "Reasoning Effort (supportsReasoningEffort)"),
            value = compat.supportsReasoningEffort,
            onChange = { onChange(compat.copy(supportsReasoningEffort = it)) },
        )
        CompatTriStateRow(
            label = tr("支持 store 字段（supportsStore）", "Store Field (supportsStore)"),
            value = compat.supportsStore,
            onChange = { onChange(compat.copy(supportsStore = it)) },
        )

        Text(
            if (compat.extra.isNotEmpty()) {
                tr(
                    "其余 ${compat.extra.size} 项高级 compat 字段（如 ${compat.extra.keys.take(3).joinToString(", ")}）将在保存时原样保留。",
                    "${compat.extra.size} additional compat field(s) (${compat.extra.keys.take(3).joinToString(", ")}) will be preserved on save.",
                )
            } else {
                tr(
                    "更多高级兼容字段可通过外部「导入 / 编辑 models.json」配置，此处保存时无损保留。",
                    "More advanced compat fields can be edited via \"Import / Edit models.json\" and are preserved lossless here.",
                )
            },
            style = PiTheme.text.meta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CompatTriStateRow(
    label: String,
    value: Boolean?,
    onChange: (Boolean?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
        )
        val selectedIndex = when (value) {
            null -> 0
            true -> 1
            false -> 2
        }
        McpSegmentedTrack(
            options = listOf(tr("自动", "Auto"), tr("开启", "On"), tr("关闭", "Off")),
            selectedIndex = selectedIndex,
            onSelect = { idx ->
                onChange(
                    when (idx) {
                        1 -> true
                        2 -> false
                        else -> null
                    },
                )
            },
        )
    }
}

/**
 * 从上游 `/models` 接口拉取后的移动端多选导入面板：
 * - 自动识别视觉、推理、思考档位、上下文、价格与 `inputLimits`（并融合 Pi 内置目录兜底）；
 * - 支持按「全部 / 未添加 / 可补全 / 视觉 / 推理」快速筛选；
 * - 若已有模型缺失视觉或上下文等能力，顶部直接提供「一键补全」，绝不覆盖用户已手调字段。
 */
@Composable
private fun ProbeModelsPickerSheet(
    result: HostAdvanced.ProbeModelsResult,
    existingModels: List<ProviderForm.ModelForm>,
    onDismiss: () -> Unit,
    onEnrichExisting: (List<HostAdvanced.ProbedModel>) -> Unit,
    onConfirm: (List<HostAdvanced.ProbedModel>) -> Unit,
) {
    val palette = PiTheme.palette
    var query by remember(result) { mutableStateOf("") }
    var filter by remember(result) { mutableStateOf(ProbeFilter.All) }
    var selectedIds by remember(result) { mutableStateOf<Set<String>>(emptySet()) }

    val existingById = remember(existingModels) {
        existingModels.mapNotNull { m ->
            val id = m.id.trim()
            if (id.isEmpty()) null else id to m
        }.toMap()
    }
    val existingIds = existingById.keys

    val enrichableModels = remember(result, existingById) {
        result.models.filter { probed ->
            val current = existingById[probed.id.trim()] ?: return@filter false
            ProviderForm.canEnrich(current, probedToModelForm(probed))
        }
    }
    val enrichableIds = remember(enrichableModels) {
        enrichableModels.map { it.id }.toSet()
    }

    val availableCount = remember(result, existingIds) {
        result.models.count { it.id !in existingIds }
    }
    val visionCount = remember(result) {
        result.models.count { it.acceptsImages == true }
    }
    val reasoningCount = remember(result) {
        result.models.count { it.reasoning == true }
    }
    val hasExistingOverlap = availableCount < result.models.size

    val filtered = remember(result, query, filter, existingIds, enrichableIds) {
        val q = query.trim().lowercase()
        result.models.filter { m ->
            val passFilter = when (filter) {
                ProbeFilter.All -> true
                ProbeFilter.OnlyNew -> m.id !in existingIds
                ProbeFilter.Enrichable -> m.id in enrichableIds
                ProbeFilter.Vision -> m.acceptsImages == true
                ProbeFilter.Reasoning -> m.reasoning == true
            }
            if (!passFilter) return@filter false
            if (q.isEmpty()) return@filter true
            m.id.lowercase().contains(q) || (m.name?.lowercase()?.contains(q) == true)
        }
    }
    val selectableFilteredIds = remember(filtered, existingIds) {
        filtered.mapNotNull { m -> m.id.takeIf { it !in existingIds } }
    }
    val allFilteredSelected = selectableFilteredIds.isNotEmpty() && selectableFilteredIds.all { it in selectedIds }

    val endpointDisplay = remember(result.endpoint) {
        result.endpoint.removePrefix("https://").removePrefix("http://")
    }

    PiSheet(
        onDismiss = onDismiss,
        fullHeight = result.models.size > 6,
        resetKey = result.endpoint,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        tr("选择要导入的模型", "Select Models to Import"),
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (availableCount == 0) {
                            tr(
                                "共 ${result.models.size} 个模型（均已在列表中） · $endpointDisplay",
                                "${result.models.size} models (all already added) · $endpointDisplay",
                            )
                        } else {
                            tr(
                                "发现 ${result.models.size} 个模型 · $endpointDisplay",
                                "Found ${result.models.size} models · $endpointDisplay",
                            )
                        },
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val sheetDismiss = LocalPiSheetDismiss.current
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = CircleShape,
                            containerColor = PiSheetChromeMetrics.sheetControlBg,
                            onClickLabel = tr("关闭", "Close"),
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { (sheetDismiss ?: onDismiss)() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭", "Close"),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (enrichableModels.isNotEmpty()) {
                FormBanner(
                    title = tr("发现 ${enrichableModels.size} 个已有模型可补全能力", "${enrichableModels.size} existing model(s) can be enriched"),
                    text = tr(
                        "上游接口或内置目录返回了缺失的视觉、推理、上下文或价格信息，点击即可无损补全。",
                        "Missing vision, reasoning, limits, or pricing found from upstream/built-in catalog. Tap to fill safely.",
                    ),
                    tone = palette.accent,
                    icon = PiIcons.Magic,
                    actionLabel = tr("一键补全", "Enrich All"),
                    onAction = { onEnrichExisting(enrichableModels) },
                )
            }

            if (result.models.size >= 5) {
                PiSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("搜索模型 ID 或名称", "Filter by model ID or name"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PiChip(
                        text = tr("全部 (${result.models.size})", "All (${result.models.size})"),
                        selected = filter == ProbeFilter.All,
                        onClick = { filter = ProbeFilter.All },
                    )
                    if (hasExistingOverlap) {
                        PiChip(
                            text = tr("未添加 ($availableCount)", "New ($availableCount)"),
                            selected = filter == ProbeFilter.OnlyNew,
                            onClick = { filter = ProbeFilter.OnlyNew },
                        )
                    }
                    if (enrichableModels.isNotEmpty()) {
                        PiChip(
                            text = tr("可补全 (${enrichableModels.size})", "Enrichable (${enrichableModels.size})"),
                            selected = filter == ProbeFilter.Enrichable,
                            onClick = { filter = ProbeFilter.Enrichable },
                        )
                    }
                    if (visionCount > 0) {
                        PiChip(
                            text = tr("视觉 ($visionCount)", "Vision ($visionCount)"),
                            selected = filter == ProbeFilter.Vision,
                            onClick = { filter = ProbeFilter.Vision },
                        )
                    }
                    if (reasoningCount > 0) {
                        PiChip(
                            text = tr("推理 ($reasoningCount)", "Reasoning ($reasoningCount)"),
                            selected = filter == ProbeFilter.Reasoning,
                            onClick = { filter = ProbeFilter.Reasoning },
                        )
                    }
                }
                if (selectableFilteredIds.isNotEmpty()) {
                    FormActionChip(
                        label = if (allFilteredSelected) tr("取消全选", "Clear") else tr("全选当前", "Select All"),
                        accent = true,
                        onClick = {
                            selectedIds = if (allFilteredSelected) {
                                selectedIds - selectableFilteredIds.toSet()
                            } else {
                                selectedIds + selectableFilteredIds
                            }
                        },
                    )
                }
            }
        }

        val listModifier = Modifier
            .weight(1f, fill = result.models.size > 6)
            .fillMaxWidth()

        if (filtered.isEmpty()) {
            Box(
                modifier = listModifier.padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    tr("没有匹配的模型", "No matching models"),
                    style = PiTheme.text.prose,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = listModifier,
                contentPadding = PaddingValues(
                    start = PiSettingsMetrics.pageHorizontal,
                    end = PiSettingsMetrics.pageHorizontal,
                    top = 6.dp,
                    bottom = 12.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(filtered, key = { _, m -> m.id }, contentType = { _, _ -> "preset_model_row" }) { _, model ->
                    val alreadyAdded = model.id in existingIds
                    val enrichable = model.id in enrichableIds
                    val checked = model.id in selectedIds
                    ProbeModelRow(
                        model = model,
                        checked = checked,
                        alreadyAdded = alreadyAdded,
                        enrichable = enrichable,
                        onToggle = {
                            when {
                                enrichable -> onEnrichExisting(listOf(model))
                                alreadyAdded -> Unit
                                else -> selectedIds = if (checked) selectedIds - model.id else selectedIds + model.id
                            }
                        },
                    )
                }
            }
        }

        Box(
            modifier = Modifier.piSurface(
                depth = PiDepth.Flat,
                shape = RectangleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                PiPrimaryButton(
                    label = if (selectedIds.isEmpty()) {
                        tr("请选择模型", "Select Models")
                    } else {
                        tr("导入 ${selectedIds.size} 个模型", "Import ${selectedIds.size} Model(s)")
                    },
                    enabled = selectedIds.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val picked = result.models.filter { it.id in selectedIds && it.id !in existingIds }
                        onConfirm(picked)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProbeModelRow(
    model: HostAdvanced.ProbedModel,
    checked: Boolean,
    alreadyAdded: Boolean,
    enrichable: Boolean,
    onToggle: () -> Unit,
) {
    val palette = PiTheme.palette
    val clickable = !alreadyAdded || enrichable
    val borderColor = when {
        checked -> palette.accent.copy(alpha = 0.55f)
        enrichable -> palette.accent.copy(alpha = 0.35f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }
    val containerColor = when {
        checked -> palette.accent.copy(alpha = 0.08f)
        enrichable -> palette.accent.copy(alpha = 0.04f)
        alreadyAdded -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Box(
        modifier = Modifier
            .piInteractiveSurface(
                depth = if (checked) PiDepth.Raised else PiDepth.Card,
                shape = RoundedCornerShape(12.dp),
                containerColor = containerColor,
                borderColor = borderColor,
                enabled = clickable,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onToggle,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(6.dp),
                        containerColor = when {
                            enrichable -> palette.accent.copy(alpha = 0.14f)
                            alreadyAdded -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                            checked -> palette.accent
                            else -> MaterialTheme.colorScheme.surface
                        },
                        borderWidth = 0.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    enrichable -> Icon(
                        imageVector = PiIcons.Magic,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = palette.accent,
                    )
                    checked || alreadyAdded -> Icon(
                        imageVector = PiIcons.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (alreadyAdded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
                    )
                    else -> Box(
                        modifier = Modifier
                            .size(20.dp)
                            .piSurface(
                                depth = PiDepth.Flat,
                                shape = RoundedCornerShape(6.dp),
                                containerColor = MaterialTheme.colorScheme.surface,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                borderWidth = 1.dp,
                            ),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    model.name?.takeIf { it.isNotBlank() } ?: model.id,
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                    color = if (alreadyAdded && !enrichable) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!model.name.isNullOrBlank() && model.name != model.id) {
                    Text(
                        model.id,
                        style = PiTheme.text.monoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val extendedLevels = model.thinkingLevels.orEmpty().filter { it == "xhigh" || it == "max" }
                val price = model.cost?.let { priceLabel(it.input, it.output) }
                val tags = buildList<Pair<String, Boolean>> {
                    if (model.acceptsImages == true) add(tr("视觉", "Vision") to true)
                    if (model.reasoning == true) add(tr("推理", "Reasoning") to true)
                    extendedLevels.forEach { add(it to true) }
                    model.contextWindow?.takeIf { it > 0 }?.let { add(formatCompactTokens(it) to false) }
                    model.maxTokens?.takeIf { it > 0 }?.let { add(tr("输出 ${formatCompactTokens(it)}", "Max ${formatCompactTokens(it)}") to false) }
                    price?.let { add("$it /M" to false) }
                    when (model.metadataSource) {
                        "builtin" -> add(tr("内置补全", "Catalog") to false)
                        "merged" -> add(tr("上游+内置", "Merged") to false)
                    }
                }
                if (tags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        tags.forEach { (label, accent) ->
                            TagPill(label, tone = if (accent) palette.accent else palette.muted)
                        }
                    }
                }
                val noteParts = buildList {
                    model.thinkingDegraded?.takeIf { it.isNotEmpty() }?.let {
                        add(tr("档位已降级：${it.joinToString(", ")}", "Mapped: ${it.joinToString(", ")}"))
                    }
                    model.thinkingUnmapped?.takeIf { it.isNotEmpty() }?.let {
                        add(tr("未映射（用默认 5 档）：${it.joinToString(", ")}", "Unmapped (default 5): ${it.joinToString(", ")}"))
                    }
                }
                if (noteParts.isNotEmpty()) {
                    Text(
                        noteParts.joinToString(" · "),
                        style = PiTheme.text.meta,
                        color = palette.warning,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            when {
                enrichable -> TagPill(tr("点此补全", "Enrich"), tone = palette.accent)
                alreadyAdded -> TagPill(tr("已添加", "Added"))
            }
        }
    }
}

private fun formatCompactTokens(tokens: Int): String = when {
    tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
    tokens >= 1_048_576 && tokens % 1_048_576 == 0 -> "${tokens / 1_048_576}M"
    tokens >= 1_000_000 -> "${String.format(java.util.Locale.US, "%.1f", tokens / 1_000_000.0)}M"
    tokens >= 1_024 && tokens % 1_024 == 0 -> "${tokens / 1_024}K"
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> tokens.toString()
}
