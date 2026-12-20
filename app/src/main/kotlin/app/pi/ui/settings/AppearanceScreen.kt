package app.pi.ui.settings

import android.content.ClipboardManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.ui.PiTopBar
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiGeistMonoFamily
import app.pi.ui.theme.PiJetBrainsMonoFamily
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPalette
import app.pi.ui.theme.PiPlexSansFamily
import app.pi.ui.theme.PiProseFamily
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.PiThemeLoader
import app.pi.ui.theme.PiThemeScope
import app.pi.ui.theme.LocalPiBaseScaleSource
import app.pi.ui.theme.PiTypographyProfile
import app.pi.ui.theme.PiUiScale
import kotlin.math.roundToInt
import app.pi.ui.theme.PiWenKaiFamily
import app.pi.ui.theme.contrastOn
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import androidx.compose.ui.graphics.graphicsLayer
import app.pi.ui.components.PiCardGroup
import app.pi.ui.components.PiSearchField
import app.pi.ui.components.PiSwitch
import androidx.compose.material3.HorizontalDivider

/**
 * 现代 Material 3 外观设置专页：
 * - 顶部实时聊天预览卡（主题、字体、排版密度、字号、时间戳、思考块状态即改即见）；
 * - 主题画廊（可视化色板卡片、默认跟随系统浅/深配对、一键导入 `.json` / 粘贴 JSON 并自动适配官方 Pi 1.6.0 Schema、自定义主题删除）；
 * - 全内联 1-tap 分段控制（全局字体、排版密度、字号、代码字体、Mermaid 渲染、界面语言），告别繁琐的逐项弹窗；
 * - 彻底去除导入主题时冗长的“不支持字段/颜色回退”大段说明文字。
 */
@Composable
fun AppearanceScreen(
    store: PiSettingsStore,
    agentDir: File,
    freshness: Int,
    contentPadding: PaddingValues,
    knownThemes: List<PiThemeEntry>,
    themeError: String?,
    onSettingWritten: (String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val systemDark = isSystemInDarkTheme()
    val listState = rememberLazyListState()
    val scrolled by remember(listState) {
        computedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }

    fun readStr(key: String, fallback: String): String =
        (store.read(key) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: fallback

    fun readBool(key: String, fallback: Boolean): Boolean =
        (store.read(key) as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: fallback

    val rawTheme = remember(store, freshness) { readStr("theme", "light/dark") }
    val autoPair = remember(rawTheme) { parseThemePair(rawTheme) }
    val followSystem = autoPair != null
    val lightSlot = autoPair?.first ?: "light"
    val darkSlot = autoPair?.second ?: "dark"
    val fixedTheme = if (autoPair == null) rawTheme else if (systemDark) darkSlot else lightSlot

    var activePairSlot by remember { mutableStateOf(if (systemDark) PairSlot.Dark else PairSlot.Light) }
    var showStudioSheet by remember { mutableStateOf(false) }
    var showImportSheet by remember { mutableStateOf(false) }
    var deleteCandidate by remember { mutableStateOf<PiThemeEntry?>(null) }

    val proseFont = remember(store, freshness) { PiTypographyProfile.proseFontOf(readStr("app.appearance.proseFont", "sans")) }
    val codeFont = remember(store, freshness) { PiTypographyProfile.codeFontOf(readStr("app.appearance.codeFont", "jetbrains")) }
    val codeLigatures = remember(store, freshness) { readBool("app.appearance.codeLigatures", true) }
    val textSizeSp = remember(store, freshness) { PiTypographyProfile.textSizeOf(readStr("app.appearance.fontSize", "16")) }
    val density = remember(store, freshness) { PiTypographyProfile.densityOf(readStr("app.appearance.typography", PiTypographyProfile.COMFORTABLE)) }
    val showTimestamps = remember(store, freshness) { readBool("app.appearance.showTimestamps", false) }
    val thinkingCollapsed = remember(store, freshness) { readBool("app.appearance.thinkingCollapsedByDefault", true) }
    val hideThinking = remember(store, freshness) { readBool("hideThinkingBlock", false) }
    val toolDisplayMode = remember(store, freshness) {
        app.pi.ui.chat.activity.ActivityDisplayMode.normalize(
            readStr(
                app.pi.ui.chat.activity.ActivityDisplayMode.SETTING_KEY,
                app.pi.ui.chat.activity.ActivityDisplayMode.CARDS,
            ),
        )
    }
    val mermaidMode = remember(store, freshness) { readStr("markdown.mermaid", "streaming") }
    val language = remember(store, freshness) { readStr("app.appearance.language", "system") }

    val themeEntries = remember(knownThemes) {
        buildList {
            if (knownThemes.none { it.name == "dark" }) add(PiThemeEntry("dark", null, PiThemeScope.Builtin))
            if (knownThemes.none { it.name == "light" }) add(PiThemeEntry("light", null, PiThemeScope.Builtin))
            if (knownThemes.none { it.name == "system" }) add(PiThemeEntry("system", null, PiThemeScope.Builtin))
            knownThemes.forEach { entry ->
                if (none { it.name == entry.name }) add(entry)
            }
        }
    }

    fun writeStr(key: String, value: String) {
        store.write(key, JsonPrimitive(value))
        onSettingWritten(key)
    }

    fun writeBool(key: String, value: Boolean) {
        store.write(key, JsonPrimitive(value))
        onSettingWritten(key)
    }

    val activeDisplayTheme = if (followSystem) {
        if (systemDark) darkSlot else lightSlot
    } else {
        fixedTheme
    }

    val activeProfile = PiTheme.typography
    val lhRatioText = remember(activeProfile.proseLineRatio) {
        String.format(java.util.Locale.US, "%.2f×", activeProfile.proseLineRatio)
    }
    val codeSizeLabel = remember(activeProfile.styles.code.fontSize.value) {
        formatSpCompact(activeProfile.styles.code.fontSize.value)
    }
    val showStickyPreview by remember(listState) {
        computedStateOf { listState.firstVisibleItemIndex >= 1 }
    }
    val thinkingDisplay = when {
        hideThinking -> "hidden"
        thinkingCollapsed -> "collapsed"
        else -> "expanded"
    }

    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(
            title = tr("外观", "Appearance"),
            onBack = onBack,
            scrolled = scrolled,
            actions = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    app.pi.ui.components.PiSecondaryButton(
                        label = tr("调色", "Studio"),
                        leadingIcon = PiIcons.Palette,
                        compact = true,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        onClick = { showStudioSheet = true },
                    )
                    app.pi.ui.components.PiSecondaryButton(
                        label = tr("导入", "Import"),
                        leadingIcon = PiIcons.Upload,
                        compact = true,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        onClick = { showImportSheet = true },
                    )
                }
            },
        )

        // Sticky live specimen bar: docks right under the top bar once the Hero Preview Card scrolls away,
        // giving immediate eye-level feedback while tuning fonts, size, and reading density below.
        AnimatedVisibility(
            visible = showStickyPreview,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            StickyAppearancePreviewBar(
                activeThemeName = activeDisplayTheme,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = PiSettingsMetrics.pageHorizontal,
                        vertical = 6.dp,
                    ),
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            cacheWindow = remember {
                androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(
                    aheadFraction = 0.5f,
                    behindFraction = 0.2f,
                )
            },
            contentPadding = PaddingValues(
                top = 10.dp,
                bottom = contentPadding.calculateBottomPadding() + PiSpacing.scrollBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupGap),
        ) {
            // 1. Hero WYSIWYG Live Preview Card
            item(key = "preview", contentType = "preview_card") {
                LiveAppearancePreviewCard(
                    activeThemeName = activeDisplayTheme,
                    showTimestamps = showTimestamps,
                    hideThinking = hideThinking,
                    thinkingCollapsed = thinkingCollapsed,
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }

            // 2. Hero Theme Studio Entry Card (front-and-center, outside the horizontal scroll)
            item(key = "theme-studio-hero", contentType = "hero_card") {
                ThemeStudioHeroCard(
                    onOpenStudio = { showStudioSheet = true },
                    onImportTheme = { showImportSheet = true },
                    modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                )
            }

            // 3. Theme Section (Follow System Auto-Switch + Quick Search + Visual Gallery)
            item(key = "theme", contentType = "settings_section") {
                var themeQuery by remember { mutableStateOf("") }
                val activeTargetName = if (followSystem) {
                    if (activePairSlot == PairSlot.Light) lightSlot else darkSlot
                } else {
                    fixedTheme
                }
                val visibleThemes = remember(themeEntries, themeQuery, activeTargetName, lightSlot, darkSlot, followSystem) {
                    val needle = themeQuery.trim()
                    val filtered = if (needle.isEmpty()) {
                        themeEntries
                    } else {
                        themeEntries.filter { it.name.contains(needle, ignoreCase = true) }
                    }
                    // Keep the active theme(s) visible at the front when browsing a large library.
                    val pinnedNames = buildSet {
                        add(activeTargetName)
                        if (followSystem) {
                            add(lightSlot)
                            add(darkSlot)
                        }
                    }
                    if (needle.isNotEmpty() || filtered.size <= 6) {
                        filtered
                    } else {
                        val pinned = filtered.filter { it.name in pinnedNames }
                        val rest = filtered.filterNot { it.name in pinnedNames }
                        pinned + rest
                    }
                }
                val editingInactiveSlot = followSystem &&
                    ((activePairSlot == PairSlot.Light && systemDark) || (activePairSlot == PairSlot.Dark && !systemDark))

                val currentIsDark = PiTheme.isDark
                fun enableFollowSystem() {
                    val counterpart = findCounterpartTheme(
                        currentName = fixedTheme,
                        currentIsDark = currentIsDark,
                        entries = themeEntries,
                    )
                    val nextPair = if (currentIsDark) {
                        "$counterpart/$fixedTheme"
                    } else {
                        "$fixedTheme/$counterpart"
                    }
                    activePairSlot = if (systemDark) PairSlot.Dark else PairSlot.Light
                    writeStr("theme", nextPair)
                }

                Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupHeaderGap)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PiSettingsMetrics.pageHorizontal + PiSpacing.small),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("主题库", "Themes"),
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                            color = PiTheme.palette.muted,
                        )
                        Text(
                            tr("${themeEntries.size} 套可用", "${themeEntries.size} available"),
                            style = PiTheme.text.meta,
                            color = PiTheme.palette.dim,
                        )
                    }

                    if (!themeError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                                .piSurface(
                                    depth = PiDepth.Card,
                                    shape = PiShapes.card,
                                    containerColor = PiTheme.palette.toolErrorBg,
                                ),
                        ) {
                            Text(
                                text = themeError,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                style = PiTheme.text.meta,
                                color = PiTheme.palette.error,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Follow System Auto-Switch Card placed ABOVE the gallery so users clearly see which slot they are assigning.
                    PiSettingsCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Click,
                                    onClick = {
                                        if (followSystem) {
                                            writeStr("theme", if (systemDark) darkSlot else lightSlot)
                                        } else {
                                            enableFollowSystem()
                                        }
                                    },
                                )
                                .padding(
                                    horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                                    vertical = PiSettingsMetrics.rowPaddingVertical,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    tr("随系统自动切换昼夜主题", "Auto-Switch Day & Night"),
                                    style = PiType.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    if (followSystem) {
                                        tr("手机浅/深色切换时自动换主题（兼容官方 Pi 主题配对）", "Automatically swaps themes with system light/dark mode")
                                    } else {
                                        tr("当前固定使用「$fixedTheme」，不随系统深浅变化", "Locked to \"$fixedTheme\" regardless of system appearance")
                                    },
                                    modifier = Modifier.padding(top = 2.dp),
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(PiSpacing.inline))
                            PiSwitch(
                                checked = followSystem,
                                onCheckedChange = { on ->
                                    if (on) enableFollowSystem() else writeStr("theme", if (systemDark) darkSlot else lightSlot)
                                },
                            )
                        }

                        if (followSystem) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = PiSettingsMetrics.dividerInset),
                                thickness = PiSpacing.hairlineThin,
                                color = PiTheme.palette.borderMuted.copy(alpha = 0.45f),
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                                        vertical = 10.dp,
                                    ),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    PairSlotChip(
                                        label = tr("白天 · 浅色", "Day · Light"),
                                        themeName = lightSlot,
                                        active = activePairSlot == PairSlot.Light,
                                        isLiveNow = !systemDark,
                                        onClick = { activePairSlot = PairSlot.Light },
                                        modifier = Modifier.weight(1f),
                                    )
                                    PairSlotChip(
                                        label = tr("夜间 · 深色", "Night · Dark"),
                                        themeName = darkSlot,
                                        active = activePairSlot == PairSlot.Dark,
                                        isLiveNow = systemDark,
                                        onClick = { activePairSlot = PairSlot.Dark },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (editingInactiveSlot) {
                                    Text(
                                        text = if (activePairSlot == PairSlot.Light) {
                                            tr("正在配置「白天浅色」主题：下方点选即可绑定，手机切浅色时生效。", "Configuring Day/Light slot: tap a theme below; applies when device is in Light mode.")
                                        } else {
                                            tr("正在配置「夜间深色」主题：下方点选即可绑定，手机切深色时生效。", "Configuring Night/Dark slot: tap a theme below; applies when device is in Dark mode.")
                                        },
                                        style = PiTheme.text.meta,
                                        color = PiTheme.palette.accent,
                                    )
                                }
                            }
                        }
                    }

                    // Quick search bar when the user has a large theme library
                    if (themeEntries.size > 6) {
                        PiSearchField(
                            value = themeQuery,
                            onValueChange = { themeQuery = it },
                            placeholder = tr("筛选 ${themeEntries.size} 套主题…", "Filter ${themeEntries.size} themes…"),
                            modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                        )
                    }

                    // Visual Theme Gallery (pure theme cards; active themes surfaced at front)
                    if (visibleThemes.isEmpty()) {
                        Text(
                            text = tr("没有匹配「$themeQuery」的主题", "No themes matching \"$themeQuery\""),
                            modifier = Modifier.padding(
                                horizontal = PiSettingsMetrics.pageHorizontal + PiSpacing.small,
                                vertical = 6.dp,
                            ),
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PiSettingsMetrics.pageHorizontal),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(visibleThemes, key = { it.name }, contentType = { "theme_row" }) { entry ->
                                val isSelected = entry.name == activeTargetName
                                ThemeGalleryCard(
                                    entry = entry,
                                    systemDark = systemDark,
                                    freshness = freshness,
                                    selected = isSelected,
                                    onSelect = {
                                        if (followSystem) {
                                            val next = if (activePairSlot == PairSlot.Light) {
                                                "${entry.name}/$darkSlot"
                                            } else {
                                                "$lightSlot/${entry.name}"
                                            }
                                            writeStr("theme", next)
                                        } else {
                                            writeStr("theme", entry.name)
                                        }
                                    },
                                    onDelete = if (entry.scope == PiThemeScope.AgentDir || entry.scope == PiThemeScope.Project) {
                                        { deleteCandidate = entry }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 3. Typography & Reading Section (All inline 1-tap selectors!)
            item(key = "typography", contentType = "settings_section") {
                Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupHeaderGap)) {
                    AppearanceSectionHeader(tr("字体与排版", "Typography & Reading"))
                    PiCardGroup(
                        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    ) {
                        // 1. Unified Whole-App Font selector (2x2 real CJK+Latin multi-weight specimen grid)
                        item(key = "typo:proseFont", contentPadding = PaddingValues(0.dp)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                                    vertical = 12.dp,
                                ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    tr("全局字体", "App Font"),
                                    style = PiType.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    tr("全 App 界面与对话正文统一生效（含真实中英多字重）", "Applies to all UI & reading prose with native CJK+Latin weights"),
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FontChoiceTile(
                                    sample = tr("永字排版 Aa", "Studio Aa"),
                                    label = tr("IBM Plex 黑体", "IBM Plex SC"),
                                    badge = tr("4 字重", "4 wts"),
                                    fontFamily = PiPlexSansFamily,
                                    selected = proseFont == PiTypographyProfile.FONT_SANS,
                                    onClick = { writeStr("app.appearance.proseFont", PiTypographyProfile.FONT_SANS) },
                                    modifier = Modifier.weight(1f),
                                )
                                FontChoiceTile(
                                    sample = tr("永字排版 Aa", "Studio Aa"),
                                    label = tr("思源宋体", "Han Serif"),
                                    badge = tr("双字重", "2 wts"),
                                    fontFamily = PiProseFamily,
                                    selected = proseFont == PiTypographyProfile.FONT_SERIF,
                                    onClick = { writeStr("app.appearance.proseFont", PiTypographyProfile.FONT_SERIF) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FontChoiceTile(
                                    sample = tr("永字排版 Aa", "Studio Aa"),
                                    label = tr("霞鹜文楷", "LXGW WenKai"),
                                    badge = tr("双字重", "2 wts"),
                                    fontFamily = PiWenKaiFamily,
                                    selected = proseFont == PiTypographyProfile.FONT_KAI,
                                    onClick = { writeStr("app.appearance.proseFont", PiTypographyProfile.FONT_KAI) },
                                    modifier = Modifier.weight(1f),
                                )
                                FontChoiceTile(
                                    sample = tr("永字排版 Aa", "Studio Aa"),
                                    label = tr("跟随系统", "System"),
                                    badge = tr("原生", "Native"),
                                    fontFamily = FontFamily.Default,
                                    selected = proseFont == PiTypographyProfile.FONT_SYSTEM,
                                    onClick = { writeStr("app.appearance.proseFont", PiTypographyProfile.FONT_SYSTEM) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        }
                        // 2. Code & Terminal Font selector (pure machine text: code, diffs, paths, terminal, TUI)
                        item(key = "typo:codeFont", contentPadding = PaddingValues(0.dp)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                                    vertical = 12.dp,
                                ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    tr("代码与终端字体", "Code & Terminal Font"),
                                    style = PiType.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    tr("专用于代码块、行内代码、Diff、路径与内置终端（6 字重含真斜体）", "Dedicated to code, diffs, paths & terminal (6 cuts w/ true italic)"),
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val ligFeat = if (codeLigatures) PiFontFeatures.CODE_LIGATURES_ON else PiFontFeatures.CODE_LIGATURES_OFF
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FontChoiceTile(
                                    sample = "a -> b != 0",
                                    label = "JetBrains Mono",
                                    fontFamily = PiJetBrainsMonoFamily,
                                    fontFeatures = ligFeat,
                                    selected = codeFont == PiTypographyProfile.CODE_JETBRAINS,
                                    onClick = { writeStr("app.appearance.codeFont", PiTypographyProfile.CODE_JETBRAINS) },
                                    modifier = Modifier.weight(1f),
                                )
                                FontChoiceTile(
                                    sample = "a -> b != 0",
                                    label = "Geist Mono",
                                    fontFamily = PiGeistMonoFamily,
                                    fontFeatures = ligFeat,
                                    selected = codeFont == PiTypographyProfile.CODE_GEIST_MONO,
                                    onClick = { writeStr("app.appearance.codeFont", PiTypographyProfile.CODE_GEIST_MONO) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        }
                        item(key = "typo:codeLigatures", contentPadding = PaddingValues(0.dp)) {
                            AppearanceSwitchRow(
                                title = tr("代码连字", "Code Ligatures"),
                                subtitle = tr("代码块启用 =>  !=  -> 连字，路径与 Diff 保持字面符号", "Render =>  !=  -> ligatures in code blocks; paths & diffs stay literal"),
                                checked = codeLigatures,
                                onCheckedChange = { writeBool("app.appearance.codeLigatures", it) },
                            )
                        }
                        item(key = "typo:fontSize", contentPadding = PaddingValues(0.dp)) {
                            InlineSegmentRow(
                                title = tr("字号", "Font Size"),
                                subtitle = tr("正文 ${activeProfile.textSizeSp}sp · 代码 ${codeSizeLabel}sp", "Prose ${activeProfile.textSizeSp}sp · Code ${codeSizeLabel}sp"),
                                options = PiTypographyProfile.TEXT_SIZE_STOPS.map { sp -> sp.toString() to sp.toString() },
                                selected = textSizeSp.toString(),
                                onSelect = { writeStr("app.appearance.fontSize", it) },
                            )
                        }
                        item(key = "typo:density", contentPadding = PaddingValues(0.dp)) {
                            InlineSegmentRow(
                                title = tr("阅读密度", "Reading Density"),
                                subtitle = tr("行高 $lhRatioText · 段距 ${activeProfile.markdownBlock.value.toInt()}dp", "$lhRatioText · ${activeProfile.markdownBlock.value.toInt()}dp gap"),
                                options = listOf(
                                    PiTypographyProfile.COMPACT to tr("紧凑", "Compact"),
                                    PiTypographyProfile.COMFORTABLE to tr("舒适", "Comfortable"),
                                    PiTypographyProfile.RELAXED to tr("舒展", "Relaxed"),
                                ),
                                selected = density,
                                onSelect = { writeStr("app.appearance.typography", it) },
                            )
                        }
                        item(key = "typo:uiScale", contentPadding = PaddingValues(0.dp)) {
                            UiScaleControlRow()
                        }
                    }
                }
            }

            // 4. Chat Display & Rendering Section
            item(key = "display", contentType = "settings_section") {
                Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupHeaderGap)) {
                    AppearanceSectionHeader(tr("对话显示与渲染", "Chat Display & Rendering"))
                    PiCardGroup(
                        modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal),
                    ) {
                        item(key = "disp:thinking", contentPadding = PaddingValues(0.dp)) {
                        InlineSegmentRow(
                            title = tr("思考过程", "Thinking Display"),
                            subtitle = when (thinkingDisplay) {
                                "hidden" -> tr("后台照常推理，仅隐藏卡片", "Runs silently, hidden")
                                "expanded" -> tr("直接展开推理全文", "Always expanded")
                                else -> tr("收起为单行摘要，点击展开", "Compact summary")
                            },
                            options = listOf(
                                "expanded" to tr("展开", "Expanded"),
                                "collapsed" to tr("折叠", "Collapsed"),
                                "hidden" to tr("隐藏", "Hidden"),
                            ),
                            selected = thinkingDisplay,
                            onSelect = { mode ->
                                when (mode) {
                                    "hidden" -> {
                                        store.write("hideThinkingBlock", JsonPrimitive(true))
                                        onSettingWritten("hideThinkingBlock")
                                    }
                                    "expanded" -> {
                                        store.write("hideThinkingBlock", JsonPrimitive(false))
                                        store.write("app.appearance.thinkingCollapsedByDefault", JsonPrimitive(false))
                                        onSettingWritten("hideThinkingBlock")
                                        onSettingWritten("app.appearance.thinkingCollapsedByDefault")
                                    }
                                    else -> {
                                        store.write("hideThinkingBlock", JsonPrimitive(false))
                                        store.write("app.appearance.thinkingCollapsedByDefault", JsonPrimitive(true))
                                        onSettingWritten("hideThinkingBlock")
                                        onSettingWritten("app.appearance.thinkingCollapsedByDefault")
                                    }
                                }
                            },
                        )
                        }
                        item(key = "disp:tools", contentPadding = PaddingValues(0.dp)) {
                        InlineSegmentRow(
                            title = tr("工具与过程展示", "Tool & Process Display"),
                            subtitle = if (toolDisplayMode == app.pi.ui.chat.activity.ActivityDisplayMode.COMPACT) {
                                tr("思考与工具折叠为单行执行摘要，突出正文回复", "Folds thinking & tools into a calm summary so prose stands out")
                            } else {
                                tr("每条工具单独展示，对齐官方 Pi", "Shows each tool card individually, matching official Pi")
                            },
                            options = listOf(
                                app.pi.ui.chat.activity.ActivityDisplayMode.CARDS to tr("Pi 原版", "Pi Original"),
                                app.pi.ui.chat.activity.ActivityDisplayMode.COMPACT to tr("专注折叠", "Compact"),
                            ),
                            selected = toolDisplayMode,
                            onSelect = { mode ->
                                writeStr(app.pi.ui.chat.activity.ActivityDisplayMode.SETTING_KEY, mode)
                            },
                        )
                        }
                        item(key = "disp:timestamps", contentPadding = PaddingValues(0.dp)) {
                            AppearanceSwitchRow(
                                title = tr("显示时间戳", "Show Timestamps"),
                                subtitle = tr("消息旁显示时间，跨天插入日期分隔", "Show message times and day dividers"),
                                checked = showTimestamps,
                                onCheckedChange = { writeBool("app.appearance.showTimestamps", it) },
                            )
                        }
                        item(key = "disp:mermaid", contentPadding = PaddingValues(0.dp)) {
                            InlineSegmentRow(
                                title = tr("Mermaid 图表渲染", "Mermaid Diagrams"),
                                options = listOf(
                                    "streaming" to tr("实时", "Streaming"),
                                    "final" to tr("完成后", "Final"),
                                    "off" to tr("关闭", "Off"),
                                ),
                                selected = mermaidMode,
                                onSelect = { writeStr("markdown.mermaid", it) },
                            )
                        }
                    }
                }
            }

            // 5. Language Section
            item(key = "language", contentType = "settings_section") {
                Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupHeaderGap)) {
                    AppearanceSectionHeader(tr("语言", "Language"))
                    PiSettingsCard {
                        InlineSegmentRow(
                            title = tr("界面语言", "Display Language"),
                            options = listOf(
                                "system" to tr("跟随系统", "System"),
                                "zh" to "简体中文",
                                "en" to "English",
                            ),
                            selected = language,
                            onSelect = { writeStr(PiLocale.SETTING_KEY, it) },
                        )
                    }
                }
            }
        }
    }

    if (showStudioSheet) {
        val initialStudioDark = if (followSystem) {
            activePairSlot == PairSlot.Dark
        } else {
            systemDark
        }
        PiThemeStudioSheet(
            agentDir = agentDir,
            initialDark = initialStudioDark,
            onSaved = { saved ->
                showStudioSheet = false
                if (followSystem) {
                    val next = if (saved.dark) {
                        "$lightSlot/${saved.name}"
                    } else {
                        "${saved.name}/$darkSlot"
                    }
                    store.write("theme", JsonPrimitive(next))
                } else {
                    store.write("theme", JsonPrimitive(saved.name))
                }
                onSettingWritten("theme")
            },
            onSavedPair = { savedLight, savedDark ->
                showStudioSheet = false
                store.write("theme", JsonPrimitive("${savedLight.name}/${savedDark.name}"))
                activePairSlot = if (systemDark) PairSlot.Dark else PairSlot.Light
                onSettingWritten("theme")
            },
            onDismiss = { showStudioSheet = false },
        )
    }

    if (showImportSheet) {
        ThemeImportSheet(
            agentDir = agentDir,
            systemDark = systemDark,
            onImported = { importedName ->
                showImportSheet = false
                if (followSystem) {
                    val next = if (activePairSlot == PairSlot.Light) {
                        "$importedName/$darkSlot"
                    } else {
                        "$lightSlot/$importedName"
                    }
                    store.write("theme", JsonPrimitive(next))
                } else {
                    store.write("theme", JsonPrimitive(importedName))
                }
                onSettingWritten("theme")
            },
            onDismiss = { showImportSheet = false },
        )
    }

    val pendingDelete = deleteCandidate
    if (pendingDelete != null) {
        PiSettingsDialog(
            onDismissRequest = { deleteCandidate = null },
            title = tr("删除主题「${pendingDelete.name}」", "Delete theme \"${pendingDelete.name}\""),
            body = tr("将删除本地主题文件，无法恢复。", "This removes the local theme file and cannot be undone."),
            confirmationLabel = tr("删除", "Delete"),
            confirmationTone = PiTheme.palette.error,
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { deleteCandidate = null },
            onConfirm = {
                val target = pendingDelete
                deleteCandidate = null
                scope.launch {
                    val deleted = withContext(Dispatchers.IO) { PiThemeLoader.deleteCustomTheme(target) }
                    if (deleted) {
                        if (fixedTheme == target.name && !followSystem) {
                            store.write("theme", JsonPrimitive("system"))
                        } else if (followSystem && (lightSlot == target.name || darkSlot == target.name)) {
                            val nextLight = if (lightSlot == target.name) "light" else lightSlot
                            val nextDark = if (darkSlot == target.name) "dark" else darkSlot
                            store.write("theme", JsonPrimitive("$nextLight/$nextDark"))
                        }
                        onSettingWritten("theme")
                    }
                }
            },
        )
    }
}

private enum class PairSlot { Light, Dark }

private fun parseThemePair(raw: String): Pair<String, String>? {
    val slash = raw.indexOf('/')
    if (slash <= 0 || raw.indexOf('/', slash + 1) != -1) return null
    val left = raw.substring(0, slash).trim()
    val right = raw.substring(slash + 1).trim()
    if (left.isEmpty() || right.isEmpty()) return null
    return left to right
}

@Composable
private fun UiScaleControlRow() {
    val context = LocalContext.current
    val palette = PiTheme.palette
    val committedPercent = PiUiScale.scalePercent
    var draftPercent by remember { mutableIntStateOf(committedPercent) }
    LaunchedEffect(committedPercent) {
        draftPercent = committedPercent
    }
    val baseWidthDp = LocalPiBaseScaleSource.current?.configuration?.screenWidthDp
        ?: app.pi.ui.theme.piWindowWidthDp()
    val effectiveWidthDp = PiUiScale.effectiveWidthDp(baseWidthDp, draftPercent)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = tr("界面缩放", "UI Scale"),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = palette.text,
                )
                Text(
                    text = tr(
                        "等效宽 ${effectiveWidthDp}dp · 系统原生 ${baseWidthDp}dp（松手生效）",
                        "Effective ${effectiveWidthDp}dp · Native ${baseWidthDp}dp (applies on release)",
                    ),
                    style = PiTheme.text.meta,
                    color = palette.muted,
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = "${draftPercent}%",
                style = PiTheme.text.monoSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = PiFontFeatures.TABULAR,
                ),
                color = palette.accent,
            )
        }

        app.pi.ui.components.PiSlider(
            value = draftPercent.toFloat(),
            onValueChange = { raw ->
                draftPercent = PiUiScale.clampPercent(raw.roundToInt())
            },
            valueRange = PiUiScale.MIN_PERCENT.toFloat()..PiUiScale.MAX_PERCENT.toFloat(),
            steps = PiUiScale.MAX_PERCENT - PiUiScale.MIN_PERCENT - 1,
            onValueChangeFinished = {
                if (draftPercent != PiUiScale.scalePercent) {
                    PiUiScale.setScalePercent(context, draftPercent)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PiUiScale.PRESET_PERCENTS.forEach { preset ->
                val selected = draftPercent == preset
                val label = when (preset) {
                    PiUiScale.DEFAULT_PERCENT -> tr("86% 推荐", "86% Rec")
                    PiUiScale.NATIVE_PERCENT -> tr("100% 原生", "100% Native")
                    else -> "${preset}%"
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (selected) palette.accent.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                        )
                        .border(
                            width = 1.dp,
                            color = if (selected) palette.accent.copy(alpha = 0.45f) else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                        )
                        .piClickable(haptic = PiHaptic.Tick) {
                            draftPercent = preset
                            PiUiScale.setScalePercent(context, preset)
                        }
                        .padding(vertical = 7.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = PiTheme.text.meta.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = if (selected) palette.accent else palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppearanceSectionHeader(title: String) {
    Text(
        text = title,
        modifier = Modifier.padding(
            start = PiSettingsMetrics.pageHorizontal + PiSpacing.small,
            end = PiSettingsMetrics.pageHorizontal,
        ),
        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
        color = PiTheme.palette.muted,
    )
}

private fun formatSpCompact(sp: Float): String {
    val whole = sp.toInt()
    return if (kotlin.math.abs(sp - whole) < 0.05f) whole.toString() else String.format(java.util.Locale.US, "%.1f", sp)
}

/** Compact live specimen docked below PiTopBar while scrolling through font & typography controls. */
@Composable
private fun StickyAppearancePreviewBar(
    activeThemeName: String,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val profile = PiTheme.typography
    val proseStyle = profile.styles.prose.copy(
        fontFamily = profile.proseFontFamily(),
        fontFeatureSettings = profile.proseFontFeatures(),
    )
    val codeStyle = profile.styles.code.copy(
        fontFamily = profile.codeFontFamily(),
        fontFeatureSettings = profile.codeFontFeatures(allowLigatures = true),
    )
    val proseFontTag = when (profile.proseFont) {
        PiTypographyProfile.FONT_SERIF -> tr("思源宋体", "Serif")
        PiTypographyProfile.FONT_KAI -> tr("霞鹜文楷", "WenKai")
        PiTypographyProfile.FONT_SYSTEM -> tr("系统", "Sys")
        else -> tr("Plex 黑体", "Plex SC")
    }
    val codeFontTag = if (profile.codeFont == PiTypographyProfile.CODE_GEIST_MONO) "Geist Mono" else "JB Mono"
    val ratioLabel = remember(profile.proseLineRatio) {
        String.format(java.util.Locale.US, "%.2f×", profile.proseLineRatio)
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = palette.pageBg,
        border = BorderStroke(PiSpacing.hairline, palette.borderMuted),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(palette.accent),
                    )
                    Text(
                        "$activeThemeName · $proseFontTag · $codeFontTag",
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    "${profile.textSizeSp}sp · $ratioLabel",
                    style = PiTheme.text.monoSmall.copy(
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = PiFontFeatures.TABULAR,
                    ),
                    color = palette.accent,
                    maxLines = 1,
                )
            }
            Text(
                text = buildAnnotatedString {
                    append(tr("排版实时预览：", "Live specimen: "))
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(tr("清晰字阶", "crisp scale"))
                    }
                    append(tr(" 与 ", " & "))
                    withStyle(
                        SpanStyle(
                            fontFamily = profile.codeFontFamily(),
                            fontSize = profile.inlineCodeSizeSp.sp,
                            fontWeight = profile.inlineCodeWeight,
                            color = palette.mdCode,
                            background = palette.borderMuted.copy(alpha = 0.34f),
                            fontFeatureSettings = profile.codeFontFeatures(allowLigatures = false),
                        ),
                    ) {
                        append("\u2009inline\u2009")
                    }
                },
                style = proseStyle,
                color = palette.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = palette.syntaxKeyword, fontWeight = FontWeight.Medium)) { append("val ") }
                    withStyle(SpanStyle(color = palette.syntaxVariable)) { append("ok") }
                    withStyle(SpanStyle(color = palette.syntaxOperator)) { append(" = ") }
                    withStyle(SpanStyle(color = palette.syntaxFunction)) { append("render") }
                    withStyle(SpanStyle(color = palette.syntaxPunctuation)) { append("() ") }
                    withStyle(SpanStyle(color = palette.syntaxOperator)) { append("!= null -> true") }
                },
                style = codeStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Real-time WYSIWYG preview reacting to theme, font family, density, font size, timestamps & thinking. */
@Composable
private fun LiveAppearancePreviewCard(
    activeThemeName: String,
    showTimestamps: Boolean,
    hideThinking: Boolean,
    thinkingCollapsed: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val profile = PiTheme.typography
    val proseStyle = profile.styles.prose.copy(
        fontFamily = profile.proseFontFamily(),
        fontFeatureSettings = profile.proseFontFeatures(),
    )
    val codeStyle = profile.styles.code.copy(
        fontFamily = profile.codeFontFamily(),
        fontFeatureSettings = profile.codeFontFeatures(allowLigatures = true),
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = palette.pageBg,
        border = BorderStroke(PiSpacing.hairline, palette.borderMuted),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(profile.blockSpacing.coerceAtMost(12.dp)),
        ) {
            // Header badges: active theme + active font pair & resolved prose metrics
            val proseFontTag = when (profile.proseFont) {
                PiTypographyProfile.FONT_SERIF -> tr("思源宋体", "Serif")
                PiTypographyProfile.FONT_KAI -> tr("霞鹜文楷", "WenKai")
                PiTypographyProfile.FONT_SYSTEM -> tr("系统", "Sys")
                else -> tr("Plex 黑体", "Plex SC")
            }
            val codeFontTag = if (profile.codeFont == PiTypographyProfile.CODE_GEIST_MONO) "Geist Mono" else "JB Mono"
            val ratioLabel = remember(profile.proseLineRatio) {
                String.format(java.util.Locale.US, "%.2f×", profile.proseLineRatio)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(palette.accent),
                    )
                    Text(
                        activeThemeName,
                        style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                        color = palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    "$proseFontTag · $codeFontTag · ${profile.textSizeSp}sp · $ratioLabel",
                    style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // User bubble
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.Bottom,
            ) {
                if (showTimestamps) {
                    Text(
                        "14:20",
                        style = PiTheme.text.monoSmall,
                        color = palette.dim,
                        modifier = Modifier.padding(end = 6.dp, bottom = 2.dp),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.userMessageBg,
                ) {
                    Text(
                        tr("帮我优化一下主题解析器", "Optimize the theme parser"),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = proseStyle.copy(fontSize = (proseStyle.fontSize.value - 1f).coerceAtLeast(12f).sp),
                        color = palette.userMessageText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Thinking block preview (reacts live to hideThinking & thinkingCollapsed)
            if (!hideThinking) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(width = 3.dp, height = if (thinkingCollapsed) 14.dp else 28.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(palette.thinkingMedium),
                    )
                    if (thinkingCollapsed) {
                        Text(
                            tr("已思考 ▸", "Thought ▸"),
                            style = PiTheme.text.meta,
                            color = palette.thinkingText,
                        )
                    } else {
                        Text(
                            tr(
                                "检查 theme-schema.js 规范，补齐官方明暗检测并移除冗余提示。",
                                "Checking theme-schema.js spec, aligning appearance detection and trimming verbose warnings.",
                            ),
                            style = PiTheme.text.meta,
                            color = palette.thinkingBodyOnCanvas,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Assistant prose + inline code + bold/italic specimen
            val sampleProse = buildAnnotatedString {
                append(tr("已对齐官方 ", "Aligned with "))
                withStyle(
                    SpanStyle(
                        fontFamily = profile.codeFontFamily(),
                        fontSize = profile.inlineCodeSizeSp.sp,
                        fontWeight = profile.inlineCodeWeight,
                        color = palette.mdCode,
                        background = palette.borderMuted.copy(alpha = 0.34f),
                        fontFeatureSettings = profile.codeFontFeatures(allowLigatures = false),
                    ),
                ) {
                    append("\u2009Pi 1.6.0\u2009")
                }
                append(tr(" 规范，", " themes with "))
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(tr("多字重", "crisp weights"))
                }
                append(tr(" 与 ", " & "))
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append("true italic")
                }
                append(tr(" 即改即见。", " live preview."))
            }
            Text(
                text = sampleProse,
                style = proseStyle,
                color = palette.text,
            )

            // Mini syntax-highlighted code snippet (demonstrates italic comment, Medium keyword, & ligatures)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = palette.cardBg,
                border = BorderStroke(PiSpacing.hairlineThin, palette.mdCodeBlockBorder.copy(alpha = 0.5f)),
            ) {
                val codeSample = buildAnnotatedString {
                    withStyle(SpanStyle(color = palette.syntaxComment, fontStyle = FontStyle.Italic)) {
                        append("// Studio typography & ligatures\n")
                    }
                    withStyle(SpanStyle(color = palette.syntaxKeyword, fontWeight = FontWeight.Medium)) { append("val ") }
                    withStyle(SpanStyle(color = palette.syntaxVariable)) { append("ok") }
                    withStyle(SpanStyle(color = palette.syntaxOperator)) { append(" = ") }
                    withStyle(SpanStyle(color = palette.syntaxFunction)) { append("load") }
                    withStyle(SpanStyle(color = palette.syntaxPunctuation)) { append("(") }
                    withStyle(SpanStyle(color = palette.syntaxString)) { append("\"$activeThemeName\"") }
                    withStyle(SpanStyle(color = palette.syntaxPunctuation)) { append(") ") }
                    withStyle(SpanStyle(color = palette.syntaxOperator)) { append("!= null -> true") }
                }
                Text(
                    text = codeSample,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    style = codeStyle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ThemeGalleryCard(
    entry: PiThemeEntry,
    systemDark: Boolean,
    freshness: Int,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val preview by produceState<Pair<PiPalette, Boolean>?>(
        initialValue = when (entry.name) {
            "dark" -> PiPalette.Dark to true
            "light" -> PiPalette.Light to false
            else -> null
        },
        key1 = entry.name,
        key2 = entry.path,
        key3 = if (entry.name == "system") freshness else systemDark,
    ) {
        value = withContext(Dispatchers.IO) {
            PiThemeLoader.previewPalette(entry, systemDark)
        }
    }

    val p = preview?.first ?: PiTheme.palette
    val cardShape = RoundedCornerShape(14.dp)
    val borderColor = if (selected) PiTheme.palette.accent else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else PiSpacing.hairline

    Column(
        modifier = Modifier
            .width(132.dp)
            .height(106.dp)
            .piInteractiveSurface(
                depth = if (selected) PiDepth.Raised else PiDepth.Card,
                shape = cardShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = borderColor,
                borderWidth = borderWidth,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onSelect,
            
            ),
    ) {
        Column(Modifier.fillMaxSize()) {
            // Miniature UI swatch area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(p.pageBg)
                    .padding(8.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Mini user bubble right-aligned
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Box(
                            Modifier
                                .width(52.dp)
                                .height(10.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(p.userMessageBg),
                        )
                    }
                    // Mini assistant text lines + accent pill
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            Modifier
                                .width(76.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(p.text.copy(alpha = 0.85f)),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(
                                Modifier
                                    .width(30.dp)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(p.accent),
                            )
                            Box(
                                Modifier
                                    .width(20.dp)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(p.mdHeading),
                            )
                            Box(
                                Modifier
                                    .width(16.dp)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(p.success),
                            )
                        }
                    }
                }

                if (selected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(PiTheme.palette.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            PiIcons.Check,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = PiTheme.palette.contrastOn(PiTheme.palette.accent),
                        )
                    }
                }
                if (onDelete != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(34.dp)
                            .clip(CircleShape)
                            .piClickable(
                                onClickLabel = tr("删除主题", "Delete theme"),
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Reject,
                                onClick = onDelete,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(p.cardBg.copy(alpha = 0.90f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                PiIcons.Delete,
                                contentDescription = tr("删除主题", "Delete theme"),
                                modifier = Modifier.size(13.dp),
                                tint = p.error,
                            )
                        }
                    }
                }
            }

            // Theme label footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = entry.name,
                    modifier = Modifier.weight(1f),
                    style = PiTheme.text.monoSmall.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.scope != PiThemeScope.Builtin) {
                    Text(
                        text = entry.scope.label,
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}

/**
 * Prominent Theme Studio entry card positioned outside the horizontal theme gallery
 * so users with dozens of themes can launch presets, OKHSL studio, or JSON import in 1 tap.
 */
@Composable
private fun ThemeStudioHeroCard(
    onOpenStudio: () -> Unit,
    onImportTheme: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val previewSwatches = remember {
        listOf(
            Color(0xFFD97757), // Claude Terracotta
            Color(0xFFFFC799), // Vesper Peach
            Color(0xFF3AA99F), // Flexoki Teal
            Color(0xFF7AA89F), // Kanagawa Aqua
            Color(0xFF88C0D0), // Nord Frost
            Color(0xFFE6B450), // Ayu Gold
            Color(0xFFB4BEFE), // Catppuccin Lavender
            Color(0xFFA7C080), // Everforest Sage
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .piInteractiveSurface(
                depth = PiDepth.Raised,
                shape = RoundedCornerShape(PiSettingsMetrics.cardRadius),
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                borderColor = MaterialTheme.colorScheme.outlineVariant,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onOpenStudio,
            
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            PiIcons.Palette,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = palette.accent,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = tr("主题工坊", "Theme Studio"),
                                style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            PiSettingsBadge(
                                label = tr("12 套大师预设", "12 Master Presets"),
                                tone = palette.accent,
                            )
                        }
                        Text(
                            text = tr(
                                "Claude · Vesper · Flexoki · Kanagawa · Nord 等 24 款深/浅配色，支持自由调色",
                                "Claude · Vesper · Flexoki · Kanagawa · Nord (24 dark/light) + free OKHSL tuning",
                            ),
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    previewSwatches.forEach { swatch ->
                        Box(
                            modifier = Modifier
                                .size(11.dp)
                                .clip(CircleShape)
                                .background(swatch)
                                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    app.pi.ui.components.PiSecondaryButton(
                        label = tr("导入", "Import"),
                        leadingIcon = PiIcons.Upload,
                        compact = true,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        onClick = onImportTheme,
                    )
                    app.pi.ui.components.PiPrimaryButton(
                        label = tr("进入工坊", "Open Studio"),
                        compact = true,
                        onClick = onOpenStudio,
                    )
                }
            }
    }
}

/**
 * Finds the natural light/dark sibling theme when enabling system day/night auto-switching,
 * preventing dark themes from being blindly paired with themselves (e.g. `claude-dark/claude-dark`).
 */
private fun findCounterpartTheme(
    currentName: String,
    currentIsDark: Boolean,
    entries: List<PiThemeEntry>,
): String {
    val fallback = if (currentIsDark) "light" else "dark"
    val available = entries.map { it.name }.associateBy { it.lowercase() }
    val key = currentName.lowercase()
    if (key == "dark" || key == "light") return fallback

    val knownPairs = listOf(
        "claude-dark" to "claude-light",
        "vesper-dark" to "vesper-light",
        "flexoki-dark" to "flexoki-light",
        "kanagawa-wave" to "kanagawa-lotus",
        "nord-dark" to "nord-light",
        "solarized-dark" to "solarized-light",
        "ayu-dark" to "ayu-light",
        "rose-pine" to "rose-pine-dawn",
        "catppuccin-mocha" to "catppuccin-latte",
        "tokyo-night" to "tokyo-day",
        "gruvbox-dark" to "gruvbox-light",
        "everforest-dark" to "everforest-light",
        "oled-mono" to "gallery-mono",
    )
    for ((d, l) in knownPairs) {
        if (currentIsDark && key == d) available[l]?.let { return it }
        if (!currentIsDark && key == l) available[d]?.let { return it }
    }

    val suffixCandidates = if (currentIsDark) {
        listOf(
            key.replace("-dark", "-light"),
            key.replace("dark", "light"),
            key.replace("-night", "-day"),
            key.replace("night", "day"),
        )
    } else {
        listOf(
            key.replace("-light", "-dark"),
            key.replace("light", "dark"),
            key.replace("-day", "-night"),
            key.replace("day", "night"),
        )
    }
    for (candidate in suffixCandidates) {
        if (candidate != key) {
            available[candidate]?.let { return it }
        }
    }
    return fallback
}

@Composable
private fun PairSlotChip(
    label: String,
    themeName: String,
    active: Boolean,
    isLiveNow: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (active) PiTheme.palette.selectedBg else MaterialTheme.colorScheme.surfaceContainer
    val border = if (active) PiTheme.palette.accent else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = modifier
            .piInteractiveSurface(
                depth = if (active) PiDepth.Raised else PiDepth.Flat,
                shape = RoundedCornerShape(10.dp),
                containerColor = bg,
                borderColor = border,
                borderWidth = if (active) 1.5.dp else PiSpacing.hairlineThin,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = label,
                style = PiTheme.text.meta,
                color = if (active) PiTheme.palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isLiveNow) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(PiTheme.palette.success),
                )
            }
        }
        Text(
            text = themeName,
            style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FontChoiceTile(
    sample: String,
    label: String,
    fontFamily: FontFamily,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    fontFeatures: String? = null,
) {
    val bg = if (selected) PiTheme.palette.selectedBg else MaterialTheme.colorScheme.surfaceContainer
    val border = if (selected) PiTheme.palette.accent else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = modifier
            .fillMaxWidth()
            .piInteractiveSurface(
                depth = if (selected) PiDepth.Raised else PiDepth.Flat,
                shape = RoundedCornerShape(12.dp),
                containerColor = bg,
                borderColor = border,
                borderWidth = if (selected) 1.5.dp else PiSpacing.hairlineThin,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            )
            .padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
            Text(
                text = sample,
                style = PiTheme.text.prose.copy(
                    fontFamily = fontFamily,
                    fontSize = 15.5.sp,
                    lineHeight = 21.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    fontFeatureSettings = fontFeatures,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = label,
                    style = PiTheme.text.meta.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (selected) PiTheme.palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (badge != null) {
                    Text(
                        text = badge,
                        style = PiTheme.text.meta.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                        color = if (selected) PiTheme.palette.accent.copy(alpha = 0.85f) else PiTheme.palette.dim,
                        maxLines = 1,
                    )
                }
            }
    }
}

@Composable
private fun InlineSegmentRow(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    val isDark = PiTheme.isDark
    val trackBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer
    val activeBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLowest
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    val activeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.75f else 0.90f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
            .padding(
                horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                vertical = 11.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = PiType.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = subtitle,
                    style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(10.dp),
                    containerColor = trackBg,
                    borderColor = trackBorder,
                )
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            options.forEach { (wire, label) ->
                val active = wire == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (active) activeBg else Color.Transparent)
                        .border(
                            width = if (active) PiSpacing.hairlineThin else 0.dp,
                            color = if (active) activeBorder else Color.Transparent,
                            shape = RoundedCornerShape(7.dp),
                        )
                        .piClickable(
                            enabled = enabled,
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onSelect(wire) },
                        )
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = PiTheme.text.meta.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppearanceSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
            .piClickable(
                enabled = enabled,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = { onCheckedChange(!checked) },
            )
            .padding(
                horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                vertical = PiSettingsMetrics.rowPaddingVertical,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = PiType.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                modifier = Modifier.padding(top = 2.dp),
                style = PiTheme.text.meta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(PiSpacing.inline))
        PiSwitch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

/**
 * 主题导入面板：支持选择 `.json` 文件或粘贴 JSON，实时预览色板，
 * 导入时自动规范化为官方 Pi 1.6.0 Schema 并静默兼容第三方主题，不弹大段警告文字。
 */
@Composable
private fun ThemeImportSheet(
    agentDir: File,
    systemDark: Boolean,
    onImported: (themeName: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rawJson by remember { mutableStateOf("") }
    var fileNameHint by remember { mutableStateOf<String?>(null) }
    var nameOverride by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }

    val previewResult = remember(rawJson, fileNameHint, systemDark) {
        val text = rawJson.trim()
        if (text.isEmpty()) null else PiThemeLoader.previewThemeJson(text, fileNameHint, systemDark)
    }
    val preview = previewResult?.getOrNull()

    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val displayName = queryDisplayName(context, uri)?.removeSuffix(".json")
                    val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("empty")
                    displayName to text
                }
            }
            loaded.onSuccess { (name, text) ->
                fileNameHint = name
                rawJson = text
                importError = null
            }.onFailure {
                importError = tr("无法读取所选文件", "Could not read selected file")
            }
        }
    }

    app.pi.ui.components.PiSheet(onDismiss = onDismiss) {
        val sheetCardBg = app.pi.ui.components.PiSheetChromeMetrics.sheetCardBg
        val sheetPalette = PiTheme.palette
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(
                    start = PiSettingsMetrics.pageHorizontal,
                    end = PiSettingsMetrics.pageHorizontal,
                    top = PiSettingsMetrics.sheetHeadTop,
                )
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    tr("导入主题", "Import Theme"),
                    style = PiType.title,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    tr(
                        "选择 .json 文件或粘贴配色 JSON，将自动保存至 ~/.pi/agent/themes。",
                        "Pick a .json file or paste theme JSON. Saved cleanly to ~/.pi/agent/themes.",
                    ),
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Quick actions: Pick file / Paste clipboard
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                app.pi.ui.components.PiSecondaryButton(
                    label = tr("选择 .json 文件", "Pick .json"),
                    leadingIcon = PiIcons.FolderOpen,
                    onClick = { openDoc.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    modifier = Modifier.weight(1f),
                )
                app.pi.ui.components.PiSecondaryButton(
                    label = tr("粘贴剪贴板", "Paste"),
                    leadingIcon = PiIcons.Paste,
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                        if (!clip.isNullOrBlank()) {
                            rawJson = clip
                            importError = null
                        } else {
                            importError = tr("剪贴板为空", "Clipboard is empty")
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            // Live color swatch preview when JSON is valid
            if (preview != null) {
                val p = preview.palette
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = p.pageBg,
                    border = BorderStroke(PiSpacing.hairline, p.borderMuted),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = nameOverride.trim().ifEmpty { preview.name },
                                style = PiTheme.text.mono.copy(fontWeight = FontWeight.SemiBold),
                                color = p.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (preview.dark) tr("深色主题", "Dark theme") else tr("浅色主题", "Light theme"),
                                style = PiTheme.text.meta,
                                color = p.muted,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            listOf(p.cardBg, p.userMessageBg, p.accent, p.mdHeading, p.success, p.error).forEach { c ->
                                Box(
                                    Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(c)
                                        .border(0.5.dp, p.borderMuted, CircleShape),
                                )
                            }
                        }
                    }
                }
            }

            PiEditorField(
                value = nameOverride,
                onValueChange = { nameOverride = it; importError = null },
                modifier = Modifier.fillMaxWidth(),
                label = tr("主题名称（可选，默认读取 JSON 中的 name）", "Theme name (optional; defaults to JSON name)"),
                placeholder = preview?.name ?: "my-theme",
                height = PiNumberFieldHeight,
                container = sheetCardBg,
                idleBorder = sheetPalette.borderMuted,
            )

            PiEditorField(
                value = rawJson,
                onValueChange = { rawJson = it; importError = null },
                modifier = Modifier.fillMaxWidth(),
                label = tr("主题 JSON 内容", "Theme JSON"),
                placeholder = "{ \"name\": \"catppuccin\", \"colors\": { ... } }",
                singleLine = false,
                minHeight = 148.dp,
                maxLines = 10,
                contentPadding = PiFieldPaddingBlock,
                container = sheetCardBg,
                idleBorder = sheetPalette.borderMuted,
            )

            val shownError = importError ?: previewResult?.exceptionOrNull()?.message
            if (!shownError.isNullOrBlank()) {
                Text(
                    text = shownError,
                    style = PiTheme.text.meta,
                    color = PiTheme.palette.error,
                )
            }

            val canImport = preview != null && !importing
            app.pi.ui.components.PiSheetActionBar {
                app.pi.ui.components.PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                app.pi.ui.components.PiPrimaryButton(
                    label = tr("导入并应用", "Import & Apply"),
                    enabled = canImport,
                    onClick = {
                        importing = true
                        importError = null
                        val chosenName = nameOverride.trim().ifEmpty { preview?.name }
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                PiThemeLoader.importThemeJson(
                                    rawText = rawJson,
                                    agentDir = agentDir,
                                    overrideName = chosenName,
                                    systemDark = systemDark,
                                )
                            }
                            importing = false
                            res.onSuccess { imported ->
                                onImported(imported.name)
                            }.onFailure { err ->
                                importError = err.message ?: tr("导入失败", "Import failed")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(PiSettingsMetrics.sheetFooterBottom))
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()
