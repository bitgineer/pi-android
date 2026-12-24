package app.pi.ui.models

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.host.HostAdvanced
import app.pi.host.HostAuth
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.models.ProviderForm
import app.pi.protocol.PiResponses
import app.pi.ui.PiTopBar
import app.pi.ui.PiTopBarIcon
import app.pi.ui.components.PiChip
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiEmptyState
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.components.PiInlineBanner
import app.pi.ui.components.PiPrimaryButton
import app.pi.ui.components.PiSearchField
import app.pi.ui.components.PiSkeletonCard
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.rememberPiShimmerPhase
import app.pi.ui.settings.G_MODELS_SCREEN
import app.pi.ui.settings.McpSegmentedTrack
import app.pi.ui.settings.PiInlineSegmentRow
import app.pi.ui.settings.PiSetting
import app.pi.ui.settings.PiSettingEditorSheet
import app.pi.ui.settings.PiSettingsCatalog
import app.pi.ui.settings.PiSettingsEntryRow
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.PiSettingsStore
import app.pi.ui.settings.PiSettingsToggleRow
import app.pi.ui.settings.boolIn
import app.pi.ui.settings.current
import app.pi.ui.settings.display
import app.pi.ui.settings.settingsPageTopInset
import app.pi.ui.settings.textIn
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piStagger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 模型、供应商与推理设置（100% 对齐 Pi 1.6.1 `ModelRuntime` 单一供应商注册表与 `SettingsManager` 语义）：
 *  1. **当前会话模型与思考等级**：查看当前会话模型（能力标签/价格）、一键切换模型（只本次 / 设为默认），并直接切换思考深度；
 *  2. **统一供应商列表**：与 SDK `ModelRuntime.getProviders()` + `models.json` 一致整合为单一供应商列表
 *     （当前使用与已连接置顶，支持全部 / 已连接 / 账号登录 / 自定义筛选，底部无缝集成添加自定义端点与导入 `models.json`）；
 *  3. **推理、作用域与缓存**：作用域与循环模型、1-tap 全局默认思考等级、逐模型思考等级、思考预算、实时缓存预热与细粒度诊断提示；
 *  4. **顶栏一键刷新目录**：按需向各供应商拉取最新模型目录并提示结果。
 */
@Composable
fun ModelsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    host: () -> ModelsHost?,
    store: PiSettingsStore,
    freshness: Int = 0,
    onSettingWritten: (String) -> Unit = {},
    onExternalSettingsWrite: () -> Unit = {},
    availableModels: List<PiResponses.ModelInfo> = emptyList(),
    onLoadAvailableModels: () -> Unit = {},
    initialProviderQuery: String? = null,
    initialOpenScoped: Boolean = false,
    runtimeDiagnostics: List<app.pi.ui.RuntimeDiagnostic> = emptyList(),
    onDismissRuntimeDiagnostics: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val isZh = PiLocale.isZh
    var reload by remember { mutableStateOf(0) }
    var data by remember { mutableStateOf<Data?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var query by remember(initialProviderQuery) { mutableStateOf(initialProviderQuery.orEmpty()) }
    var filter by remember { mutableStateOf(ProviderFilter.All) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf<RefreshSummary?>(null) }
    var showAllProviders by remember { mutableStateOf(false) }
    var openProvider by remember { mutableStateOf<String?>(null) }
    var initialHandled by remember(initialProviderQuery, initialOpenScoped) { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var form by remember { mutableStateOf<FormRequest?>(null) }
    var editingSetting by remember { mutableStateOf<PiSetting?>(null) }
    var pickingScoped by remember { mutableStateOf(false) }
    var pickingModelThinking by remember { mutableStateOf(false) }
    var modelsJsonOpen by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        val h = host()
        if (h == null) {
            data = null
            loaded = true
            return@LaunchedEffect
        }
        val next = coroutineScope {
            val providersDef = async { runCatching { h.auth.providers() } }
            val modelsDef = async { runCatching { h.models() }.getOrDefault(emptyList()) }
            val catalogAllDef = async { runCatching { h.catalogAll() }.getOrDefault(emptyList()) }
            val imageModelsDef = async { runCatching { h.imageModels(false, null) }.getOrDefault(emptyList()) }
            val classifierModelsDef = async { runCatching { h.classifierModels(false, null) }.getOrDefault(emptyList()) }
            val customDef = async { runCatching { h.advanced.modelsConfig() }.getOrNull() }
            val levelsDef = async { runCatching { h.thinkingLevels() }.getOrDefault(emptyList()) }
            val scopedDef = async { runCatching { h.advanced.scopedModels() }.getOrDefault(emptyList()) }
            val cacheDef = async { runCatching { h.advanced.cacheStatus() }.getOrNull() }
            val providers = providersDef.await()
            providers.exceptionOrNull()?.let { notice = tr("读取供应商失败：${it.message}", "Failed to load providers: ${it.message}") }
            Data(
                providers = providers.getOrDefault(emptyList()),
                models = modelsDef.await(),
                allCatalog = catalogAllDef.await(),
                imageModels = imageModelsDef.await(),
                classifierModels = classifierModelsDef.await(),
                custom = customDef.await(),
                current = h.currentModel(),
                thinkingLevel = h.currentThinking(),
                thinkingLevels = levelsDef.await(),
                scoped = scopedDef.await(),
                cache = cacheDef.await(),
            )
        }
        data = next
        loaded = true
        if (!initialHandled) {
            initialHandled = true
            if (initialOpenScoped) {
                onLoadAvailableModels()
                pickingScoped = true
            } else if (!initialProviderQuery.isNullOrBlank()) {
                val target = initialProviderQuery.trim()
                val exact = next.providers.firstOrNull {
                    it.id.equals(target, ignoreCase = true) || it.name.equals(target, ignoreCase = true)
                }
                if (exact != null) openProvider = exact.id
            }
        }
    }

    val modelSettings = remember(isZh) { PiSettingsCatalog.settingsIn(G_MODELS_SCREEN) }
    val settingByKey = remember(modelSettings) { modelSettings.associateBy { it.key } }
    val defaultThinkingSetting = settingByKey["defaultThinkingLevel"]
    val budgetsSetting = settingByKey["thinkingBudgets"]
    val cacheWarmingSetting = settingByKey["cacheWarming"]
    val noticeSettings = remember(settingByKey) {
        listOfNotNull(
            settingByKey["notices.cacheMisses"],
            settingByKey["notices.cacheWarming"],
            settingByKey["notices.compactionCosts"],
            settingByKey["notices.reasoningDrops"],
        )
    }
    val extraUsageWarningSetting = settingByKey["warnings.anthropicExtraUsage"]
    val cacheRetentionSetting = settingByKey["app.runtime.cacheRetention"]

    // 在 LazyColumn 外部提升所有 store 读取，避免 Compose Strong Skipping 跳过 item 导致切换卡死
    val persistedEnabledModels = remember(store, freshness, reload) {
        (store.read("enabledModels") as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty()
    }
    val perModelOverrides = remember(store, freshness, reload) {
        (store.read("modelThinkingLevels") as? kotlinx.serialization.json.JsonObject)
            ?.mapNotNull { (k, v) ->
                val lvl = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (lvl != null) k to lvl else null
            }
            ?.toMap()
            .orEmpty()
    }
    val defaultThinkingValue = remember(store, defaultThinkingSetting?.key, freshness, reload) {
        defaultThinkingSetting?.textIn(store, "medium") ?: "medium"
    }
    val budgetsSummary = remember(store, budgetsSetting?.key, freshness, reload, isZh) {
        budgetsSetting?.let { it.display(it.current(store)) }.orEmpty()
    }
    val cacheWarmingStoreMode = remember(store, cacheWarmingSetting?.key, freshness, reload) {
        cacheWarmingSetting?.textIn(store, "idle") ?: "idle"
    }
    val legacyNoticesDefault = remember(store, freshness, reload) {
        (store.read("showCacheMissNotices") as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
    }
    val noticeCheckedMap = remember(store, noticeSettings, legacyNoticesDefault, freshness, reload) {
        noticeSettings.associate { it.key to it.boolIn(store, legacyNoticesDefault) }
    }
    val extraUsageChecked = remember(store, extraUsageWarningSetting?.key, freshness, reload) {
        extraUsageWarningSetting?.boolIn(store, true) ?: true
    }
    val cacheRetentionValue = remember(store, cacheRetentionSetting?.key, freshness, reload) {
        cacheRetentionSetting?.textIn(store, "short") ?: "short"
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val scrolled by remember(listState) {
        androidx.compose.runtime.computedStateOf { listState.canScrollBackward }
    }

    fun triggerCatalogRefresh() {
        if (busy) return
        val h = host() ?: run {
            notice = tr("引擎没在运行：刷新没有执行。", "Engine is not running: refresh did not run.")
            return
        }
        scope.launch {
            busy = true
            runCatching { h.auth.refreshModels() }
                .onSuccess { refresh = refreshSummary(it); onLoadAvailableModels() }
                .onFailure { notice = tr("刷新失败：${it.message}", "Refresh failed: ${it.message}") }
            busy = false
            reload++
        }
    }

    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(
            title = tr("模型与供应商", "Models & Providers"),
            onBack = onBack,
            scrolled = scrolled,
            actions = {
                if (data != null) {
                    if (busy) {
                        Box(
                            modifier = Modifier.size(44.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            PiSpinner(
                                size = 18.dp,
                                strokeWidth = 1.8.dp,
                                color = PiTheme.palette.accent,
                            )
                        }
                    } else {
                        PiTopBarIcon(
                            onClick = ::triggerCatalogRefresh,
                            contentDescription = tr("刷新模型目录", "Refresh model catalog"),
                            icon = PiIcons.Refresh,
                        )
                    }
                }
            },
        )
        val d = data
        if (d == null) {
            if (loaded) {
                PiEmptyState(
                    illustration = PiIllustrationScene.Models,
                    title = tr("引擎未在运行", "Engine Not Running"),
                    body = tr("引擎启动后即可读取与配置全部模型和供应商。", "Start the engine to load and configure models and providers."),
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val shimmer = rememberPiShimmerPhase()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            horizontal = PiSettingsMetrics.pageHorizontal,
                            vertical = PiSpacing.small * 2,
                        ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PiSkeletonCard(
                        rows = 2,
                        phase = shimmer,
                        showLeading = true,
                        leadingRound = true,
                        showTrailing = true,
                    )
                    PiSkeletonCard(
                        rows = 4,
                        phase = shimmer,
                        showLeading = true,
                        showTrailing = true,
                    )
                }
            }
            return@Column
        }

        val customProviders = d.custom?.providers.orEmpty()
        val customIds = customProviders.keys
        val builtinIds = remember(d.providers) { d.providers.filter { it.builtin }.map { it.id }.toSet() }
        val facts = d.facts(customProviders)
        val names = remember(d.providers, facts) { facts.associate { it.id to it.title } }
        val unified = buildUnifiedProviders(
            all = facts,
            query = query,
            filter = filter,
            expanded = showAllProviders,
        )
        val current = d.currentFacts()

        val played = remember { mutableSetOf<Any>() }
        LazyColumn(
            state = listState,
            cacheWindow = remember {
                androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(
                    aheadFraction = 0.5f,
                    behindFraction = 0.2f,
                )
            },
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = PiSpacing.small * 2, bottom = contentPadding.calculateBottomPadding() + PiSpacing.scrollBottom),
            verticalArrangement = Arrangement.spacedBy(PiSpacing.small),
        ) {
            notice?.let { n ->
                item(key = "notice", contentType = "notice") {
                    PiInlineBanner(
                        text = n,
                        tone = PiTheme.palette.warning,
                        icon = PiIcons.Warning,
                        onDismiss = { notice = null },
                        modifier = Modifier
                            .piStagger(index = 0, key = "notice", played = played)
                            .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    )
                }
            }

            refresh?.let { r ->
                item(key = "refresh-banner", contentType = "banner") {
                    val details = r.detail(names)
                    PiInlineBanner(
                        title = r.sentence(names),
                        text = details.joinToString("\n").ifEmpty { tr("模型目录已同步最新列表。", "Model catalog synced.") },
                        tone = if (r.ok) PiTheme.palette.success else PiTheme.palette.warning,
                        icon = if (r.ok) PiIcons.CheckCircle else PiIcons.Warning,
                        onDismiss = { refresh = null },
                        modifier = Modifier
                            .piStagger(index = 1, key = "refresh-banner", played = played)
                            .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    )
                }
            }

            if (runtimeDiagnostics.isNotEmpty()) {
                item(key = "runtime-diagnostics", contentType = "banner") {
                    val palette = PiTheme.palette
                    val hasError = runtimeDiagnostics.any { it.type.equals("error", ignoreCase = true) }
                    val mentionsModelsJson = runtimeDiagnostics.any {
                        it.message.contains("models.json", ignoreCase = true) ||
                            it.path?.contains("models.json", ignoreCase = true) == true
                    }
                    val shown = runtimeDiagnostics.take(4)
                    val overflow = (runtimeDiagnostics.size - shown.size).coerceAtLeast(0)
                    val body = buildString {
                        shown.forEachIndexed { i, diag ->
                            if (i > 0) append('\n')
                            append("• ")
                            append(diag.message)
                        }
                        if (overflow > 0) {
                            append('\n')
                            append(tr("另有 $overflow 条诊断提示", "And $overflow more diagnostic(s)"))
                        }
                    }
                    FormBanner(
                        title = if (hasError) {
                            tr("模型运行时诊断错误", "Model Runtime Errors")
                        } else {
                            tr("模型运行时诊断提示", "Model Runtime Diagnostics")
                        },
                        text = body,
                        tone = if (hasError) palette.error else palette.warning,
                        icon = PiIcons.Warning,
                        actionLabel = if (mentionsModelsJson) tr("编辑 models.json", "Edit models.json") else null,
                        onAction = if (mentionsModelsJson) ({ modelsJsonOpen = true }) else null,
                        onDismiss = onDismissRuntimeDiagnostics,
                        modifier = Modifier
                            .piStagger(index = 2, key = "runtime-diagnostics", played = played)
                            .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    )
                }
            }

            val cardBaseIndex =
                (if (notice != null) 1 else 0) +
                (if (refresh != null) 1 else 0) +
                (if (runtimeDiagnostics.isNotEmpty()) 1 else 0)

            // ---- 1. 当前模型与即时思考等级 ----
            item(key = "current", contentType = "current_model") {
                val palette = PiTheme.palette
                ModelsCard(modifier = Modifier.piStagger(index = cardBaseIndex, key = "current", played = played), accent = current != null) {
                    Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            PiIconTile(
                                icon = PiIcons.Sparkles,
                                size = 40.dp,
                                iconSize = 20.dp,
                                shape = PiShapes.control,
                                tone = if (current != null) palette.accent else null,
                                contentDescription = null,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    if (current != null) tr("当前会话模型", "Current Session Model") else tr("尚未选择模型", "No Model Selected"),
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = if (current != null) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (current != null) {
                                    Text(
                                        current.title,
                                        style = PiType.sectionTitle.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else {
                                    Text(
                                        tr("在下方连接任意供应商后即可选择模型", "Connect any provider below to select a model"),
                                        style = PiTheme.text.meta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (current != null) {
                            val providerDisplay = names[current.provider]?.ifBlank { null } ?: current.provider
                            TagRow(
                                listOf(providerDisplay) +
                                    capabilityTags(current) +
                                    listOfNotNull(priceLabel(current.inputCost, current.outputCost)?.let { "$it /M" }),
                            )
                        }
                        if (d.thinkingLevels.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    tr("当前会话思考深度", "Session Thinking Level"),
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                fun selectSessionThinking(level: String) {
                                    if (d.thinkingLevel == level) return
                                    val h = host() ?: return
                                    val previous = d.thinkingLevel
                                    data = d.copy(thinkingLevel = level)
                                    scope.launch {
                                        runCatching { h.setThinking(level) }
                                            .onSuccess {
                                                onExternalSettingsWrite()
                                                reload++
                                            }
                                            .onFailure { err ->
                                                data = data?.copy(thinkingLevel = previous)
                                                notice = tr("切换思考等级失败：${err.message}", "Failed to switch thinking level: ${err.message}")
                                            }
                                    }
                                }
                                if (d.thinkingLevels.size <= 4) {
                                    McpSegmentedTrack(
                                        options = d.thinkingLevels.map { thinkingLabel(it) },
                                        selectedIndex = d.thinkingLevels.indexOf(d.thinkingLevel).coerceAtLeast(0),
                                        onSelect = { idx -> selectSessionThinking(d.thinkingLevels[idx]) },
                                    )
                                } else {
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        d.thinkingLevels.forEach { level ->
                                            PiChip(
                                                text = thinkingLabel(level),
                                                selected = d.thinkingLevel == level,
                                                onClick = { selectSessionThinking(level) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (d.models.isNotEmpty()) {
                            PiPrimaryButton(
                                label = if (current == null) {
                                    tr("选择模型（${d.models.size} 可用）", "Select Model (${d.models.size} available)")
                                } else {
                                    tr("更换模型（${d.models.size} 可用）", "Switch Model (${d.models.size} available)")
                                },
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { picker = true },
                            )
                        }
                    }
                }
            }

            // ---- 2. 统一供应商（订阅账号 + OAuth 网页授权 + API Key + 云凭证 + 自定义 models.json 整合为一处） ----
            item(key = "providers-header", contentType = "section_header") {
                Column(
                    modifier = Modifier
                        .piStagger(index = 3, key = "providers-header", played = played)
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ModelsSectionLabel(
                        text = if (unified.counts.connected > 0) {
                            tr(
                                "供应商（已连接 ${unified.counts.connected} / ${unified.counts.all}）",
                                "Providers (${unified.counts.connected}/${unified.counts.all} connected)",
                            )
                        } else {
                            tr(
                                "供应商（${unified.counts.all}）",
                                "Providers (${unified.counts.all})",
                            )
                        },
                        trailing = {
                            Row(
                                modifier = Modifier
                                    .piInteractiveSurface(
                                        depth = PiDepth.Flat,
                                        shape = PiShapes.chip,
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                        borderColor = MaterialTheme.colorScheme.outlineVariant,
                                        pressedScale = PiMotion.pressScale,
                                        haptic = PiHaptic.Tick,
                                        onClick = { form = FormRequest(ProviderForm(api = "openai-completions"), isNew = true) },
                                    )
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    PiIcons.Add,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    tr("自定义", "Custom"),
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        },
                    )
                    PiSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = tr("搜索供应商（如 Anthropic、ChatGPT、OpenRouter、DeepSeek…）", "Search providers (Anthropic, ChatGPT, OpenRouter, DeepSeek…)"),
                        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProviderFilter.entries.forEach { f ->
                            val count = unified.counts.countOf(f)
                            if (f == ProviderFilter.All || count > 0 || filter == f) {
                                PiChip(
                                    text = "${f.label} · $count",
                                    selected = filter == f,
                                    onClick = { filter = f },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "providers-card", contentType = "providers_card") {
                val palette = PiTheme.palette
                val canCollapse = filter == ProviderFilter.All && query.isBlank() &&
                    (unified.hiddenCount > 0 || (showAllProviders && unified.totalMatched > buildUnifiedProviders(facts, "", ProviderFilter.All, expanded = false).visible.size))

                ModelsCard(modifier = Modifier.piStagger(index = 4, key = "providers-card", played = played)) {
                    Column {
                        d.custom?.error?.let { e ->
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .piInteractiveSurface(
                                        depth = PiDepth.Flat,
                                        shape = RectangleShape,
                                        containerColor = palette.error.copy(alpha = 0.08f),
                                        borderWidth = 0.dp,
                                        pressedScale = PiMotion.pressScaleSubtle,
                                        haptic = PiHaptic.Click,
                                        onClick = { modelsJsonOpen = true },
                                    
                                    )
                                    .padding(ModelsCardPadding),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    tr("models.json 格式有误（点此修复）", "Invalid models.json (tap to repair)"),
                                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.error,
                                )
                                Text(e, style = PiTheme.text.meta, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            ModelsDivider()
                        }

                        if (unified.visible.isEmpty()) {
                            PiEmptyState(
                                illustration = PiIllustrationScene.Search,
                                title = tr("没有匹配的供应商", "No matching providers"),
                                body = when (filter) {
                                    ProviderFilter.Connected -> tr("当前还没有已连接的供应商。切回「全部」选择任意供应商登录或填入 API Key。", "No providers connected yet. Switch to \"All\" to sign in or paste an API key.")
                                    ProviderFilter.Custom -> tr("还没有自定义供应商。点下方「添加自定义供应商」或「导入 models.json」。", "No custom providers yet. Add one or import models.json below.")
                                    else -> tr("换个关键词，或在下方添加 OpenAI / Anthropic 兼容端点。", "Try another keyword, or add an OpenAI/Anthropic-compatible endpoint below.")
                                },
                                modifier = Modifier.padding(vertical = 20.dp),
                            )
                        } else {
                            unified.visible.forEachIndexed { index, p ->
                                if (index > 0) ModelsDivider(startIndent = 64.dp)
                                ProviderRow(
                                    facts = p,
                                    onClick = {
                                        if (p.customUnregistered) {
                                            val rawJson = customProviders[p.id]
                                            if (rawJson != null) {
                                                form = FormRequest(ProviderForm.from(p.id, rawJson), isNew = false)
                                            }
                                        } else {
                                            openProvider = p.id
                                        }
                                    },
                                )
                            }
                        }

                        if (canCollapse) {
                            ModelsDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .piClickable(
                                        pressedScale = PiMotion.pressScaleSubtle,
                                        haptic = PiHaptic.Click,
                                        onClick = { showAllProviders = !showAllProviders },
                                    )
                                    .padding(horizontal = ModelsCardPadding, vertical = 11.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (showAllProviders) PiIcons.ExpandLess else PiIcons.ExpandMore,
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = if (showAllProviders) {
                                        tr("收起更多未连接供应商", "Show fewer providers")
                                    } else {
                                        tr("展开其余 ${unified.hiddenCount} 个供应商", "Show ${unified.hiddenCount} more providers")
                                    },
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = palette.accent,
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }

                        ModelsDivider()
                        ActionRow(
                            title = tr("添加自定义供应商 / 代理端点", "Add Custom Provider / Proxy"),
                            detail = tr("接入任意 OpenAI / Anthropic 兼容接口，或覆盖内置供应商地址", "Connect any OpenAI/Anthropic-compatible endpoint or override a built-in URL"),
                            icon = PiIcons.Add,
                            onClick = { form = FormRequest(ProviderForm(api = "openai-completions"), isNew = true) },
                        )
                        ModelsDivider(startIndent = 64.dp)
                        ActionRow(
                            title = tr("导入 / 编辑 models.json", "Import / Edit models.json"),
                            detail = tr("选择 .json 文件或粘贴官方 models.json 批量导入自定义端点与模型", "Pick a .json file or paste official models.json to bulk-import endpoints & models"),
                            icon = PiIcons.Code,
                            onClick = { modelsJsonOpen = true },
                        )
                    }
                }
            }

            // ---- 2.5 辅助能力模型（官方 image / classifier，仅在有可用模型时出现，默认折叠且只读） ----
            if (d.imageModels.isNotEmpty() || d.classifierModels.isNotEmpty()) {
                item(key = "l:aux-models", contentType = "section_label") {
                    ModelsSectionLabel(
                        tr("辅助能力模型", "Auxiliary Models"),
                        Modifier
                            .piStagger(index = 4, key = "l:aux-models", played = played)
                            .padding(top = 10.dp),
                    )
                }
                item(key = "c:aux-models", contentType = "aux_models_card") {
                    var auxExpanded by rememberSaveable { mutableStateOf(false) }
                    val palette = PiTheme.palette
                    val totalAux = d.imageModels.size + d.classifierModels.size
                    val summaryMeta = buildList {
                        if (d.imageModels.isNotEmpty()) add(tr("生图 ${d.imageModels.size}", "${d.imageModels.size} image"))
                        if (d.classifierModels.isNotEmpty()) add(tr("决策 ${d.classifierModels.size}", "${d.classifierModels.size} classifier"))
                        add(tr("供 codemode 与扩展调用，不进入 /model", "Used by codemode & extensions, not /model"))
                    }
                    ModelsCard(
                        accent = auxExpanded,
                        modifier = Modifier.piStagger(index = 4, key = "c:aux-models", played = played),
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .piClickable(
                                        pressedScale = PiMotion.pressScaleSubtle,
                                        haptic = PiHaptic.Click,
                                        onClick = { auxExpanded = !auxExpanded },
                                    )
                                    .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            tr("生图与决策模型", "Image & Classifier Models"),
                                            style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        TagPill(tr("$totalAux 个可用", "$totalAux ready"), tone = palette.accent)
                                    }
                                    TagRow(tags = summaryMeta)
                                }
                                Icon(
                                    imageVector = if (auxExpanded) PiIcons.ExpandLess else PiIcons.ExpandMore,
                                    contentDescription = null,
                                    tint = if (auxExpanded) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            if (auxExpanded) {
                                if (d.imageModels.isNotEmpty()) {
                                    ModelsDivider()
                                    Text(
                                        tr("生图模型（${d.imageModels.size}）", "Image Models (${d.imageModels.size})"),
                                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            start = ModelsCardPadding,
                                            end = ModelsCardPadding,
                                            top = 10.dp,
                                            bottom = 4.dp,
                                        ),
                                    )
                                    d.imageModels.forEachIndexed { idx, m ->
                                        if (idx > 0) ModelsDivider(startIndent = ModelsCardPadding)
                                        val pName = m.provider?.let { names[it] ?: it }
                                        ModelRow(
                                            model = m.facts(),
                                            current = false,
                                            selected = false,
                                            onClick = null,
                                            showProvider = pName,
                                        )
                                    }
                                }
                                if (d.classifierModels.isNotEmpty()) {
                                    ModelsDivider()
                                    Text(
                                        tr("决策模型（${d.classifierModels.size}）", "Classifier Models (${d.classifierModels.size})"),
                                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            start = ModelsCardPadding,
                                            end = ModelsCardPadding,
                                            top = 10.dp,
                                            bottom = 4.dp,
                                        ),
                                    )
                                    d.classifierModels.forEachIndexed { idx, m ->
                                        if (idx > 0) ModelsDivider(startIndent = ModelsCardPadding)
                                        val pName = m.provider?.let { names[it] ?: it }
                                        ModelRow(
                                            model = m.facts(),
                                            current = false,
                                            selected = false,
                                            onClick = null,
                                            showProvider = pName,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ---- 3. 推理、作用域与缓存（100% 对齐 Pi 1.6.1 SDK） ----
            item(key = "l:reasoning", contentType = "section_label") {
                ModelsSectionLabel(
                    tr("推理、作用域与缓存", "Reasoning, Scoped Models & Caching"),
                    Modifier
                        .piStagger(index = 5, key = "l:reasoning", played = played)
                        .padding(top = 10.dp),
                )
            }
            item(key = "c:reasoning", contentType = "reasoning_card") {
                var noticesExpanded by rememberSaveable { mutableStateOf(false) }

                ModelsCard(modifier = Modifier.piStagger(index = 6, key = "c:reasoning", played = played)) {
                    Column {
                        val scopedSummary = when {
                            d.scoped.isNotEmpty() -> tr("当前会话 ${d.scoped.size} 个模型", "${d.scoped.size} in current session") +
                                if (persistedEnabledModels.isNotEmpty()) tr(" · 默认规则 ${persistedEnabledModels.size} 项", " · ${persistedEnabledModels.size} default rules") else ""
                            persistedEnabledModels.isNotEmpty() -> tr("默认规则 ${persistedEnabledModels.size} 项（新会话生效）", "${persistedEnabledModels.size} default rules (for new sessions)")
                            else -> tr("未限制（循环全部可用模型）", "Unrestricted (cycles all available models)")
                        }
                        PiSettingsEntryRow(
                            title = tr("作用域与循环模型", "Scoped & Cycling Models"),
                            supporting = scopedSummary,
                            onClick = { onLoadAvailableModels(); pickingScoped = true },
                        )

                        defaultThinkingSetting?.let { setting ->
                            ModelsDivider()
                            val defaultLevels = remember { listOf("off", "minimal", "low", "medium", "high", "xhigh", "max") }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        setting.title,
                                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        setting.description,
                                        style = PiTheme.text.meta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    defaultLevels.forEach { lvl ->
                                        PiChip(
                                            text = thinkingLabel(lvl),
                                            selected = defaultThinkingValue == lvl,
                                            onClick = {
                                                if (defaultThinkingValue == lvl) return@PiChip
                                                val h = host()
                                                if (h != null) {
                                                    scope.launch {
                                                        runCatching { h.setDefaultThinkingLevel(lvl) }
                                                            .onSuccess {
                                                                onExternalSettingsWrite()
                                                                reload++
                                                            }
                                                            .onFailure {
                                                                notice = tr("设置默认思考等级失败：${it.message}", "Failed to set default thinking level: ${it.message}")
                                                            }
                                                    }
                                                } else {
                                                    store.write(setting.key, JsonPrimitive(lvl))
                                                    onSettingWritten(setting.key)
                                                    reload++
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        ModelsDivider()
                        PiSettingsEntryRow(
                            title = tr("逐模型思考等级", "Per-Model Thinking Level"),
                            supporting = if (perModelOverrides.isEmpty()) {
                                tr("未覆盖 · 按模型真实支持的档位覆盖新会话默认等级", "No overrides · Set per-model default thinking level for new sessions")
                            } else {
                                tr("已单独覆盖 ${perModelOverrides.size} 个模型 · 点击管理", "${perModelOverrides.size} models overridden · Tap to manage")
                            },
                            onClick = { onLoadAvailableModels(); pickingModelThinking = true },
                        )

                        budgetsSetting?.let { setting ->
                            ModelsDivider()
                            PiSettingsEntryRow(
                                title = setting.title,
                                supporting = "$budgetsSummary · ${setting.description}",
                                onClick = { editingSetting = setting },
                            )
                        }

                        if (d.cache != null || cacheWarmingSetting != null) {
                            ModelsDivider()
                            val activeCacheMode = d.cache?.mode ?: cacheWarmingStoreMode
                            val cacheStatusLine = d.cache?.let { c ->
                                listOfNotNull(
                                    c.state?.let { tr("状态：$it", "State: $it") },
                                    c.reason,
                                    c.nextWarmAt?.let { tr("下次预热 $it", "Next warm $it") },
                                ).joinToString(" · ")
                            }.orEmpty()
                            Column {
                                PiInlineSegmentRow(
                                    title = cacheWarmingSetting?.title ?: tr("实时缓存预热", "Prompt Cache Warming"),
                                    description = cacheWarmingSetting?.description ?: tr("在流式回复或空闲时自动保活服务端提示缓存", "Keep server prompt cache warm during streaming or idle periods"),
                                    options = listOf(
                                        "off" to tr("关闭", "Off"),
                                        "streaming" to tr("仅流式", "Streaming"),
                                        "idle" to tr("含空闲", "Idle"),
                                    ),
                                    selected = activeCacheMode,
                                    onSelect = { next ->
                                        val h = host()
                                        if (d.cache != null && h != null) {
                                            scope.launch {
                                                runCatching { h.advanced.setCacheMode(next) }
                                                    .onSuccess {
                                                        onExternalSettingsWrite()
                                                        reload++
                                                    }
                                                    .onFailure {
                                                        notice = tr("设置缓存预热失败：${it.message}", "Failed to set cache warming: ${it.message}")
                                                    }
                                            }
                                        } else if (cacheWarmingSetting != null) {
                                            store.write(cacheWarmingSetting.key, JsonPrimitive(next))
                                            onSettingWritten(cacheWarmingSetting.key)
                                            reload++
                                        }
                                    },
                                )
                                if (cacheStatusLine.isNotEmpty()) {
                                    Text(
                                        text = cacheStatusLine,
                                        style = PiTheme.text.meta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = ModelsCardPadding, end = ModelsCardPadding, bottom = 12.dp),
                                    )
                                }
                            }
                        }

                        if (noticeSettings.isNotEmpty()) {
                            ModelsDivider()
                            val enabledCount = noticeSettings.count { noticeCheckedMap[it.key] == true }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .piClickable(
                                        pressedScale = PiMotion.pressScaleSubtle,
                                        haptic = PiHaptic.Click,
                                        onClick = { noticesExpanded = !noticesExpanded },
                                    )
                                    .padding(horizontal = ModelsCardPadding, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        tr("对话诊断提示", "Transcript Notices"),
                                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        tr(
                                            "已开启 $enabledCount / ${noticeSettings.size} 项（缓存未命中、预热、压缩计费、推理丢弃）",
                                            "$enabledCount of ${noticeSettings.size} enabled (cache misses, warming, compaction, reasoning)",
                                        ),
                                        style = PiTheme.text.meta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(
                                    imageVector = if (noticesExpanded) PiIcons.ExpandLess else PiIcons.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            if (noticesExpanded) {
                                noticeSettings.forEach { setting ->
                                    ModelsDivider()
                                    val checked = noticeCheckedMap[setting.key] == true
                                    PiSettingsToggleRow(
                                        title = setting.title,
                                        supporting = setting.description,
                                        checked = checked,
                                        onCheckedChange = { on ->
                                            val h = host()
                                            val shortKey = setting.key.removePrefix("notices.")
                                            if (h != null && shortKey != setting.key) {
                                                scope.launch {
                                                    runCatching { h.setNotice(shortKey, on) }
                                                        .onSuccess {
                                                            onExternalSettingsWrite()
                                                            reload++
                                                        }
                                                        .onFailure {
                                                            notice = tr("更新诊断提示失败：${it.message}", "Failed to update notice: ${it.message}")
                                                        }
                                                }
                                            } else {
                                                store.write(setting.key, JsonPrimitive(on))
                                                onSettingWritten(setting.key)
                                                reload++
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        extraUsageWarningSetting?.let { setting ->
                            ModelsDivider()
                            PiSettingsToggleRow(
                                title = setting.title,
                                supporting = setting.description,
                                checked = extraUsageChecked,
                                onCheckedChange = { on ->
                                    store.write(setting.key, JsonPrimitive(on))
                                    onSettingWritten(setting.key)
                                    reload++
                                },
                            )
                        }

                        cacheRetentionSetting?.let { setting ->
                            ModelsDivider()
                            PiInlineSegmentRow(
                                title = setting.title,
                                description = setting.description,
                                options = listOf(
                                    "short" to tr("短期（~5 分钟）", "Short (~5 min)"),
                                    "long" to tr("长期（~1 小时）", "Long (~1 hr)"),
                                ),
                                selected = cacheRetentionValue,
                                effective = setting.effective,
                                onExplainEffect = {
                                    notice = tr("提示缓存保留时长已保存，重启引擎后生效。", "Prompt cache retention saved; takes effect after restarting the engine.")
                                },
                                onSelect = { next ->
                                    store.write(setting.key, JsonPrimitive(next))
                                    onSettingWritten(setting.key)
                                    reload++
                                },
                            )
                        }
                    }
                }
            }
        }

        openProvider?.let { id ->
            val p = d.providers.firstOrNull { it.id == id }
            if (p == null) openProvider = null else ProviderSheet(
                host = host,
                provider = p,
                facts = facts.first { it.id == id },
                available = d.models.filter { it.provider == p.id },
                current = d.current,
                custom = customProviders[p.id],
                onChanged = { onExternalSettingsWrite(); reload++; onLoadAvailableModels() },
                onDismiss = { openProvider = null; reload++ },
                onEditCustom = { json -> openProvider = null; form = FormRequest(ProviderForm.from(p.id, json), isNew = false) },
                onOverrideBuiltin = {
                    openProvider = null
                    form = FormRequest(ProviderForm(id = p.id, name = ""), isNew = true)
                },
            )
        }

        if (picker) {
            ModelPickerSheet(
                host = host,
                models = d.models.map { it.facts() },
                providerNames = names,
                current = d.current,
                onDismiss = { picker = false },
                onSwitched = { msg -> notice = msg; onExternalSettingsWrite(); reload++ },
            )
        }

        form?.let { req ->
            val providerHints = remember(d.providers, d.models, d.allCatalog) {
                d.providers.associate { p ->
                    val sampleModel = d.models.firstOrNull { it.provider == p.id }
                        ?: d.allCatalog.firstOrNull { it.provider == p.id }
                    p.id to BuiltinProviderHint(
                        defaultBaseUrl = sampleModel?.baseUrl?.takeIf { it.isNotBlank() },
                        defaultApi = sampleModel?.api?.takeIf { it.isNotBlank() },
                        externalAuthConfigured = p.configured,
                        externalAuthSource = p.statusSource,
                    )
                }
            }
            ProviderFormSheet(
                initial = req.form,
                isNew = req.isNew,
                customIds = customIds,
                knownIds = builtinIds,
                providerHints = providerHints,
                host = host,
                onDismiss = { form = null },
                onDone = { form = null; reload++; onLoadAvailableModels() },
            )
        }

        if (modelsJsonOpen) {
            ModelsJsonImportSheet(
                host = host,
                existingProviders = customProviders,
                corruptError = d.custom?.error,
                onDismiss = { modelsJsonOpen = false },
                onSaved = { msg ->
                    notice = msg
                    reload++
                    onLoadAvailableModels()
                },
            )
        }

        editingSetting?.let { target ->
            PiSettingEditorSheet(
                setting = target,
                store = store,
                onDismiss = { editingSetting = null },
                onWritten = { written ->
                    onSettingWritten(written.key)
                    editingSetting = null
                    reload++
                },
            )
        }

        if (pickingScoped) {
            val pool = d.models.ifEmpty { availableModels }
            val persisted = (store.read("enabledModels") as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                .orEmpty()
            ScopedModelsSheet(
                host = host,
                models = pool,
                providerNames = names,
                initialScoped = d.scoped,
                persistedPatterns = persisted,
                onDismiss = { pickingScoped = false },
                onApplied = { msg ->
                    notice = msg
                    onExternalSettingsWrite()
                    reload++
                },
            )
        }

        if (pickingModelThinking) {
            val pool = d.models.ifEmpty { availableModels }
            val overrides = (store.read("modelThinkingLevels") as? kotlinx.serialization.json.JsonObject)
                ?.mapNotNull { (k, v) ->
                    val lvl = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (lvl != null) k to lvl else null
                }
                ?.toMap()
                .orEmpty()
            val defaultLvl = (store.read("defaultThinkingLevel") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "medium"
            ModelThinkingLevelsSheet(
                host = host,
                models = pool,
                providerNames = names,
                overrides = overrides,
                defaultLevel = defaultLvl,
                onDismiss = { pickingModelThinking = false },
                onChanged = { msg ->
                    notice = msg
                    onExternalSettingsWrite()
                    reload++
                },
            )
        }
    }
}

private fun thinkingLabel(level: String): String = app.pi.ui.chat.thinkingLabelOf(level)

private class FormRequest(val form: ProviderForm, val isNew: Boolean)

private data class Data(
    val providers: List<HostAuth.Provider>,
    val models: List<PiResponses.ModelInfo>,
    val allCatalog: List<PiResponses.ModelInfo>,
    val imageModels: List<PiResponses.ModelInfo> = emptyList(),
    val classifierModels: List<PiResponses.ModelInfo> = emptyList(),
    val custom: HostAdvanced.ModelsConfig?,
    val current: Pair<String, String>?,
    val thinkingLevel: String,
    val thinkingLevels: List<String>,
    val scoped: List<HostAdvanced.ModelRef>,
    val cache: HostAdvanced.CacheStatus?,
) {
    fun facts(customMap: Map<String, JsonObject>): List<ProviderFacts> {
        val activeProviderId = current?.first
        val runtimeIds = HashSet<String>(providers.size)
        val fromRuntime = providers.map { p ->
            runtimeIds += p.id
            val customJson = customMap[p.id]
            val isCustom = customJson != null || !p.builtin
            ProviderFacts(
                id = p.id,
                name = p.name,
                configured = p.configured,
                usingOAuth = p.usingOAuth,
                usingSubscription = p.usingSubscription,
                source = p.statusSource,
                offersSubscription = p.isSubscription,
                modelCount = models.count { it.provider == p.id } +
                    imageModels.count { it.provider == p.id } +
                    classifierModels.count { it.provider == p.id },
                custom = isCustom,
                offersWebLogin = p.isWebLogin,
                offersApiKey = p.supportsApiKeyInput,
                hasAmbientAuth = p.hasAmbientApiKey,
                overridesBuiltin = customJson != null && p.builtin,
                customBaseUrl = (customJson?.get("baseUrl") as? JsonPrimitive)?.takeIf { it.isString }?.content,
                isActiveProvider = activeProviderId != null && activeProviderId == p.id,
            )
        }
        val unregisteredCustom = customMap.entries
            .filter { (id, _) -> id !in runtimeIds }
            .map { (id, json) ->
                val customName = (json["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                val baseUrl = (json["baseUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ProviderFacts(
                    id = id,
                    name = customName ?: id,
                    configured = false,
                    usingOAuth = false,
                    usingSubscription = false,
                    source = null,
                    offersSubscription = false,
                    modelCount = 0,
                    custom = true,
                    overridesBuiltin = false,
                    customBaseUrl = baseUrl,
                    isActiveProvider = activeProviderId == id,
                    customUnregistered = true,
                )
            }
        return fromRuntime + unregisteredCustom
    }

    fun currentFacts(): ModelFacts? = current?.let { (p, id) ->
        models.firstOrNull { it.provider == p && it.id == id }?.facts()
            ?: ModelFacts(p, id, id, false, false, null, null, null)
    }
}

internal fun PiResponses.ModelInfo.facts() = ModelFacts(
    provider = provider.orEmpty(),
    id = id,
    name = name,
    reasoning = reasoning,
    images = acceptsImages,
    contextWindow = contextWindow,
    inputCost = inputCost,
    outputCost = outputCost,
    label = label,
    rank = rank,
    type = type,
    api = api,
    output = output,
    imageOutputCost = imageOutputCost,
    available = available,
)

@Composable
private fun ActionRow(
    title: String,
    detail: String,
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    enabled: Boolean = true,
) {
    val fg = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .piClickable(
                enabled = enabled,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            PiIconTile(
                icon = icon,
                size = 38.dp,
                iconSize = 18.dp,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentDescription = null,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium), color = fg)
            Text(detail, style = PiTheme.text.meta, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            PiIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}
