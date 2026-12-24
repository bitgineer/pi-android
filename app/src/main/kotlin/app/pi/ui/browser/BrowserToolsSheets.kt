package app.pi.ui.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.BrowserDownloadNotice
import app.pi.bridge.BrowserSearchEngine
import app.pi.bridge.BrowserUiState
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiSheetChromeMetrics
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Full-featured Download Manager bottom sheet backed by [HeadlessBrowserEngine.getRecentDownloadNotices].
 * Supports live progress/speed, Open, Share, Save to `/sdcard/Download`, and Cancel.
 */
@Composable
internal fun BrowserDownloadsSheet(
    uiState: BrowserUiState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette
    var refreshTick by remember { mutableIntStateOf(0) }
    val downloads = remember(uiState.latestDownload, uiState.recentDownloadCount, refreshTick) {
        HeadlessBrowserEngine.getRecentDownloadNotices()
    }

    PiSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = palette.accent,
                )
                Text(
                    text = tr("下载管理", "Downloads"),
                    style = PiType.title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = tr("${downloads.size} 项", "${downloads.size} items"),
                    style = PiType.label,
                    color = palette.muted,
                )
                SheetSmallIconButton(
                    icon = PiIcons.Close,
                    contentDescription = tr("关闭", "Close"),
                    onClick = onDismiss,
                )
            }

            PiHairline()

            if (downloads.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tr("本次会话还没有下载文件", "No downloads yet in this session"),
                        style = PiType.caption,
                        color = palette.muted,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(downloads, key = { it.id }) { item ->
                        DownloadManagerRow(
                            notice = item,
                            onCancel = {
                                HeadlessBrowserEngine.cancelDownload(item.id)
                                refreshTick++
                            },
                            onOpen = {
                                HeadlessBrowserEngine.openDownloadById(context, item.id)
                            },
                            onShare = {
                                HeadlessBrowserEngine.shareDownloadById(context, item.id)
                            },
                            onExport = {
                                scope.launch(Dispatchers.IO) {
                                    HeadlessBrowserEngine.exportDownloadToPublic(context, item.id)
                                    refreshTick++
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadManagerRow(
    notice: BrowserDownloadNotice,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onExport: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDownloading = notice.status == "downloading"
    val isCompleted = notice.status == "completed"
    val isFailed = notice.status == "failed"
    val isCancelled = notice.status == "cancelled"
    val tone = when {
        isFailed -> palette.error
        isCancelled -> palette.warning
        isCompleted -> palette.success
        else -> palette.accent
    }
    val subline = when {
        isFailed -> notice.error ?: tr("下载失败", "Download failed")
        isCancelled -> tr("已取消", "Cancelled")
        isCompleted -> buildString {
            append(formatBrowserByteSize(notice.bytes))
            if (notice.exportedToPublic) {
                append(tr(" · 已保存到手机下载", " · Saved to Downloads"))
            } else if (notice.targetLabel.isNotBlank()) {
                append(" · ").append(notice.targetLabel)
            }
        }
        else -> buildString {
            append(formatBrowserByteSize(notice.bytes))
            if (notice.totalBytes > 0L) {
                append(" / ").append(formatBrowserByteSize(notice.totalBytes))
            }
            if (notice.progressPercent in 0..100) {
                append(" (${notice.progressPercent}%)")
            }
            if (notice.speedBytesPerSec > 0L) {
                append(" · ").append(formatBrowserByteSize(notice.speedBytesPerSec)).append("/s")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PiShapes.card)
            .background(PiSheetChromeMetrics.sheetCardBg)
            .border(0.5.dp, palette.border.copy(alpha = 0.28f), PiShapes.card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = when {
                        isFailed -> PiIcons.Error
                        isCancelled -> PiIcons.Close
                        isCompleted -> PiIcons.Check
                        else -> PiIcons.Download
                    },
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = tone,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = notice.filename,
                    style = PiType.caption.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subline,
                    style = PiType.label,
                    color = if (isFailed) palette.error else palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (isDownloading) {
            val fraction = (notice.progressPercent.coerceIn(0, 100) / 100f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.border.copy(alpha = 0.35f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(if (notice.progressPercent >= 0) fraction.coerceAtLeast(0.06f) else 0.35f)
                        .height(3.dp)
                        .background(palette.accent),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isDownloading) {
                SheetActionPill(
                    label = tr("取消下载", "Cancel"),
                    tint = palette.error,
                    onClick = onCancel,
                )
            } else if (isCompleted) {
                SheetActionPill(
                    label = tr("打开", "Open"),
                    tint = palette.accent,
                    onClick = onOpen,
                )
                SheetActionPill(
                    label = tr("分享", "Share"),
                    tint = palette.text,
                    onClick = onShare,
                )
                if (!notice.exportedToPublic) {
                    SheetActionPill(
                        label = tr("存到下载", "Save"),
                        tint = palette.success,
                        onClick = onExport,
                    )
                }
            }
        }
    }
}

/**
 * DevTools Lite bottom sheet: Console logs, Network waterfall entries, Cookies & Perf Vitals
 * (HTTP status, FCP, LCP, Isolated World indicator).
 */
@Composable
internal fun BrowserDevToolsSheet(
    sessionId: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = PiTheme.palette
    var selectedTab by remember { mutableIntStateOf(0) } // 0=Console, 1=Network, 2=Cookies
    var refreshTick by remember { mutableIntStateOf(0) }
    var copiedCookies by remember { mutableStateOf(false) }

    LaunchedEffect(copiedCookies) {
        if (copiedCookies) {
            delay(1_400L)
            copiedCookies = false
        }
    }

    val snapshot = remember(sessionId, refreshTick) {
        HeadlessBrowserEngine.getSessionDevToolsSnapshot(sessionId)
    }
    val httpStatus = snapshot.optInt("httpStatus", 0)
    val fcpMs = snapshot.optLong("fcpMs", 0L)
    val lcpMs = snapshot.optLong("lcpMs", 0L)
    val isolatedWorld = snapshot.optBoolean("isolatedWorld", false)
    val consoleEntries = remember(snapshot) { jsonArrayToObjects(snapshot.optJSONArray("console")).asReversed() }
    val networkEntries = remember(snapshot) { jsonArrayToObjects(snapshot.optJSONArray("network")).asReversed() }
    val rawCookies = snapshot.optString("cookies", "")
    val cookiePairs = remember(rawCookies) {
        rawCookies.split(';').mapNotNull { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val idx = trimmed.indexOf('=')
            if (idx > 0) trimmed.substring(0, idx).trim() to trimmed.substring(idx + 1).trim()
            else trimmed to ""
        }
    }

    PiSheet(onDismiss = onDismiss, fullHeight = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Code,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = palette.accent,
                )
                Text(
                    text = tr("开发者检查器", "DevTools Lite"),
                    style = PiType.title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                SheetSmallIconButton(
                    icon = PiIcons.Refresh,
                    contentDescription = tr("刷新", "Refresh"),
                    onClick = { refreshTick++ },
                )
                SheetSmallIconButton(
                    icon = PiIcons.Close,
                    contentDescription = tr("关闭", "Close"),
                    onClick = onDismiss,
                )
            }

            // Telemetry pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (httpStatus > 0) {
                    val statusColor = when {
                        httpStatus in 200..299 -> palette.success
                        httpStatus in 300..499 -> palette.warning
                        else -> palette.error
                    }
                    DevToolsBadge(text = "HTTP $httpStatus", tint = statusColor)
                }
                if (fcpMs > 0L) {
                    DevToolsBadge(text = "FCP ${fcpMs}ms", tint = palette.accent)
                }
                if (lcpMs > 0L) {
                    DevToolsBadge(text = "LCP ${lcpMs}ms", tint = palette.accent)
                }
                DevToolsBadge(
                    text = if (isolatedWorld) tr("隔离世界", "Isolated") else tr("兼容模式", "Compat"),
                    tint = if (isolatedWorld) palette.success else palette.muted,
                )
            }

            // Segmented tab switcher
            val tabs = listOf(
                tr("控制台 (${consoleEntries.size})", "Console (${consoleEntries.size})"),
                tr("网络 (${networkEntries.size})", "Network (${networkEntries.size})"),
                tr("Cookie (${cookiePairs.size})", "Cookies (${cookiePairs.size})"),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PiShapes.control)
                    .background(PiSheetChromeMetrics.sheetControlBg)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                tabs.forEachIndexed { idx, label ->
                    val active = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clip(PiShapes.controlInner)
                            .background(
                                if (active) MaterialTheme.colorScheme.surfaceContainerLowest else Color.Transparent,
                            )
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Tick,
                                onClick = { selectedTab = idx },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = PiType.label.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (active) palette.accent else palette.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            PiHairline()

            when (selectedTab) {
                0 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        SheetActionPill(
                            label = tr("清空控制台", "Clear console"),
                            tint = palette.muted,
                            onClick = {
                                HeadlessBrowserEngine.clearSessionConsole(sessionId)
                                refreshTick++
                            },
                        )
                    }
                    if (consoleEntries.isEmpty()) {
                        DevToolsEmpty(tr("暂无控制台日志", "No console messages recorded"))
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(consoleEntries) { item ->
                                val level = item.optString("level", "log").uppercase()
                                val msg = item.optString("message", "")
                                val src = item.optString("source", "")
                                val line = item.optInt("line", 0)
                                val tone = when {
                                    level.contains("ERR") -> palette.error
                                    level.contains("WARN") -> palette.warning
                                    else -> palette.accent
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(PiShapes.controlInner)
                                        .background(PiSheetChromeMetrics.sheetCardBg)
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        DevToolsBadge(text = level.take(5), tint = tone)
                                        if (src.isNotBlank()) {
                                            Text(
                                                text = if (line > 0) "${src.substringAfterLast('/')}:$line" else src.substringAfterLast('/'),
                                                style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                                                color = palette.muted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Text(
                                        text = msg,
                                        style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                                        color = palette.text,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                1 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        SheetActionPill(
                            label = tr("清空网络记录", "Clear network"),
                            tint = palette.muted,
                            onClick = {
                                HeadlessBrowserEngine.clearSessionNetwork(sessionId)
                                refreshTick++
                            },
                        )
                    }
                    if (networkEntries.isEmpty()) {
                        DevToolsEmpty(tr("暂无网络请求记录", "No network requests captured"))
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(networkEntries) { item ->
                                val method = item.optString("method", "GET")
                                val status = item.optInt("status", 0)
                                val url = item.optString("url", "")
                                val dur = item.optLong("durationMs", 0L)
                                val failed = item.optBoolean("failed", false)
                                val tone = when {
                                    failed || status >= 500 -> palette.error
                                    status >= 400 -> palette.warning
                                    status in 200..299 -> palette.success
                                    else -> palette.muted
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(PiShapes.controlInner)
                                        .background(PiSheetChromeMetrics.sheetCardBg)
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        DevToolsBadge(text = method, tint = palette.accent)
                                        DevToolsBadge(
                                            text = if (status > 0) status.toString() else if (failed) "ERR" else "…",
                                            tint = tone,
                                        )
                                        Spacer(Modifier.weight(1f))
                                        if (dur > 0L) {
                                            Text(
                                                text = "${dur}ms",
                                                style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                                                color = palette.muted,
                                            )
                                        }
                                    }
                                    Text(
                                        text = url,
                                        style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                                        color = palette.text,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (rawCookies.isNotBlank()) {
                            SheetActionPill(
                                label = if (copiedCookies) tr("已复制", "Copied") else tr("复制全部 Cookie", "Copy Cookies"),
                                tint = palette.accent,
                                onClick = {
                                    copyBrowserTextToClipboard(context, "Cookies", rawCookies)
                                    copiedCookies = true
                                },
                            )
                        }
                    }
                    if (cookiePairs.isEmpty()) {
                        DevToolsEmpty(tr("当前页面没有可见 Cookie", "No cookies for this origin"))
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(cookiePairs) { (k, v) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(PiShapes.controlInner)
                                        .background(PiSheetChromeMetrics.sheetCardBg)
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = k,
                                        style = PiType.label.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 11.sp,
                                        ),
                                        color = palette.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(0.4f),
                                    )
                                    Text(
                                        text = v.ifEmpty { "(empty)" },
                                        style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                                        color = palette.text,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(0.6f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact Search Engine picker sheet for omnibox plain-text queries.
 */
@Composable
internal fun BrowserSearchEngineSheet(
    current: BrowserSearchEngine,
    onSelect: (BrowserSearchEngine) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    PiSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = palette.accent,
                )
                Text(
                    text = tr("默认搜索引擎", "Default Search Engine"),
                    style = PiType.title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                SheetSmallIconButton(
                    icon = PiIcons.Close,
                    contentDescription = tr("关闭", "Close"),
                    onClick = onDismiss,
                )
            }
            PiHairline()
            for (engine in BrowserSearchEngine.entries) {
                val selected = engine == current
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PiShapes.control)
                        .background(
                            if (selected) palette.accent.copy(alpha = 0.12f)
                            else PiSheetChromeMetrics.sheetCardBg,
                        )
                        .border(
                            width = if (selected) 1.dp else 0.5.dp,
                            color = if (selected) palette.accent.copy(alpha = 0.5f) else palette.border.copy(alpha = 0.25f),
                            shape = PiShapes.control,
                        )
                        .piClickable(
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Tick,
                            onClick = {
                                onSelect(engine)
                                onDismiss()
                            },
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr(engine.labelZh, engine.labelEn),
                        style = PiType.body.copy(
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) palette.accent else palette.text,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Icon(
                            imageVector = PiIcons.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = palette.accent,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DevToolsBadge(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = PiType.label.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp,
            ),
            color = tint,
            maxLines = 1,
        )
    }
}

@Composable
private fun DevToolsEmpty(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = PiType.caption,
            color = PiTheme.palette.muted,
        )
    }
}

@Composable
private fun SheetSmallIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = PiTheme.palette.muted,
        )
    }
}

@Composable
private fun SheetActionPill(
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(tint.copy(alpha = 0.12f))
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
            color = tint,
            maxLines = 1,
        )
    }
}

private fun jsonArrayToObjects(arr: JSONArray?): List<JSONObject> {
    if (arr == null) return emptyList()
    val out = ArrayList<JSONObject>(arr.length())
    for (i in 0 until arr.length()) {
        arr.optJSONObject(i)?.let { out.add(it) }
    }
    return out
}

internal fun copyBrowserTextToClipboard(context: Context, label: String, text: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
