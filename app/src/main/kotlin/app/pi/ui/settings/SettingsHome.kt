package app.pi.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.ui.PiTopBar
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiEmptyState
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.components.PiSectionHeader
import app.pi.ui.components.PiType
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.LocalPiSharedScope
import app.pi.ui.theme.PiSharedKeys
import app.pi.ui.theme.piSharedBounds
import app.pi.ui.theme.piStagger
import app.pi.update.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import app.pi.ui.components.PiSearchField

/**
 * 设置首页：1 张焦点卡（模型与供应商）+ 4 个清晰视觉分组，所有高频入口直达（无嵌套「其他」中间页）。
 *
 * 构图是三档留白而不是一档：搜索框与焦点卡各自向下多留一个 blockGap，分组之间一个 unit，
 * 分组标题到自己的卡只留一个 gutter —— 之前十张卡共用一个 18dp，读起来是一整叠。
 */
@Composable
fun SettingsHome(
    store: PiSettingsStore,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpenGroup: (String) -> Unit,
    onOpenKey: ((String) -> Unit)? = null,
    onOpenModels: (() -> Unit)? = null,
    activeModelLabel: String? = null,
    freshness: Int = 0,
    onOpenRuntime: (() -> Unit)? = null,
    runtimeSummary: String? = null,
    onOpenMcp: (() -> Unit)? = null,
    onOpenUpdate: (() -> Unit)? = null,
    updateOutcome: AppUpdater.CheckOutcome? = null,
    onOpenDeviceCapabilities: (() -> Unit)? = null,
    onOpenLicenses: (() -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val customHits = remember(q, PiLocale.isZh) {
        if (q.isEmpty()) emptyList() else buildCustomSearchEntries().filter { entry ->
            entry.title.contains(q, ignoreCase = true) ||
                entry.subtitle.contains(q, ignoreCase = true) ||
                entry.keywords.contains(q, ignoreCase = true)
        }
    }
    val settingHits = remember(q, PiLocale.isZh) {
        if (q.isEmpty()) emptyList() else PiSettingsCatalog.settings.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.description.contains(q, ignoreCase = true) ||
                it.key.contains(q, ignoreCase = true)
        }.take(40)
    }
    val palette = PiTheme.palette
    val context = LocalContext.current
    val capStore = remember(context) { app.pi.bridge.DeviceCapabilityStore.get(context) }
    val capVersion by capStore.version.collectAsStateWithLifecycle()
    var capStates by remember { mutableStateOf<List<app.pi.bridge.DeviceCapabilityState>>(emptyList()) }
    LaunchedEffect(capStore, capVersion, freshness) {
        capStates = withContext(Dispatchers.IO) { capStore.states() }
    }
    val capUsable = capStates.count { it.usable }
    val capSupporting = if (capStates.isEmpty() || capUsable == 0) {
        tr("未启用（0 Token 占用）· 相册素材、硬件视频剪辑与 GPU 渲染", "Disabled (0 Token) · MediaStore, Media3 video & GPU render")
    } else {
        tr("$capUsable/${capStates.size} 组就绪 · 相册素材、硬件视频剪辑与 GPU 渲染", "$capUsable/${capStates.size} active · MediaStore, Media3 video & GPU render")
    }

    val heroModelStatus = remember(store, activeModelLabel, freshness, PiLocale.isZh) {
        resolveHomeModelStatus(store, activeModelLabel)
    }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val played = remember { mutableSetOf<Any>() }
    val scrolled by remember(listState) {
        androidx.compose.runtime.computedStateOf { listState.canScrollBackward }
    }
    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(title = tr("设置", "Settings"), onBack = onBack, scrolled = scrolled)
        LazyColumn(
            state = listState,
            cacheWindow = remember {
                androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(
                    aheadFraction = 0.4f,
                    behindFraction = 0.2f,
                )
            },
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = PiSpacing.inline,
                bottom = contentPadding.calculateBottomPadding() + PiSpacing.scrollBottom,
            ),
            // Three tiers of breathing room, not one: the search field and the hero
            // are separated from the groups below them by an extra block gap, the
            // groups themselves sit a unit apart, and each label hugs its own card.
            // A single uniform gap is what made ten cards read as one stack.
            verticalArrangement = Arrangement.spacedBy(PiSpacing.unit),
        ) {
            item(key = "search", contentType = "search") {
                PiSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("搜索设置、功能、MCP 或键名", "Search settings, features, MCP, or key"),
                    modifier = Modifier
                        .piStagger(index = 0, key = "search", played = played)
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                        .padding(bottom = PiSpacing.blockGap),
                )
            }
            if (q.isNotEmpty()) {
                if (customHits.isEmpty() && settingHits.isEmpty()) {
                    item(key = "no-hits", contentType = "empty") {
                        PiEmptyState(
                            illustration = PiIllustrationScene.Search,
                            title = tr("没有匹配的设置", "No matching settings"),
                            body = tr("换个词，或清空搜索看分组。", "Try another term, or clear search to browse groups."),
                            modifier = Modifier
                                .piStagger(index = 1, key = "no-hits", played = played)
                                .padding(top = 24.dp),
                        )
                    }
                } else {
                    item(key = "hits", contentType = "hits") {
                        app.pi.ui.components.PiCardGroup(
                            modifier = Modifier
                                .piStagger(index = 1, key = "hits", played = played)
                                .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                        ) {
                            customHits.forEach { hit ->
                                item(key = "custom:${hit.routeKey}", contentPadding = PaddingValues(0.dp)) {
                                    PiSettingsEntryRow(
                                        title = hit.title,
                                        supporting = hit.subtitle,
                                        onClick = { onOpenKey?.invoke(hit.routeKey) },
                                    )
                                }
                            }
                            settingHits.forEach { hit ->
                                item(key = "setting:${hit.key}", contentPadding = PaddingValues(0.dp)) {
                                    PiSettingsEntryRow(
                                        title = hit.title,
                                        supporting = PiSettingsCatalog.groupTitle(hit.group) + " · " + hit.description,
                                        onClick = {
                                            if (onOpenKey != null) {
                                                onOpenKey(hit.key)
                                            } else if (hit.group == G_MODELS_SCREEN && onOpenModels != null) {
                                                onOpenModels()
                                            } else {
                                                onOpenGroup(hit.group)
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                return@LazyColumn
            }

            fun groupSection(
                sectionKey: String,
                label: String,
                ids: List<String>,
                lead: List<HomeEntry> = emptyList(),
                tint: androidx.compose.ui.graphics.Color = palette.accent,
                index: Int,
            ) {
                val groups = ids.mapNotNull { id -> PiSettingsCatalog.groups.firstOrNull { it.id == id } }
                if (groups.isEmpty() && lead.isEmpty()) return
                item(key = "section:$sectionKey", contentType = "section") {
                    Column(
                        modifier = Modifier.piStagger(index = index, key = "section:$sectionKey", played = played),
                        verticalArrangement = Arrangement.spacedBy(PiSpacing.gutter),
                    ) {
                        HomeSectionLabel(label)
                        app.pi.ui.components.PiCardGroup(
                            modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                        ) {
                            lead.forEach { entry ->
                                item(key = "lead:${entry.title}", contentPadding = PaddingValues(0.dp)) {
                                    PiSettingsEntryRow(
                                        title = entry.title,
                                        supporting = entry.supporting,
                                        onClick = entry.onClick,
                                        leadingIcon = entry.icon,
                                        leadingTint = entry.tint,
                                        titleModifier = settingsSharedTitleModifier(entry.sharedRouteKey),
                                    )
                                }
                            }
                            groups.forEach { group ->
                                item(key = "group:${group.id}", contentPadding = PaddingValues(0.dp)) {
                                    GroupEntry(group, store, freshness, tint) { onOpenGroup(group.id) }
                                }
                            }
                        }
                    }
                }
            }

            // 首页焦点卡：实时呈现当前会话/默认模型与思考等级，直达供应商与模型配置。
            val modelsEntry = onOpenModels?.let {
                HomeEntry(
                    tr("模型与供应商", "Models & Providers"),
                    tr("订阅登录、API Key、自定义模型、思考等级与缓存", "Subscriptions, API keys, custom models, thinking level, and caching"),
                    PiIcons.Sparkles,
                    palette.accent,
                    it,
                    sharedRouteKey = "models",
                )
            }
            if (modelsEntry != null) {
                item(key = "hero:models", contentType = "hero") {
                    HomeHeroCard(
                        entry = modelsEntry,
                        status = heroModelStatus,
                        modifier = Modifier
                            .piStagger(index = 1, key = "hero:models", played = played)
                            .padding(bottom = PiSpacing.blockGap),
                    )
                }
            }

            groupSection(
                sectionKey = "ext-tools",
                label = tr("扩展、MCP 与工具", "Extensions, MCP & Tools"),
                ids = listOf("resources", "tools"),
                lead = listOfNotNull(
                    onOpenMcp?.let {
                        HomeEntry(
                            tr("MCP 服务器", "MCP Servers"),
                            tr("接入外部工具服务器：连接检测、OAuth 登录、暴露方式", "External tool servers: health checks, OAuth login, tool exposure"),
                            PiIcons.Extension,
                            palette.mdLink,
                            it,
                            sharedRouteKey = "mcp",
                        )
                    },
                ),
                tint = palette.success,
                index = 2,
            )
            groupSection("chat-prompts", tr("对话与外观", "Chat & Appearance"), listOf("prompts", "messages", "compaction", "retry", "appearance"), tint = palette.mdLink, index = 3)

            item(key = "section:system", contentType = "section") {
                val currentVer = remember(context) { AppUpdater.installedVersionName(context) }
                val hasNew = updateOutcome?.hasUpdate == true
                val newVer = updateOutcome?.latest?.version
                Column(
                    modifier = Modifier.piStagger(index = 4, key = "section:system", played = played),
                    verticalArrangement = Arrangement.spacedBy(PiSpacing.gutter),
                ) {
                    HomeSectionLabel(tr("系统与工具", "System & Tools"))
                    app.pi.ui.components.PiCardGroup(
                        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    ) {
                        if (onOpenRuntime != null) {
                            item(key = "sys:runtime", contentPadding = PaddingValues(0.dp)) {
                                PiSettingsEntryRow(
                                    title = tr("引擎与运行环境", "Engine & Runtime"),
                                    supporting = runtimeSummary ?: tr(
                                        "Ubuntu 24.04 / Termux 双系统、容器引擎、环境自检与诊断报告",
                                        "Ubuntu 24.04 / Termux dual-system, container engines, self-check & diagnostics",
                                    ),
                                    onClick = onOpenRuntime,
                                    leadingIcon = PiIcons.Memory,
                                    leadingTint = palette.accent,
                                    titleModifier = settingsSharedTitleModifier("runtime"),
                                )
                            }
                        }
                        if (onOpenDeviceCapabilities != null) {
                            item(key = "sys:device", contentPadding = PaddingValues(0.dp)) {
                                PiSettingsEntryRow(
                                    title = tr("设备能力", "Device Capabilities"),
                                    supporting = capSupporting,
                                    onClick = onOpenDeviceCapabilities,
                                    leadingIcon = PiIcons.Phone,
                                    leadingTint = palette.success,
                                    titleModifier = settingsSharedTitleModifier("device"),
                                    trailingBadge = if (capUsable > 0) {
                                        { PiSettingsBadge(label = "$capUsable/${capStates.size}", tone = palette.success) }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                        if (onOpenUpdate != null) {
                            item(key = "sys:update", contentPadding = PaddingValues(0.dp)) {
                                PiSettingsEntryRow(
                                    title = tr("应用更新", "App Update"),
                                    supporting = if (hasNew && !newVer.isNullOrBlank()) {
                                        if (updateOutcome?.matchedAsset != null) {
                                            tr("发现新版本 v$newVer（当前 v$currentVer）· 点击下载安装", "New version v$newVer available (current v$currentVer) · Tap to update")
                                        } else {
                                            tr("发现新版本 v$newVer（当前 v$currentVer）· 点击查看发布说明", "New version v$newVer available (current v$currentVer) · Tap to view release")
                                        }
                                    } else {
                                        tr("当前版本 v$currentVer · 检查并原地覆盖安装新版", "Current v$currentVer · Check & install updates in-app")
                                    },
                                    onClick = onOpenUpdate,
                                    leadingIcon = PiIcons.SystemUpdate,
                                    leadingTint = if (hasNew) palette.success else palette.borderAccent,
                                    trailingBadge = if (hasNew && !newVer.isNullOrBlank()) {
                                        { PiSettingsBadge(label = "v$newVer", tone = palette.success) }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                        if (onOpenLicenses != null) {
                            item(key = "sys:licenses", contentPadding = PaddingValues(0.dp)) {
                                PiSettingsEntryRow(
                                    title = tr("开源许可", "Open Source Licenses"),
                                    supporting = tr("查看第三方依赖与开源协议声明", "View third-party dependencies and license notices"),
                                    onClick = onOpenLicenses,
                                    leadingIcon = PiIcons.Info,
                                    leadingTint = palette.muted,
                                    titleModifier = settingsSharedTitleModifier("licenses"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private class CustomSearchEntry(
    val routeKey: String,
    val title: String,
    val subtitle: String,
    val keywords: String,
)

private fun buildCustomSearchEntries(): List<CustomSearchEntry> = listOf(
    CustomSearchEntry(
        routeKey = "hub:models",
        title = tr("模型与供应商", "Models & Providers"),
        subtitle = tr("订阅登录（OAuth）、API Key、自定义供应商、缓存", "OAuth subscriptions, API keys, custom providers, caching"),
        keywords = "model provider oauth api key login defaultModel defaultProvider custom models.json auth",
    ),
    CustomSearchEntry(
        routeKey = "hub:mcp",
        title = tr("MCP 服务器", "MCP Servers"),
        subtitle = tr("配置外部 MCP 工具服务器与 OAuth 登录", "Configure external MCP servers and OAuth login"),
        keywords = "mcp server json oauth tool stdio http sse",
    ),
    CustomSearchEntry(
        routeKey = "hub:resources",
        title = tr("扩展与资源", "Extensions & Resources"),
        subtitle = tr("管理扩展、技能、提示模板、主题与 npm 包", "Manage extensions, skills, prompt templates, themes, and packages"),
        keywords = "extension skill prompt theme package npm trust project defaultProjectTrust 项目信任 resources",
    ),
    CustomSearchEntry(
        routeKey = "theme",
        title = tr("主题工坊与大师预设", "Theme Studio & Master Presets"),
        subtitle = tr("12 套差异化大师深/浅配色（Claude / Solarized / Vesper / Kanagawa 等）与 OKHSL 调色", "12 distinct dark/light master presets (Claude, Solarized, Vesper, Kanagawa, etc.) & OKHSL tuner"),
        keywords = "theme studio palette color preset claude solarized vesper flexoki kanagawa nord rose pine catppuccin tokyo night gruvbox everforest okhsl 主题 工坊 调色 配色 预设",
    ),
    CustomSearchEntry(
        routeKey = "hub:tools",
        title = tr("默认工具与工具开关", "Tools & Default Tools"),
        subtitle = tr("实时启停内置/扩展工具，写入 defaultTools", "Toggle active tools live and save defaultTools"),
        keywords = "defaultTools bash read edit write grep find ls codemode shell",
    ),
    CustomSearchEntry(
        routeKey = "hub:runtime",
        title = tr("引擎与运行环境", "Engine & Runtime"),
        subtitle = tr("Ubuntu / Termux 双系统、容器引擎、环境自检与诊断报告", "Ubuntu / Termux dual-system, container engines, self-check & diagnostics"),
        keywords = "ubuntu termux bionic chroot root proot proroot tawcroot runtime engine diagnostics report 双系统 容器 引擎 诊断 自检 维护",
    ),
    CustomSearchEntry(
        routeKey = "hub:update",
        title = tr("应用更新", "App Update"),
        subtitle = tr("检查 GitHub 最新版本并在应用内下载覆盖安装", "Check GitHub releases and download/install updates in-app"),
        keywords = "update upgrade version apk release github 更新 升级 版本 下载 安装",
    ),
    CustomSearchEntry(
        routeKey = "hub:device",
        title = tr("设备能力", "Device Capabilities"),
        subtitle = tr("相册媒体库、Media3 视频剪辑、GPU/WebView 渲染、Shizuku Shell", "MediaStore library, Media3 video editing, GPU/WebView render, Shizuku shell"),
        keywords = "device capability media library media3 video gpu agsl webview browser shizuku shell bridge permission",
    ),
    CustomSearchEntry(
        routeKey = "hub:terminal",
        title = tr("内置终端", "Built-in Terminal"),
        subtitle = tr("打开容器全屏 Shell 终端", "Open the full-screen guest shell terminal"),
        keywords = "terminal shell pty bash console",
    ),
    CustomSearchEntry(
        routeKey = "hub:licenses",
        title = tr("开源许可", "Open Source Licenses"),
        subtitle = tr("查看第三方组件与协议声明", "View third-party dependency license notices"),
        keywords = "license apache mit gpl notice third party",
    ),
)

private class HomeEntry(
    val title: String,
    val supporting: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: androidx.compose.ui.graphics.Color,
    val onClick: () -> Unit,
    val sharedRouteKey: String? = null,
)

@Composable
private fun settingsSharedTitleModifier(routeKey: String?): Modifier {
    val sharedScope = LocalPiSharedScope.current
    if (sharedScope == null || routeKey == null) return Modifier
    return with(sharedScope.shared) {
        piSharedBounds(PiSharedKeys.settingsRow(routeKey), sharedScope.visibility)
    }
}

private fun sharedRouteKeyForGroup(groupId: String): String = when (groupId) {
    "tools", "prompts", "appearance", "messages", "compaction", "retry", "resources" -> groupId
    else -> "group:$groupId"
}

/**
 * The home screen's single focal surface: one raised, accent-rimmed card for the
 * entry the page exists to serve.
 *
 * Every other group is a flat list of rows under a caption. Giving one of them a
 * step of depth, an accented icon well and the heading role is what turns a stack
 * of ten equal cards into a page with a first thing to look at.
 */
private data class HomeModelStatus(
    val modelLabel: String?,
    val thinkingLabel: String?,
    val isLive: Boolean,
)

private fun resolveHomeModelStatus(store: PiSettingsStore, activeModelLabel: String?): HomeModelStatus {
    val live = activeModelLabel?.trim()?.takeIf { it.isNotEmpty() }
    val defaultModel = (store.read("defaultModel") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    val defaultProvider = (store.read("defaultProvider") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    val configured = when {
        defaultProvider.isNotEmpty() && defaultModel.isNotEmpty() -> "$defaultProvider / $defaultModel"
        defaultModel.isNotEmpty() -> defaultModel
        else -> null
    }
    val thinkingRaw = (store.read("defaultThinkingLevel") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    val thinkingText = when (thinkingRaw) {
        "off" -> tr("思考关", "Thinking off")
        "minimal" -> tr("极简思考", "Minimal")
        "low" -> tr("轻度思考", "Low")
        "medium" -> tr("标准思考", "Medium")
        "high" -> tr("深度思考", "High")
        "xhigh" -> tr("极深思考", "Extra high")
        "max" -> tr("最大思考", "Max")
        else -> null
    }
    return HomeModelStatus(
        modelLabel = live ?: configured,
        thinkingLabel = thinkingText,
        isLive = live != null,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeHeroCard(
    entry: HomeEntry,
    status: HomeModelStatus,
    modifier: Modifier = Modifier,
) {
    val accent = PiTheme.palette.accent
    val isDark = PiTheme.isDark
    val cardBg = lerp(
        MaterialTheme.colorScheme.surfaceContainerLow,
        accent,
        if (isDark) 0.10f else 0.055f,
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PiSettingsMetrics.pageHorizontal)
            .piInteractiveSurface(
                depth = PiDepth.Card,
                shape = PiShapes.card,
                containerColor = cardBg,
                borderColor = accent.copy(alpha = if (isDark) 0.36f else 0.30f),
                borderWidth = 1.dp,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = entry.onClick,
            )
            .padding(PiSpacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PiSpacing.inner),
        ) {
            PiIconTile(
                icon = entry.icon,
                size = PiSpacing.glyphBox,
                iconSize = PiIconSize.Control.glyph,
                tone = accent,
                shape = PiShapes.control,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = entry.title,
                    modifier = settingsSharedTitleModifier(entry.sharedRouteKey),
                    style = PiType.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = entry.supporting,
                    style = PiType.caption,
                    color = PiTheme.palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PiIcon(
                icon = PiIcons.ChevronRight,
                size = PiIconSize.Control,
                tint = accent.copy(alpha = 0.85f),
                contentDescription = null,
            )
        }
        if (status.modelLabel != null || status.thinkingLabel != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                status.modelLabel?.let { modelText ->
                    Row(
                        modifier = Modifier
                            .clip(PiShapes.tag)
                            .background(accent.copy(alpha = if (isDark) 0.18f else 0.12f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (status.isLive) accent else PiTheme.palette.muted),
                        )
                        Text(
                            text = modelText,
                            style = PiType.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                status.thinkingLabel?.let { thinkingText ->
                    Text(
                        text = thinkingText,
                        modifier = Modifier
                            .clip(PiShapes.tag)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeSectionLabel(text: String) {
    PiSectionHeader(
        label = text,
        modifier = Modifier.padding(
            start = PiSettingsMetrics.pageHorizontal + PiSpacing.small,
            end = PiSettingsMetrics.pageHorizontal,
        ),
    )
}

@Composable
private fun GroupEntry(
    group: PiSettingsGroup,
    store: PiSettingsStore,
    freshness: Int,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    val summary = remember(store, group.id, freshness, PiLocale.isZh) { group.summary(store) }
    PiSettingsEntryRow(
        title = group.title,
        supporting = summary,
        onClick = onClick,
        leadingIcon = group.icon,
        leadingTint = tint,
        titleModifier = settingsSharedTitleModifier(sharedRouteKeyForGroup(group.id)),
    )
}
