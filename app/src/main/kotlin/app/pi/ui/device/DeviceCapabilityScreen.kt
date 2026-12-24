package app.pi.ui.device

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.bridge.BrowserDisplayMode
import app.pi.bridge.BrowserSearchEngine
import app.pi.bridge.DeviceBridgeController
import app.pi.bridge.DeviceBridgeRouter
import app.pi.bridge.DeviceCapability
import app.pi.bridge.DeviceCapabilityState
import app.pi.bridge.DeviceCapabilityStore
import app.pi.bridge.DeviceShizuku
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.host.ExtensionsAccess
import app.pi.host.HostAdvanced
import app.pi.i18n.tr
import app.pi.packages.EngineRestartCoordinator
import app.pi.ui.PiTopBar
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiInlineBanner
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.PiSwitch
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.rememberPiScreenVisible
import app.pi.ui.settings.PiSettingsCard
import app.pi.ui.settings.PiSettingsCardShape
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.settingsPageTopInset
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piStagger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生设备扩展与工具统一控制台：
 *  - 顶部总开关：控制内置扩展 `pi-android-bridge` 开关（默认全关、引擎零启动/零注入负担），支持一键全开 / 一键全关
 *  - 4 项 1 对 1 工具能力开关（`media_library` / `studio` / `web_browser` / `android_shizuku`），与「设置 → 工具」实时同步
 *  - 内置媒体技能（`<skills>` 提示词）独立开关（默认关闭），切换后自动重载
 *  - 底部可折叠本地桥接诊断与最近调用审计
 */
@Composable
fun DeviceCapabilityScreen(
    store: DeviceCapabilityStore,
    onBack: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
    advanced: () -> HostAdvanced? = { null },
    extensionsAccess: () -> ExtensionsAccess? = { null },
    restartEngine: (suspend (reason: String, allowInterrupt: Boolean) -> EngineRestartCoordinator.Outcome)? = null,
    isTurnRunning: () -> Boolean = { false },
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette

    var revision by remember { mutableIntStateOf(0) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var restartingBridge by remember { mutableStateOf(false) }
    var syncingEngine by remember { mutableStateOf(false) }
    var pendingRestart by remember { mutableStateOf(false) }
    var syncNotice by remember { mutableStateOf<String?>(null) }

    val screenVisible = rememberPiScreenVisible()
    var snapshot by remember {
        mutableStateOf(
            CapabilitySnapshot(
                extensionEnabled = false,
                mediaGranted = false,
                mediaFullGranted = false,
                missingMediaPerms = emptyList(),
                agslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                shizukuInstalled = false,
                shizukuBinderAlive = false,
                shizukuPreV11 = false,
                shizukuGranted = false,
                shizukuUid = -1,
                shizukuBackend = "none",
                shizukuSeLinux = null,
                mediaLibrary = DeviceCapabilityState(DeviceCapability.MediaLibrary, false, true, false, null),
                videoEngine = DeviceCapabilityState(DeviceCapability.VideoEngine, false, true, false, null),
                gpuRenderer = DeviceCapabilityState(DeviceCapability.GpuRenderer, false, true, false, null),
                shizukuShell = DeviceCapabilityState(DeviceCapability.ShizukuShell, false, true, false, null),
                bridgeRunning = DeviceBridgeController.isRunning(),
                bridgeReport = DeviceBridgeController.statusReport(),
                tokenPresent = DeviceBridgeController.currentToken() != null,
                auditTail = emptyList(),
            ),
        )
    }

    fun refresh() {
        revision++
    }

    fun syncEngineLifecycle(reason: String, needsRestart: Boolean) {
        scope.launch {
            syncingEngine = true
            syncNotice = null
            withContext(Dispatchers.IO) { DeviceBridgeController.syncLifecycle(context) }
            refresh()
            if (needsRestart) {
                val restart = restartEngine
                if (restart == null) {
                    pendingRestart = true
                    syncNotice = tr("设置已保存，将在下次重启引擎时生效。", "Saved; takes effect on next engine restart.")
                } else if (isTurnRunning()) {
                    pendingRestart = true
                    syncNotice = tr("当前有回复正在输出，待本轮结束后点下方按钮生效。", "A turn is running; tap below after it finishes to apply.")
                } else {
                    when (val outcome = restart(reason, false)) {
                        is EngineRestartCoordinator.Outcome.Ok -> {
                            pendingRestart = false
                            syncNotice = tr("已同步至引擎并立即生效。", "Synced to engine and active.")
                        }
                        is EngineRestartCoordinator.Outcome.Refused -> {
                            pendingRestart = true
                            syncNotice = outcome.message
                        }
                        is EngineRestartCoordinator.Outcome.Failed -> {
                            pendingRestart = true
                            syncNotice = outcome.message
                        }
                    }
                }
            }
            syncingEngine = false
            refresh()
        }
    }

    fun syncSingleTool(toolName: String, enabled: Boolean, wasExtensionEnabled: Boolean) {
        if (!wasExtensionEnabled && enabled) {
            syncEngineLifecycle(tr("开启内置设备扩展与 $toolName", "Enable built-in extension & $toolName"), needsRestart = true)
            return
        }
        val affectsSkills = toolName == "media_library" || toolName == "studio"
        scope.launch {
            withContext(Dispatchers.IO) { DeviceBridgeController.refreshTokenSnapshot(context) }
            val api = advanced()
            if (api != null) {
                runCatching {
                    val current = api.tools()
                    if (current.any { it.name == toolName }) {
                        val next = current.filter { it.active && it.name != toolName }.map { it.name } +
                            if (enabled) listOf(toolName) else emptyList()
                        api.setActiveTools(next)
                    }
                }
            }
            if (affectsSkills) {
                val ext = extensionsAccess()?.ext
                if (ext != null && !isTurnRunning()) {
                    runCatching { ext.reload() }
                }
            }
            refresh()
        }
    }

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Unit = { refresh() }
        DeviceShizuku.addPermissionResultListener(listener)
        onDispose {
            DeviceShizuku.removePermissionResultListener(listener)
        }
    }

    LaunchedEffect(revision, screenVisible, diagnosticsExpanded) {
        if (!screenVisible) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            DeviceBridgeController.refreshTokenSnapshot(context)
            val alive = DeviceShizuku.binderAlive()
            snapshot = CapabilitySnapshot(
                extensionEnabled = store.isExtensionEnabled(),
                mediaGranted = store.hasMediaReadPermission(),
                mediaFullGranted = store.hasFullMediaReadPermission(),
                missingMediaPerms = store.missingMediaPermissions(),
                agslSupported = store.supportsAgsl(),
                shizukuInstalled = DeviceShizuku.isInstalled(context),
                shizukuBinderAlive = alive,
                shizukuPreV11 = if (alive) DeviceShizuku.preV11() else false,
                shizukuGranted = if (alive) DeviceShizuku.permissionGranted() else false,
                shizukuUid = if (alive) DeviceShizuku.uid() else -1,
                shizukuBackend = DeviceShizuku.executionBackend(),
                shizukuSeLinux = if (alive && DeviceShizuku.permissionGranted()) DeviceShizuku.seLinuxContext() else null,
                mediaLibrary = store.state(DeviceCapability.MediaLibrary),
                videoEngine = store.state(DeviceCapability.VideoEngine),
                gpuRenderer = store.state(DeviceCapability.GpuRenderer),
                shizukuShell = store.state(DeviceCapability.ShizukuShell),
                bridgeRunning = DeviceBridgeController.isRunning(),
                bridgeReport = DeviceBridgeController.statusReport(),
                tokenPresent = DeviceBridgeController.currentToken() != null,
                auditTail = if (diagnosticsExpanded) DeviceBridgeController.auditPrettyTail(8) else emptyList(),
            )
        }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (store.isEnabled(DeviceCapability.MediaLibrary) && store.hasMediaReadPermission()) {
            syncSingleTool("media_library", enabled = true, wasExtensionEnabled = store.isExtensionEnabled())
        } else {
            refresh()
        }
        if (results.isNotEmpty() && results.values.none { it } && !store.hasMediaReadPermission()) {
            val activity = context.findActivity()
            val permanentlyDenied = activity != null && results.keys.none { perm ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
            }
            if (permanentlyDenied) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
        }
    }

    val listState = rememberLazyListState()
    val played = remember { mutableSetOf<Any>() }
    val scrolled by remember(listState) { computedStateOf { listState.canScrollBackward } }
    val allStates = listOf(snapshot.mediaLibrary, snapshot.videoEngine, snapshot.gpuRenderer, snapshot.shizukuShell)
    val usableCount = allStates.count { it.usable }
    val enabledCount = allStates.count { it.enabled }
    val activeSkillCount = DeviceBridgeController.resolveSkillNamesForCapabilities(
        snapshot.extensionEnabled,
        allStates.filter { it.usable }.map { it.capability.id },
    ).size
    val allEnabled = snapshot.extensionEnabled && allStates.all { it.enabled }
    val anyEnabled = snapshot.extensionEnabled || enabledCount > 0

    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(title = tr("设备能力", "Device Capabilities"), onBack = onBack, scrolled = scrolled)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = 8.dp,
                bottom = contentPadding.calculateBottomPadding() + PiSpacing.scrollBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupGap),
        ) {
            item(key = "hero", contentType = "hero_card") {
                PiSettingsCard(modifier = Modifier.piStagger(index = 0, key = "hero", played = played)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(if (snapshot.extensionEnabled) palette.success else palette.muted),
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = tr("内置设备扩展（pi-android-bridge）", "Built-in Device Extension (pi-android-bridge)"),
                                    style = PiType.title,
                                    color = palette.text,
                                )
                                Text(
                                    text = if (!snapshot.extensionEnabled) {
                                        tr("已关闭 · 零启动开销 · 不加载扩展/工具/技能", "Off · 0 startup overhead · no extension/tools/skills")
                                    } else {
                                        val skillTag = if (activeSkillCount > 0) {
                                            tr("自动挂载 $activeSkillCount 项技能", "$activeSkillCount skills linked")
                                        } else {
                                            tr("0 技能开销", "0 skill tokens")
                                        }
                                        tr("已开启 · $usableCount/${allStates.size} 项工具就绪 · $skillTag", "On · $usableCount/${allStates.size} tools ready · $skillTag")
                                    },
                                    style = PiType.caption,
                                    color = if (snapshot.extensionEnabled) palette.success else palette.muted,
                                )
                            }
                            PiSwitch(
                                checked = snapshot.extensionEnabled,
                                enabled = !syncingEngine,
                                onCheckedChange = { enabled ->
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    store.setExtensionEnabled(enabled)
                                    syncEngineLifecycle(
                                        if (enabled) tr("开启内置设备扩展", "Enable built-in extension")
                                        else tr("关闭内置设备扩展", "Disable built-in extension"),
                                        needsRestart = true,
                                    )
                                },
                            )
                        }
                        Text(
                            text = tr(
                                "总开关默认关闭：关闭时引擎不加载此扩展、不启动本地桥接、不注册任何设备工具，也不注入任何技能提示词。开启后可按需开关下方单项工具。",
                                "Off by default: when off, the engine skips loading this extension, starting the local bridge, registering tools, or injecting skills. Enable to toggle individual tools below.",
                            ),
                            style = PiType.caption,
                            color = palette.muted,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!allEnabled) {
                                PiSecondaryButton(
                                    label = if (syncingEngine) tr("同步中…", "Syncing…") else tr("一键全开", "Enable all"),
                                    enabled = !syncingEngine,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        val wasOn = snapshot.extensionEnabled
                                        store.enableAll()
                                        syncEngineLifecycle(
                                            tr("一键开启全部设备能力与技能", "Enable all device capabilities & skills"),
                                            needsRestart = !wasOn || true,
                                        )
                                    },
                                )
                            }
                            if (anyEnabled) {
                                PiSecondaryButton(
                                    label = if (syncingEngine) tr("同步中…", "Syncing…") else tr("一键全关", "Disable all"),
                                    enabled = !syncingEngine,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        val wasOn = snapshot.extensionEnabled
                                        store.disableAll()
                                        syncEngineLifecycle(
                                            tr("一键关闭全部设备能力与扩展", "Disable all device capabilities & extension"),
                                            needsRestart = wasOn,
                                        )
                                    },
                                )
                            }
                        }
                        val noticeText = syncNotice?.takeIf { it.isNotBlank() }
                        if (noticeText != null) {
                            PiInlineBanner(
                                text = noticeText,
                                tone = if (pendingRestart) palette.warning else palette.accent,
                                icon = if (pendingRestart) PiIcons.Warning else PiIcons.CheckCircle,
                            )
                        }
                        if (pendingRestart && restartEngine != null) {
                            PiSecondaryButton(
                                label = tr("立即重启引擎生效", "Restart engine to apply"),
                                leadingIcon = PiIcons.Refresh,
                                enabled = !syncingEngine,
                                onClick = {
                                    syncEngineLifecycle(
                                        tr("应用内置设备扩展开关变更", "Apply built-in extension toggle"),
                                        needsRestart = true,
                                    )
                                },
                            )
                        }
                    }
                }
            }

            item(key = "cap-media-library", contentType = "cap_card") {
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 1, key = "cap-media-library", played = played),
                    icon = PiIcons.Gallery,
                    title = tr("相册与素材库", "Media Library"),
                    summary = tr(
                        "MediaStore 检索相册图片/视频/音频、抽关键帧给模型看，以及将成片写入系统相册。",
                        "Query MediaStore photos/videos/audio, extract keyframes, and save renders to Gallery.",
                    ),
                    tools = listOf("media_library"),
                    state = snapshot.mediaLibrary,
                    badge = when {
                        !snapshot.extensionEnabled -> tr("内置扩展已关闭", "Extension off")
                        snapshot.mediaFullGranted -> tr("媒体权限已完整授予", "Full media access granted")
                        snapshot.mediaGranted -> tr("部分媒体权限（可补授视频/音频）", "Partial media access")
                        else -> tr("需要媒体读取权限", "Permission required")
                    },
                    badgeOk = snapshot.extensionEnabled && snapshot.mediaFullGranted,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val wasExtOn = snapshot.extensionEnabled
                        store.setEnabled(DeviceCapability.MediaLibrary, enabled)
                        syncSingleTool("media_library", enabled, wasExtOn)
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.MediaLibrary, paused)
                        syncSingleTool("media_library", !paused, snapshot.extensionEnabled)
                    },
                    actionLabel = when {
                        !snapshot.mediaGranted -> tr("授予媒体读取权限", "Grant media permission")
                        snapshot.missingMediaPerms.isNotEmpty() -> tr("补授剩余媒体权限", "Grant remaining media permissions")
                        else -> null
                    },
                    onAction = {
                        val perms = if (snapshot.missingMediaPerms.isNotEmpty()) {
                            snapshot.missingMediaPerms
                        } else {
                            store.mediaPermissionsToRequest()
                        }
                        if (perms.isNotEmpty()) {
                            mediaPermissionLauncher.launch(perms.toTypedArray())
                        }
                    },
                )
            }

            item(key = "cap-video-engine", contentType = "cap_card") {
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 2, key = "cap-video-engine", played = played),
                    icon = PiIcons.Clapperboard,
                    title = tr("硬件视频引擎（Studio）", "Hardware Studio Engine"),
                    summary = tr(
                        "Jetpack Media3 1.11 三级零拷贝硬编：无损直通剪辑、GPU 音视频硬编与 HyperFrames 零拷贝叠层。",
                        "Jetpack Media3 1.11 3-tier zero-copy engine: lossless passthrough, hardware decode/mix/encode, and HyperFrames OES.",
                    ),
                    tools = listOf("studio", "pimedia CLI"),
                    state = snapshot.videoEngine,
                    badge = if (!snapshot.extensionEnabled) {
                        tr("内置扩展已关闭", "Extension off")
                    } else {
                        tr("Media3 1.11 · 自动挂载 5 项媒体/HyperFrames 技能", "Media3 1.11 · Auto-links 5 media/HyperFrames skills")
                    },
                    badgeOk = snapshot.extensionEnabled,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val wasExtOn = snapshot.extensionEnabled
                        store.setEnabled(DeviceCapability.VideoEngine, enabled)
                        syncSingleTool("studio", enabled, wasExtOn)
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.VideoEngine, paused)
                        syncSingleTool("studio", !paused, snapshot.extensionEnabled)
                    },
                )
            }

            item(key = "cap-gpu-renderer", contentType = "cap_card") {
                var browserMode by remember(revision) { mutableStateOf(store.getBrowserDisplayMode()) }
                var touchToTakeover by remember(revision) { mutableStateOf(store.isBrowserTouchToTakeoverEnabled()) }
                var searchEngine by remember(revision) { mutableStateOf(store.getBrowserSearchEngine()) }
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 3, key = "cap-gpu-renderer", played = played),
                    icon = PiIcons.Language,
                    title = tr("内置浏览器与网页引擎", "Built-in Browser"),
                    summary = tr(
                        "支持隔离世界零污染、AI 实时视觉轨迹、无头浏览与前台人工接管的双态 Chromium 浏览器，可随时从对话页右上角「⋯」打开。",
                        "Dual-mode Chromium browser with isolated-world execution, live AI visual cursor, background browsing, and instant takeover.",
                    ),
                    tools = listOf("web_browser"),
                    state = snapshot.gpuRenderer,
                    badge = if (!snapshot.extensionEnabled) {
                        tr("内置扩展已关闭", "Extension off")
                    } else {
                        tr("Chromium WebView (API ${Build.VERSION.SDK_INT})", "Chromium WebView (API ${Build.VERSION.SDK_INT})")
                    },
                    badgeOk = snapshot.extensionEnabled,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val wasExtOn = snapshot.extensionEnabled
                        store.setEnabled(DeviceCapability.GpuRenderer, enabled)
                        syncSingleTool("web_browser", enabled, wasExtOn)
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.GpuRenderer, paused)
                        syncSingleTool("web_browser", !paused, snapshot.extensionEnabled)
                    },
                    extraContent = {
                        val modeOptions = listOf(
                            BrowserDisplayMode.Background to tr("静默后台", "Background"),
                            BrowserDisplayMode.Floating to tr("悬浮跟随", "Floating"),
                        )
                        val modeDesc = when (browserMode) {
                            BrowserDisplayMode.Background -> tr(
                                "AI 默认在后台无头运行；仅在需要登录、验证码或确认时在对话页弹出悬浮窗（不强制全屏，不打断其它页面）。",
                                "AI runs quietly in background; opens a draggable floating window on Chat only when login or CAPTCHA needs you.",
                            )
                            BrowserDisplayMode.Floating -> tr(
                                "AI 在对话页操作网页时自动弹出可拖动、可调大小的悬浮窗实时跟随，随时一键全屏或贴边悬浮球。",
                                "Auto-opens a draggable, resizable floating window on Chat while AI browses, with one-tap full-screen or edge-dock.",
                            )
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = tr("AI 运行时的展示方式", "Browser visibility during AI runs"),
                                    style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                                    color = palette.text,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(PiShapes.control)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f))
                                        .padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    for ((mode, label) in modeOptions) {
                                        val selected = browserMode == mode
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(34.dp)
                                                .clip(PiShapes.controlInner)
                                                .background(
                                                    if (selected) MaterialTheme.colorScheme.surfaceContainerLowest
                                                    else Color.Transparent,
                                                )
                                                .piClickable(
                                                    pressedScale = PiMotion.pressScaleSubtle,
                                                    haptic = PiHaptic.Tick,
                                                    onClick = {
                                                        if (browserMode != mode) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            browserMode = mode
                                                            store.setBrowserDisplayMode(mode)
                                                            HeadlessBrowserEngine.syncPreferences(
                                                                mode = mode,
                                                                touchToTakeover = touchToTakeover,
                                                                searchEngine = searchEngine,
                                                            )
                                                        }
                                                    },
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = label,
                                                style = PiType.label.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) palette.accent else palette.muted,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = modeDesc,
                                    style = PiType.label,
                                    color = palette.muted,
                                )
                            }

                            PiHairline()

                            // Touch-to-Takeover toggle
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = tr("触摸网页自动接管", "Touch-to-Takeover"),
                                        style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                                        color = palette.text,
                                    )
                                    Text(
                                        text = tr(
                                            "AI 操作网页时，手指触碰页面立刻暂停 AI 交由你操作，避免手势冲突。",
                                            "Touching the page while AI is browsing immediately pauses AI so gestures never conflict.",
                                        ),
                                        style = PiType.label,
                                        color = palette.muted,
                                    )
                                }
                                PiSwitch(
                                    checked = touchToTakeover,
                                    onCheckedChange = { enabled ->
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        touchToTakeover = enabled
                                        store.setBrowserTouchToTakeoverEnabled(enabled)
                                        HeadlessBrowserEngine.syncPreferences(
                                            mode = browserMode,
                                            touchToTakeover = enabled,
                                            searchEngine = searchEngine,
                                        )
                                    },
                                )
                            }

                            PiHairline()

                            // Default Search Engine selector
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = tr("地址栏默认搜索引擎", "Default omnibox search engine"),
                                    style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                                    color = palette.text,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(PiShapes.control)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f))
                                        .padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    for (engine in BrowserSearchEngine.entries) {
                                        val selected = searchEngine == engine
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(32.dp)
                                                .clip(PiShapes.controlInner)
                                                .background(
                                                    if (selected) MaterialTheme.colorScheme.surfaceContainerLowest
                                                    else Color.Transparent,
                                                )
                                                .piClickable(
                                                    pressedScale = PiMotion.pressScaleSubtle,
                                                    haptic = PiHaptic.Tick,
                                                    onClick = {
                                                        if (searchEngine != engine) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            searchEngine = engine
                                                            store.setBrowserSearchEngine(engine)
                                                            HeadlessBrowserEngine.syncPreferences(
                                                                mode = browserMode,
                                                                touchToTakeover = touchToTakeover,
                                                                searchEngine = engine,
                                                            )
                                                        }
                                                    },
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = when (engine) {
                                                    BrowserSearchEngine.Bing -> tr("必应", "Bing")
                                                    BrowserSearchEngine.Google -> "Google"
                                                    BrowserSearchEngine.Baidu -> tr("百度", "Baidu")
                                                    BrowserSearchEngine.DuckDuckGo -> "DDG"
                                                },
                                                style = PiType.label.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) palette.accent else palette.muted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                    actionLabel = if (snapshot.extensionEnabled && snapshot.gpuRenderer.enabled) {
                        tr("打开内置浏览器", "Open Built-in Browser")
                    } else {
                        null
                    },
                    onAction = { HeadlessBrowserEngine.openOverlay() },
                )
            }

            item(key = "cap-shizuku-shell", contentType = "cap_card") {
                val shizukuReady = snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 && snapshot.shizukuGranted
                val backendSuffix = when (snapshot.shizukuBackend) {
                    "remote_process" -> tr(" · 直连通道", " · Direct channel")
                    else -> ""
                }
                val shizukuBadge = when {
                    !snapshot.extensionEnabled -> tr("内置扩展已关闭", "Extension off")
                    shizukuReady && snapshot.shizukuUid == 0 ->
                        tr("已就绪 · Root (uid=0)$backendSuffix", "Ready · Root (uid=0)$backendSuffix")
                    shizukuReady ->
                        tr("已就绪 · ADB (uid=${snapshot.shizukuUid})$backendSuffix", "Ready · ADB (uid=${snapshot.shizukuUid})$backendSuffix")
                    snapshot.shizukuBinderAlive && snapshot.shizukuPreV11 ->
                        tr("Shizuku 版本过旧（需 v11+）", "Shizuku too old (needs v11+)")
                    snapshot.shizukuBinderAlive ->
                        tr("运行中 · 等待授权", "Running · Needs authorization")
                    snapshot.shizukuInstalled ->
                        tr("已安装 · 未启动", "Installed · Not running")
                    else ->
                        tr("未安装 Shizuku", "Shizuku not installed")
                }
                val shizukuActionLabel = when {
                    shizukuReady -> null
                    snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 ->
                        tr("请求 Shizuku 授权", "Authorize Shizuku")
                    snapshot.shizukuInstalled ->
                        tr("打开 Shizuku", "Open Shizuku")
                    else -> null
                }
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 4, key = "cap-shizuku-shell", played = played),
                    icon = PiIcons.Terminal,
                    title = tr("Shizuku 设备 Shell", "Shizuku Device Shell"),
                    summary = buildString {
                        append(
                            tr(
                                "双通道 Shizuku 引擎（官方 UserService + 自动直连容灾，兼容 HyperOS 与 Sui），支持 ADB/Root 命令、Settings、AppOps、权限与系统服务。",
                                "Dual-engine Shizuku (UserService + automatic direct failover for HyperOS/Sui) for ADB/Root shell, Settings, AppOps, permissions & system services.",
                            ),
                        )
                        val ctx = snapshot.shizukuSeLinux
                        if (!ctx.isNullOrBlank()) {
                            append("\nSELinux: ")
                            append(ctx)
                        }
                    },
                    tools = listOf("android_shizuku"),
                    state = snapshot.shizukuShell,
                    badge = shizukuBadge,
                    badgeOk = snapshot.extensionEnabled && shizukuReady,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val wasExtOn = snapshot.extensionEnabled
                        store.setEnabled(DeviceCapability.ShizukuShell, enabled)
                        syncSingleTool("android_shizuku", enabled, wasExtOn)
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.ShizukuShell, paused)
                        syncSingleTool("android_shizuku", !paused, snapshot.extensionEnabled)
                    },
                    actionLabel = shizukuActionLabel,
                    onAction = {
                        when {
                            snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 -> {
                                DeviceShizuku.requestPermission()
                                refresh()
                            }
                            snapshot.shizukuInstalled -> {
                                DeviceShizuku.launchManagerIntent(context)?.let { intent ->
                                    runCatching { context.startActivity(intent) }
                                }
                            }
                        }
                    },
                )
            }

            item(key = "diagnostics", contentType = "diagnostics_card") {
                PiSettingsCard(modifier = Modifier.piStagger(index = 5, key = "diagnostics", played = played)) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Click,
                                    onClick = { diagnosticsExpanded = !diagnosticsExpanded },
                                )
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = tr("本地桥接服务与审计", "Local Bridge & Audit"),
                                    style = PiType.rowTitle,
                                    color = palette.text,
                                )
                                Text(
                                    text = if (snapshot.bridgeRunning && snapshot.tokenPresent) {
                                        tr("127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT} · 运行中", "127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT} · Running")
                                    } else {
                                        snapshot.bridgeReport
                                    },
                                    style = PiType.caption,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val chevronRotation by animateFloatAsState(
                                targetValue = if (diagnosticsExpanded) 180f else 0f,
                                animationSpec = PiMotion.quick(),
                                label = "diag-chevron",
                            )
                            Icon(
                                imageVector = PiIcons.ExpandMore,
                                contentDescription = null,
                                tint = palette.muted,
                                modifier = Modifier.rotate(chevronRotation),
                            )
                        }
                        AnimatedVisibility(
                            visible = diagnosticsExpanded,
                            enter = expandVertically(
                                animationSpec = PiMotion.gentle(),
                            ) + fadeIn(PiMotion.tweenQuick()),
                            exit = shrinkVertically(
                                animationSpec = PiMotion.quick(),
                            ) + fadeOut(PiMotion.tweenFast()),
                        ) {
                            Column {
                                PiHairline(insetStart = PiSettingsMetrics.dividerInset)
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    PiSecondaryButton(
                                        label = if (restartingBridge) tr("正在重启…", "Restarting…") else tr("重启本地桥接", "Restart local bridge"),
                                        leadingIcon = PiIcons.Refresh,
                                        enabled = !restartingBridge && snapshot.extensionEnabled,
                                        onClick = {
                                            restartingBridge = true
                                            scope.launch {
                                                withContext(Dispatchers.IO) { DeviceBridgeController.syncLifecycle(context) }
                                                restartingBridge = false
                                                refresh()
                                            }
                                        },
                                    )
                                    if (snapshot.auditTail.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(
                                                text = tr("最近调用记录", "Recent bridge calls"),
                                                style = PiType.label,
                                                color = palette.muted,
                                            )
                                            for (line in snapshot.auditTail) {
                                                Text(
                                                    text = line,
                                                    style = PiTheme.text.monoSmall,
                                                    color = palette.muted,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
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
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilityGroupCard(
    icon: ImageVector,
    title: String,
    summary: String,
    tools: List<String>,
    state: DeviceCapabilityState,
    badge: String,
    badgeOk: Boolean,
    onToggle: (Boolean) -> Unit,
    onSessionPause: (Boolean) -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    PiSettingsCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PiIconTile(
                    icon = icon,
                    size = 36.dp,
                    iconSize = 20.dp,
                    shape = PiSettingsCardShape,
                    tone = if (state.usable) palette.accent else palette.muted,
                    contentDescription = null,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = PiType.rowTitle,
                        color = palette.text,
                    )
                    Text(
                        text = badge,
                        style = PiType.caption,
                        color = if (badgeOk) palette.success else palette.warning,
                    )
                }
                PiSwitch(
                    checked = state.enabled,
                    onCheckedChange = onToggle,
                )
            }
            Text(
                text = summary,
                style = PiType.caption,
                color = palette.muted,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (tool in tools) {
                    Box(
                        modifier = Modifier
                            .piSurface(
                                depth = PiDepth.Flat,
                                shape = PiShapes.tag,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                                borderColor = palette.borderMuted,
                                borderWidth = 0.5.dp,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = tool,
                            style = PiTheme.text.monoSmall,
                            color = palette.text.copy(alpha = 0.86f),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = state.enabled,
                enter = expandVertically(
                    animationSpec = PiMotion.gentle(),
                ) + fadeIn(PiMotion.tweenQuick()),
                exit = shrinkVertically(
                    animationSpec = PiMotion.quick(),
                ) + fadeOut(PiMotion.tweenFast()),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (!state.enabledForSession) {
                                tr("本会话已暂停", "Paused for this session")
                            } else {
                                tr("本会话生效中", "Active in this session")
                            },
                            style = PiType.caption,
                            color = if (!state.enabledForSession) palette.warning else palette.muted,
                        )
                        Text(
                            text = if (!state.enabledForSession) tr("恢复", "Resume") else tr("本会话暂停", "Pause session"),
                            style = PiType.label.copy(fontWeight = FontWeight.Medium),
                            color = palette.accent,
                            modifier = Modifier
                                .clip(PiShapes.tag)
                                .piClickable(
                                    indication = null,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Tick,
                                    onClick = { onSessionPause(state.enabledForSession) },
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    if (extraContent != null) {
                        PiHairline()
                        extraContent()
                    }
                }
            }
            if (actionLabel != null && onAction != null) {
                PiSecondaryButton(
                    label = actionLabel,
                    onClick = onAction,
                )
            }
        }
    }
}

private data class CapabilitySnapshot(
    val extensionEnabled: Boolean = false,
    val mediaGranted: Boolean,
    val mediaFullGranted: Boolean,
    val missingMediaPerms: List<String>,
    val agslSupported: Boolean,
    val shizukuInstalled: Boolean,
    val shizukuBinderAlive: Boolean,
    val shizukuPreV11: Boolean,
    val shizukuGranted: Boolean,
    val shizukuUid: Int,
    val shizukuBackend: String = "none",
    val shizukuSeLinux: String? = null,
    val mediaLibrary: DeviceCapabilityState,
    val videoEngine: DeviceCapabilityState,
    val gpuRenderer: DeviceCapabilityState,
    val shizukuShell: DeviceCapabilityState,
    val bridgeRunning: Boolean,
    val bridgeReport: String,
    val tokenPresent: Boolean,
    val auditTail: List<String>,
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
