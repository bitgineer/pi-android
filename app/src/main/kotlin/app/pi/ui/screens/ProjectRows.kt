package app.pi.ui.screens

import app.pi.ui.components.rememberPiClipboard
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.ToolDiff
import app.pi.protocol.TranscriptItem
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiDialogBody
import app.pi.ui.components.PiDialogTitle
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiMenu
import app.pi.ui.components.PiMenuItem
import app.pi.ui.components.PiMenuPlacement
import app.pi.ui.components.PiTactile
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piIconTint
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.components.piInteractiveBackground
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.theme.LocalPiSharedScope
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSharedKeys
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.StateTone
import app.pi.ui.theme.piSharedBounds
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun FolderGlyph() {
    PiIcon(
        PiIcons.Folder,
        size = PiIconSize.Control,
        tint = PiTheme.palette.muted,
        contentDescription = null,
    )
}

internal val WS_EMPTY_DIR_TOP = 24.dp
internal val WS_EMPTY_DIR_BOTTOM = 22.dp
internal val WS_EMPTY_DIR_INSET = 16.dp
internal val WS_EMPTY_DIR_BUTTON_GAP = 14.dp
internal val WS_EMPTY_DIR_HINT_GAP = 10.dp

internal fun diffFor(
    items: List<TranscriptItem>,
    path: String,
    guestWorkspace: String = "",
): ToolDiff? = items.filterIsInstance<ToolDiff>().lastOrNull { item ->
    item.diffText.isNotBlank() && (
        item.path == path ||
            (item.path.isNotEmpty() && WorkspaceFiles.sameFile(item.path, path, guestWorkspace))
        )
}

internal class WorkspaceSessionFile(val file: File, val displayPath: String)

internal val ROOTFS_CRUMB_LABEL: String get() = tr("容器 /", "Root /")

internal enum class WorkspaceSearchScope {
    Folder,
    Names,
    Content;

    val label: String
        get() = when (this) {
            Folder -> tr("当前层", "Folder")
            Names -> tr("文件名", "Names")
            Content -> tr("搜内容", "Content")
        }
}

internal val PI_IGNORED_DIRS: Set<String> = setOf(".git", "node_modules")

internal enum class WorkspaceSort(comparatorOf: () -> Comparator<WorkspaceEntry>) {
    Name({ compareBy<WorkspaceEntry>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }) }),
    Newest({ compareByDescending<WorkspaceEntry> { it.modifiedAt }.thenBy { it.name.lowercase(Locale.ROOT) } }),
    Largest({ compareBy<WorkspaceEntry> { !it.isDirectory }.thenByDescending { it.sizeBytes } }),
    Type({
        compareBy<WorkspaceEntry>(
            { !it.isDirectory },
            { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) },
            { it.name.lowercase(Locale.ROOT) },
        )
    }),
    ;

    val label: String
        get() = when (this) {
            Name -> tr("名称", "Name")
            Newest -> tr("最近修改", "Modified")
            Largest -> tr("大小", "Size")
            Type -> tr("类型", "Type")
        }

    val comparator: Comparator<WorkspaceEntry> by lazy(comparatorOf)
}

@Composable
internal fun WorkspaceEntryRow(
    entry: WorkspaceEntry,
    sessionChanged: String?,
    diff: ToolDiff?,
    subtitlePrefix: String? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    menuRevealed: Boolean = false,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val view = LocalView.current
    val palette = PiTheme.palette
    val rowBg = if (selectionMode && selected) {
        palette.accent.copy(alpha = 0.08f)
    } else {
        Color.Transparent
    }
    Box(
        Modifier
            .fillMaxWidth()
            .background(rowBg),
    ) {
        WsRow(
            title = WorkspaceFiles.middleEllipsis(entry.name, ENTRY_NAME_MAX_CHARS),
            mono = false,
            strong = false,
            lead = {
                if (selectionMode) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                            )
                            .border(
                                width = if (selected) 0.dp else 1.5.dp,
                                color = if (selected) Color.Transparent else MaterialTheme.colorScheme.outline,
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            PiIcon(
                                icon = PiIcons.Check,
                                size = PiIconSize.Inline,
                                tint = MaterialTheme.colorScheme.surface,
                                contentDescription = tr("已选中", "Selected"),
                            )
                        }
                    }
                } else {
                    EntryGlyph(entry.kind, entry.name)
                }
            },
            leadSize = 38.dp,
            leadBackground = if (selectionMode) Color.Transparent else entryIconContainer(entry.kind, entry.name),
            leadBorderColor = if (selectionMode) null else entryIconBorder(entry.kind, entry.name),
            badge = if (sessionChanged != null && !selectionMode) {
                {
                    WsBadge(text = tr("已改", "Edited"), tone = StateTone.Accent, dot = true)
                }
            } else {
                null
            },
            meta = buildString {
                if (!subtitlePrefix.isNullOrEmpty()) append(subtitlePrefix).append(" · ")
                if (entry.isDirectory) {
                    val countText = if (entry.childCountCapped) "${entry.childCount}+" else "${entry.childCount}"
                    append(
                        tr(
                            "${countText}项 · ${relativeTime(entry.modifiedAt)}",
                            "$countText ${if (entry.childCount == 1 && !entry.childCountCapped) "item" else "items"} · ${relativeTime(entry.modifiedAt)}",
                        ),
                    )
                } else {
                    append(WorkspaceFiles.formatSize(entry.sizeBytes))
                    append(" · ")
                    append(relativeTime(entry.modifiedAt))
                }
            },
            value = if (!selectionMode && diff != null && (diff.added > 0 || diff.removed > 0)) {
                {
                    val pillShape = RoundedCornerShape(999.dp)
                    Row(
                        modifier = Modifier
                            .clip(pillShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f))
                            .border(
                                width = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                shape = pillShape,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.badgeGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (diff.added > 0) {
                            Text(
                                "+${diff.added}",
                                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                                color = palette.toolDiffAdded,
                                maxLines = 1,
                            )
                        }
                        if (diff.removed > 0) {
                            Text(
                                "−${diff.removed}",
                                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                                color = palette.toolDiffRemoved,
                                maxLines = 1,
                            )
                        }
                    }
                }
            } else {
                null
            },
            trail = if (selectionMode) null else { { WsMoreButton(onClick = onMenu) } },
            onClick = {
                if (selectionMode) PiTactile.tick(view)
                onOpen()
            },
            onLongClick = if (onLongPress != null) {
                {
                    PiTactile.longPress(view)
                    onLongPress()
                }
            } else {
                null
            },
        )
    }
}

@Composable
internal fun ContentSearchHitRow(
    hit: ContentHit,
    menuRevealed: Boolean = false,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val palette = PiTheme.palette
    val parentDir = hit.path.substringBeforeLast('/', "").ifEmpty { null }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onOpen,
            )
            .padding(
                start = PiSettingsMetrics.rowPaddingHorizontal,
                end = 8.dp,
                top = 10.dp,
                bottom = 10.dp,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.rowGap),
        ) {
            val hitTileShape = RoundedCornerShape(10.dp)
            Box(
                modifier = Modifier
                    .size(PiSpacing.glyphBox)
                    .clip(hitTileShape)
                    .background(entryIconContainer(hit.entry.kind, hit.entry.name))
                    .border(0.5.dp, entryIconBorder(hit.entry.kind, hit.entry.name), hitTileShape),
                contentAlignment = Alignment.Center,
            ) {
                EntryGlyph(hit.entry.kind, hit.entry.name)
            }
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = WorkspaceFiles.middleEllipsis(hit.entry.name, ENTRY_NAME_MAX_CHARS),
                        modifier = Modifier.weight(1f, fill = false),
                        style = PiType.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "L${hit.lineNumber}",
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                        style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        maxLines = 1,
                    )
                }
                if (parentDir != null) {
                    Text(
                        text = parentDir,
                        modifier = Modifier.padding(top = 1.dp),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            WsMoreButton(onClick = onMenu)
        }
        Text(
            text = hit.preview,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = PiSpacing.glyphBox + PiSettingsMetrics.rowGap, end = 6.dp, top = 5.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(8.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
                )
                .padding(horizontal = 8.dp, vertical = 5.dp),
            style = PiTheme.text.monoSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun WorkspaceFilterField(
    value: String,
    onChange: (String) -> Unit,
    searchScope: WorkspaceSearchScope? = null,
    onSelectScope: ((WorkspaceSearchScope) -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val view = LocalView.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = PiSettingsMetrics.pageHorizontal,
                vertical = 6.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(12.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f),
                    borderWidth = PiSpacing.hairlineThin,
                ),
            propagateMinConstraints = true,
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiIcon(
                    PiIcons.Search,
                    size = PiIconSize.Control,
                    tint = palette.muted,
                    contentDescription = null,
                )
                app.pi.ui.components.PiStateBasicTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = PiTheme.text.prose.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (value.isEmpty()) {
                                Text(
                                    when (searchScope) {
                                        WorkspaceSearchScope.Names -> tr("全项目递归搜索文件名…", "Search file names across project…")
                                        WorkspaceSearchScope.Content -> tr("搜索项目内文本文件内容…", "Search text inside project files…")
                                        else -> tr("筛选当前目录的文件名…", "Filter files in this folder…")
                                    },
                                    style = PiTheme.text.prose,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
                if (value.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .piClickable(
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) { onChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(
                            PiIcons.Close,
                            size = PiIconSize.Control,
                            tint = palette.muted,
                            contentDescription = tr("清除筛选", "Clear filter"),
                        )
                    }
                }
            }
        }
        if (searchScope != null && onSelectScope != null) {
            val trackBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer
            val activeBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
            val trackBorder = palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f)
            val activeBorder = palette.borderMuted.copy(alpha = if (isDark) 0.75f else 0.90f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(10.dp),
                        containerColor = trackBg,
                        borderColor = trackBorder,
                        borderWidth = PiSpacing.hairlineThin,
                    ),
                propagateMinConstraints = true,
            ) {
                Row(
                    modifier = Modifier.padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    WorkspaceSearchScope.entries.forEach { scope ->
                        val active = scope == searchScope
                        val tabBg by animateColorAsState(
                            targetValue = if (active) activeBg else Color.Transparent,
                            animationSpec = PiMotion.tweenQuick(),
                            label = "ws-scope-bg",
                        )
                        val tabText by animateColorAsState(
                            targetValue = if (active) MaterialTheme.colorScheme.onSurface else palette.muted,
                            animationSpec = PiMotion.tweenQuick(),
                            label = "ws-scope-fg",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .piInteractiveSurface(
                                    depth = if (active) PiDepth.Raised else PiDepth.Flat,
                                    shape = RoundedCornerShape(7.dp),
                                    containerColor = tabBg,
                                    borderColor = if (active) activeBorder else null,
                                    borderWidth = if (active) PiSpacing.hairlineThin else 0.dp,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.None,
                                
                                ) {
                                    if (!active) {
                                        PiTactile.tick(view)
                                        onSelectScope(scope)
                                    }
                                },
                            propagateMinConstraints = true,
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = scope.label,
                                    style = PiTheme.text.meta.copy(
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = tabText,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The screen's one focal point: which project you are in.
 *
 * The identity line used to be a name stacked on a full absolute path, and the
 * path (`设备 · /workspace/pi/workspaces/work…`) was both the longest and the
 * greyest thing in the bar — it pushed the project name into a corner and still
 * got truncated. The path now shows only its last two segments (the part that
 * actually differs between two projects), the full path is one tap away, and the
 * project itself gets the accent tile so the eye lands on it first.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun ProjectTopBarSwitcher(
    workspaceName: String,
    relativePath: String,
    isExternal: Boolean,
    trustLabel: String?,
    trustTrusted: Boolean?,
    onSwitchProject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val trustDotColor = when {
        trustLabel == null -> null
        trustTrusted == true -> palette.success
        trustTrusted == false -> palette.error
        else -> palette.warning
    }
    val scopePrefix = if (isExternal) tr("设备", "Device") else tr("沙盒", "Sandbox")
    val segments = remember(relativePath) { relativePath.split('/').filter { it.isNotEmpty() } }
    val shortPath = remember(segments) {
        if (segments.size <= 2) segments.joinToString("/") else "…/" + segments.takeLast(2).joinToString("/")
    }
    var fullPathOpen by remember { mutableStateOf(false) }
    val clipboard = rememberPiClipboard()
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PiSpacing.inline),
    ) {
        PiIconTile(
            icon = PiIcons.FolderOpen,
            size = PiSpacing.glyphBox,
            iconSize = PiIconSize.Inline.glyph,
            tone = palette.accent,
            shape = PiShapes.card,
            modifier = Modifier
                .clip(PiShapes.card)
                .piClickable(
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.Click,
                    indication = null,
                    onClickLabel = tr("切换项目", "Switch Project"),
                    onClick = onSwitchProject,
                ),
        )
        Column(verticalArrangement = Arrangement.spacedBy(PiSpacing.tiny)) {
            Row(
                modifier = Modifier
                    .clip(PiShapes.tag)
                    .piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Click,
                        indication = null,
                        onClickLabel = tr("切换项目", "Switch Project"),
                        onClick = onSwitchProject,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PiSpacing.small),
            ) {
                val sharedScope = LocalPiSharedScope.current
                Text(
                    text = workspaceName,
                    style = PiType.topBarTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .then(
                            if (sharedScope != null && workspaceName.isNotBlank()) {
                                with(sharedScope.shared) {
                                    piSharedBounds(
                                        PiSharedKeys.projectTitle(workspaceName),
                                        sharedScope.visibility,
                                    )
                                }
                            } else {
                                Modifier
                            },
                        )
                        .semantics {
                            heading()
                            testTag = "project_title"
                        },
                )
                if (trustDotColor != null) {
                    Box(
                        modifier = Modifier
                            .size(PiSpacing.gutter)
                            .clip(CircleShape)
                            .background(trustDotColor),
                    )
                }
                PiIcon(
                    icon = PiIcons.ChevronDown,
                    size = PiIconSize.Control,
                    tint = palette.muted,
                    contentDescription = tr("切换项目", "Switch Project"),
                )
            }
            Text(
                text = "$scopePrefix · $shortPath",
                modifier = Modifier
                    .clip(PiShapes.tag)
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        indication = null,
                    ) { fullPathOpen = true },
                style = PiTheme.text.monoSmall,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (fullPathOpen) {
        PiDialog(onDismissRequest = { fullPathOpen = false }) {
            PiDialogTitle(title = tr("完整路径", "Full path"))
            PiDialogBody(relativePath, mono = true)
            PiDialogActions {
                PiDialogAction(
                    label = tr("关闭", "Close"),
                    primary = false,
                    onClick = { fullPathOpen = false },
                )
                PiDialogAction(
                    label = tr("复制路径", "Copy Path"),
                    primary = true,
                    onClick = {
                        clipboard.copy(relativePath)
                        fullPathOpen = false
                    },
                )
            }
        }
    }
}

/**
 * Compact single-row file toolbar: count, on-demand Session Changes pill (only when > 0),
 * multi-select, dotfiles visibility, sort dropdown, and search toggle.
 */
@Composable
internal fun WorkspaceInlineSearchSortBar(
    fileCount: Int?,
    changedCount: Int,
    onOpenChanges: () -> Unit,
    sortMode: WorkspaceSort,
    sortMenuExpanded: Boolean,
    onSortMenuToggle: (Boolean) -> Unit,
    onSelectSort: (WorkspaceSort) -> Unit,
    showIgnored: Boolean,
    onToggleIgnored: () -> Unit,
    hideDotFiles: Boolean,
    onToggleDotFiles: () -> Unit,
    filterOpen: Boolean,
    filterActive: Boolean,
    onToggleFilter: () -> Unit,
    selectionMode: Boolean = false,
    selectedCount: Int = 0,
    allSelected: Boolean = false,
    onToggleSelectionMode: (() -> Unit)? = null,
    onSelectAll: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = PiSettingsMetrics.pageHorizontal + 2.dp,
                end = PiSettingsMetrics.pageHorizontal - 2.dp,
                top = 10.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (selectionMode) {
            Text(
                text = tr("已选 $selectedCount 项", "$selectedCount selected"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            if (onSelectAll != null) {
                WsChip(
                    text = if (allSelected) tr("取消全选", "Deselect all") else tr("全选", "Select all"),
                    solid = false,
                    onClick = onSelectAll,
                )
            }
            if (onToggleSelectionMode != null) {
                WsChip(
                    text = tr("完成", "Done"),
                    solid = true,
                    onClick = onToggleSelectionMode,
                )
            }
            return
        }
        Text(
            text = tr("文件", "Files"),
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = palette.muted,
            maxLines = 1,
        )
        if (fileCount != null) {
            Text(
                text = "$fileCount",
                style = PiTheme.text.monoSmall,
                color = palette.dim,
                maxLines = 1,
            )
        }
        if (changedCount > 0) {
            Box(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .piInteractiveSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(999.dp),
                        containerColor = palette.accent.copy(alpha = 0.12f),
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                        onClick = onOpenChanges,
                    
                    ),
                propagateMinConstraints = true,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PiIcon(
                        icon = PiIcons.EditNote,
                        size = PiIconSize.Inline,
                        tint = palette.accent,
                        contentDescription = null,
                    )
                    Text(
                        text = tr("改动 $changedCount", "$changedCount edited"),
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        if (onToggleSelectionMode != null && (fileCount ?: 0) > 0) {
            ToolbarIconButton(
                icon = PiIcons.Checklist,
                contentDescription = tr("多选文件", "Select multiple files"),
                active = false,
                onClick = onToggleSelectionMode,
            )
        }
        ToolbarIconButton(
            icon = if (hideDotFiles) PiIcons.VisibilityOff else PiIcons.Visibility,
            contentDescription = if (hideDotFiles) {
                tr("显示隐藏文件", "Show hidden files")
            } else {
                tr("隐藏点文件", "Hide dotfiles")
            },
            active = hideDotFiles,
            onClick = onToggleDotFiles,
        )
        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                    ) { onSortMenuToggle(true) }
                    .padding(horizontal = 7.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = sortMode.label,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                )
                PiIcon(
                    icon = PiIcons.ChevronDown,
                    size = PiIconSize.Inline,
                    tint = palette.muted,
                    contentDescription = tr("排序方式", "Sort order"),
                )
            }
            if (sortMenuExpanded) PiMenu(
                expanded = true,
                onDismiss = { onSortMenuToggle(false) },
                placement = PiMenuPlacement.Below,
                items = WorkspaceSort.entries.map { mode ->
                    PiMenuItem(mode.label) {
                        onSelectSort(mode)
                        onSortMenuToggle(false)
                    }
                } + PiMenuItem(
                    if (showIgnored) tr("收起 .git / node_modules", "Hide .git / node_modules")
                    else tr("显示 .git / node_modules", "Show .git / node_modules"),
                ) {
                    onToggleIgnored()
                    onSortMenuToggle(false)
                },
            )
        }
        ToolbarIconButton(
            icon = PiIcons.Search,
            contentDescription = tr("搜索文件与内容", "Search files & content"),
            active = filterOpen || filterActive,
            onClick = onToggleFilter,
        )
    }
}

@Composable
private fun ToolbarIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val bgColor by animateColorAsState(
        targetValue = if (active) palette.accent.copy(alpha = 0.12f) else Color.Transparent,
        animationSpec = PiMotion.tweenQuick(),
        label = "ws-toolbar-bg",
    )
    Box(
        modifier = Modifier
            .size(34.dp)
            .piInteractiveBackground(
                color = bgColor,
                shape = RoundedCornerShape(9.dp),
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PiIcon(
            icon = icon,
            size = PiIconSize.Control,
            tint = if (active) palette.accent else palette.muted,
            contentDescription = contentDescription,
        )
    }
}

@Composable
internal fun ProjectConfigQuickCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tone: androidx.compose.ui.graphics.Color? = null,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = modifier
            .piInteractiveSurface(
                depth = PiDepth.Raised,
                shape = PiShapes.card,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = palette.borderMuted.copy(alpha = 0.45f),
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            
            ),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier.padding(PiSpacing.cardPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PiSpacing.inner),
        ) {
            PiIconTile(
                icon = icon,
                size = PiSpacing.glyphBox,
                iconSize = PiIconSize.Control.glyph,
                tone = tone,
                shape = PiShapes.card,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(PiSpacing.tiny),
            ) {
                Text(
                    text = title,
                    style = PiType.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PiIcon(
                icon = PiIcons.ChevronRight,
                size = PiIconSize.Control,
                tint = palette.dim,
                contentDescription = null,
            )
        }
    }
}

/** Sticky full-width M3 path bar directly beneath `PiTopBar`. */
@Composable
internal fun WorkspacePathBar(
    workspaceName: String,
    inside: Boolean,
    homeSize: Int,
    crumbs: List<String>,
    rootLabel: String,
    locationLabel: String,
    canSetAsProject: Boolean,
    scrolled: Boolean = false,
    onUp: () -> Unit,
    onOpenLocations: () -> Unit,
    onHome: () -> Unit,
    onGo: (Int) -> Unit,
    onSetAsProject: () -> Unit,
) {
    val palette = PiTheme.palette
    val scroll = rememberScrollState()
    val atRoot = inside && crumbs.size == homeSize
    val canStepUp = crumbs.isNotEmpty()
    val hairlineColor = palette.borderMuted.copy(alpha = if (scrolled) 0.65f else 0.35f)

    LaunchedEffect(crumbs, locationLabel) {
        delay(40)
        scroll.animateScrollTo(scroll.maxValue)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.pageBg)
            .drawBehind {
                val strokePx = PiSpacing.hairlineThin.toPx()
                drawLine(
                    color = hairlineColor,
                    start = Offset(0f, size.height - strokePx / 2f),
                    end = Offset(size.width, size.height - strokePx / 2f),
                    strokeWidth = strokePx,
                )
            }
            .padding(
                start = PiSettingsMetrics.pageHorizontal,
                end = PiSettingsMetrics.pageHorizontal,
                top = 4.dp,
                bottom = 8.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (canStepUp) {
            PathBarIconButton(
                icon = PiIcons.ArrowUp,
                description = tr("返回上一级目录", "Up one folder"),
                emphasize = true,
                onClick = onUp,
            )
        }

        val locShape = RoundedCornerShape(9.dp)
        Row(
            modifier = Modifier
                .heightIn(min = 30.dp)
                .piInteractiveSurface(
                    depth = PiDepth.Flat,
                    shape = locShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.Tick,
                    onClick = onOpenLocations,
                
                )
                .padding(start = 9.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = locationLabel,
                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            PiIcon(
                icon = PiIcons.ChevronDown,
                size = PiIconSize.Inline,
                tint = palette.muted,
                contentDescription = tr("快速跳转位置", "Jump to location"),
            )
        }

        if (!atRoot) {
            PathBarIconButton(
                icon = PiIcons.Home,
                description = tr("回到当前项目", "Back to project root"),
                emphasize = false,
                onClick = onHome,
            )
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sep: @Composable () -> Unit = {
                Text(
                    "/",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = PiTheme.text.monoSmall,
                    color = palette.dim,
                    maxLines = 1,
                )
            }
            if (inside) {
                Crumb(
                    text = workspaceName,
                    mono = false,
                    current = atRoot,
                    onClick = onHome,
                )
                crumbs.drop(homeSize).forEachIndexed { i, segment ->
                    sep()
                    Crumb(
                        text = segment,
                        mono = true,
                        current = homeSize + i == crumbs.lastIndex,
                        onClick = { onGo(homeSize + i + 1) },
                    )
                }
            } else {
                Crumb(text = rootLabel, mono = true, current = crumbs.isEmpty(), onClick = { onGo(0) })
                crumbs.forEachIndexed { i, segment ->
                    sep()
                    Crumb(
                        text = segment,
                        mono = true,
                        current = i == crumbs.lastIndex,
                        onClick = { onGo(i + 1) },
                    )
                }
            }
        }

        if (canSetAsProject) {
            WsChip(
                text = tr("设为项目", "Set Project"),
                solid = true,
                onClick = onSetAsProject,
            )
        }
    }
}

@Composable
private fun Crumb(text: String, mono: Boolean, current: Boolean, onClick: () -> Unit) {
    Text(
        text,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .then(
                if (current) {
                    Modifier
                } else {
                    Modifier.piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Click,
                        onClick = onClick,
                    )
                },
            )
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .widthIn(max = CRUMB_MAX_WIDTH),
        style = (if (mono) PiTheme.text.monoSmall else PiTheme.text.meta).let {
            if (current) it.copy(fontWeight = FontWeight.SemiBold) else it
        },
        color = if (current) MaterialTheme.colorScheme.onSurface else PiTheme.palette.muted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private val CRUMB_MAX_WIDTH = 170.dp

@Composable
private fun PathBarIconButton(
    icon: ImageVector,
    description: String,
    emphasize: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(30.dp)
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = RoundedCornerShape(9.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            ),
        contentAlignment = Alignment.Center,
    ) {
        PiIcon(
            icon,
            size = PiIconSize.Control,
            tint = if (emphasize) MaterialTheme.colorScheme.onSurface else PiTheme.palette.muted,
            contentDescription = description,
        )
    }
}

private const val ENTRY_NAME_MAX_CHARS = 30

private val CODE_EXTS = setOf(
    "kt", "kts", "java", "ts", "tsx", "js", "mjs", "cjs", "jsx", "py", "rs", "go",
    "c", "h", "cpp", "hpp", "cc", "sh", "bash", "zsh", "css", "scss", "sql", "rb", "php", "swift", "dart",
)
private val CONFIG_EXTS = setOf("json", "jsonc", "yaml", "yml", "toml", "xml", "properties", "gradle", "env", "ini", "lock")
private val DOC_EXTS = setOf("md", "markdown", "mdx", "txt", "rst")
private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk", "aar")
private val AUDIO_ICON_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")

/**
 * One colour per *kind of thing*, so a directory listing can be read by hue
 * before it is read by name.
 *
 * The tints used to be four hand-picked hexes (an amber folder, a tan archive, a
 * salmon PDF) that had nothing to do with the app's own palette — the amber
 * folder in particular fought the blue accent on every other surface. Every entry
 * is now a theme token, so a user-authored pi theme recolours the file browser
 * along with everything else, and the hues are spread as far apart as the palette
 * allows: blue for where you can go, purple for code, green for config, amber for
 * media, red for a PDF, and neutral ink for everything that is just text.
 */
@Composable
private fun entryIconTint(kind: WorkspaceEntryKind, name: String): Color {
    val palette = PiTheme.palette
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    return when {
        kind == WorkspaceEntryKind.Directory -> palette.accent
        kind == WorkspaceEntryKind.Pdf -> palette.error
        kind == WorkspaceEntryKind.Image || kind == WorkspaceEntryKind.Svg -> palette.success
        kind == WorkspaceEntryKind.Media && ext in AUDIO_ICON_EXTS -> palette.syntaxKeyword
        kind == WorkspaceEntryKind.Media || kind == WorkspaceEntryKind.Html -> palette.warning
        kind == WorkspaceEntryKind.Archive || ext in ARCHIVE_EXTS -> palette.muted
        kind == WorkspaceEntryKind.Binary -> palette.dim
        ext in CODE_EXTS -> palette.syntaxFunction
        ext in CONFIG_EXTS -> palette.syntaxString
        else -> piIconTint()
    }
}

@Composable
private fun entryIconContainer(kind: WorkspaceEntryKind, name: String): Color {
    val isDark = PiTheme.isDark
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val isNeutral = kind == WorkspaceEntryKind.Archive ||
        ext in ARCHIVE_EXTS ||
        kind == WorkspaceEntryKind.Binary ||
        (kind == WorkspaceEntryKind.Text && ext !in CODE_EXTS && ext !in CONFIG_EXTS)
    return if (isNeutral) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = if (isDark) 0.70f else 0.72f)
    } else {
        entryIconTint(kind, name).copy(alpha = if (isDark) 0.17f else 0.11f)
    }
}

@Composable
private fun entryIconBorder(kind: WorkspaceEntryKind, name: String): Color {
    val isDark = PiTheme.isDark
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val isNeutral = kind == WorkspaceEntryKind.Archive ||
        ext in ARCHIVE_EXTS ||
        kind == WorkspaceEntryKind.Binary ||
        (kind == WorkspaceEntryKind.Text && ext !in CODE_EXTS && ext !in CONFIG_EXTS)
    return if (isNeutral) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.35f else 0.45f)
    } else {
        entryIconTint(kind, name).copy(alpha = if (isDark) 0.24f else 0.16f)
    }
}

@Composable
internal fun EntryGlyph(kind: WorkspaceEntryKind, name: String = "") {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val tint = entryIconTint(kind, name)
    when {
        kind == WorkspaceEntryKind.Directory -> PiIcon(
            PiIcons.Folder,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Pdf -> PiIcon(
            PiIcons.FileText,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Svg -> PiIcon(
            PiIcons.Draw,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Archive || ext in ARCHIVE_EXTS -> PiIcon(
            PiIcons.FolderZip,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Binary -> PiIcon(
            icon = WsBinaryFileGlyph,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Image -> PiIcon(
            PiIcons.Image,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Media -> PiIcon(
            if (ext in AUDIO_ICON_EXTS) PiIcons.Audio else PiIcons.Movie,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        kind == WorkspaceEntryKind.Html -> PiIcon(
            PiIcons.Language,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        ext in DOC_EXTS -> PiIcon(
            PiIcons.FileText,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        ext in CONFIG_EXTS -> PiIcon(
            PiIcons.Data,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        ext in CODE_EXTS -> PiIcon(
            PiIcons.Code,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )

        else -> PiIcon(
            PiIcons.File,
            size = PiIconSize.Control,
            tint = tint,
            contentDescription = null,
        )
    }
}
