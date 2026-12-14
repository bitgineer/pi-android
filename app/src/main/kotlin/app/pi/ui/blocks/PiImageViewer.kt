package app.pi.ui.blocks

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import app.pi.bridge.AppFileExport
import app.pi.bridge.DeviceActionException
import app.pi.i18n.tr
import app.pi.ui.components.PiIcons
import app.pi.protocol.PiImage
import app.pi.ui.components.ConfigurePiDialogWindow
import app.pi.ui.screens.PiExifOrientation
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.ProvidePiUiScale
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 查看器图像来源：统一聊天 wire base64 与工作区宿主文件两种来源，共用一套解码、缓存、
 * EXIF 方向矫正、高倍率区域解码、分享与保存路径。
 */
internal sealed interface PiImageViewerSource {

    /** 字节身份键：[Wire] 为 base64 原文，[HostFile] 为 `file:<path>:<size>:<mtime>`。 */
    val cacheKey: String

    /** MIME 类型（用于解码失败提示、分享和写入 Download）。 */
    val mimeType: String

    /** 聊天 wire：字节在 inline base64 里。 */
    data class Wire(val base64: String, override val mimeType: String) : PiImageViewerSource {
        override val cacheKey: String get() = base64
    }

    /** 宿主文件：工作区里的图片文件。 */
    data class HostFile(val file: File) : PiImageViewerSource {
        override val mimeType: String get() = AppFileExport.mimeTypeForFileName(file.name)

        override val cacheKey: String =
            "file:${file.absolutePath}:${file.length()}:${file.lastModified()}"
    }
}

/**
 * 单图入口：委托给多图画廊 [PiImageViewer]，保持已有调用方源码兼容。
 */
@Composable
fun PiImageViewer(
    image: PiImage,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
) {
    PiImageViewer(
        images = listOf(image),
        initialIndex = 0,
        onDismiss = onDismiss,
        onMessage = onMessage,
    )
}

/**
 * 全屏多图画廊查看器（独立 Dialog 窗口，关闭后列表滚动位置纹丝不动）：
 *  - 左右滑动切换多图（`HorizontalPager`），底部缩略图快速跳转条与页码指示；
 *  - 以双指中心为锚点的跟手捏合缩放（支持弹性过缩回弹）；
 *  - 以点击点为锚点的平滑双击缩放（1× ⇄ ~2.75× 舒适阅读倍率，不生硬直跳 8× 中心）；
 *  - 放大后 1:1 跟手拖动 + 静止后按源图坐标区域解码（含 EXIF 方向矫正）；
 *  - 1× 下拉跟手关闭（背景渐变淡出 + 缩放回弹 / 释放关闭）；
 *  - 单击显隐沉浸式顶底工具栏；支持分享、保存到 Download、以及草稿附件预览时的当场移除。
 */
@Composable
fun PiImageViewer(
    images: List<PiImage>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    onRemoveAt: ((Int) -> Unit)? = null,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    if (images.isEmpty()) {
        LaunchedEffect(Unit) { currentOnDismiss() }
        return
    }
    val sources = remember(images) {
        images.map { PiImageViewerSource.Wire(it.base64, it.mimeType) }
    }
    Dialog(
        onDismissRequest = { currentOnDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        ProvidePiUiScale {
            // 深黑沉浸式画廊背景：始终使用浅色状态栏图标，不受亮色主题白底刺眼干扰。
            ConfigurePiDialogWindow(isDark = true)
            PiImageGalleryContent(
                sources = sources,
                initialIndex = initialIndex.coerceIn(0, sources.lastIndex),
                onDismiss = { currentOnDismiss() },
                onMessage = onMessage,
                onRemoveAt = onRemoveAt,
            )
        }
    }
}

/**
 * 单图画布入口：供 `WorkspaceViewer` 嵌入全屏文件查看页使用，复用与画廊完全一致的手势、
 * EXIF 方向矫正与区域高清解码，同时支持隐藏悬浮按钮避免与外层顶栏重复。
 */
@Composable
internal fun PiImageViewerSurface(
    image: PiImageViewerSource,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    showFloatingControls: Boolean = true,
) {
    if (showFloatingControls) {
        PiImageGalleryContent(
            sources = listOf(image),
            initialIndex = 0,
            onDismiss = onDismiss,
            onMessage = onMessage,
            onRemoveAt = null,
        )
        return
    }
    // 嵌入 WorkspaceViewer：保留其自有顶栏（导出 / 分享 / 用其他应用打开），仅渲染画布与缩放复位胶囊。
    val palette = PiTheme.palette
    var currentScale by remember(image.cacheKey) { mutableFloatStateOf(MIN_SCALE) }
    var resetSignal by remember(image.cacheKey) { mutableIntStateOf(0) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.pageBg),
    ) {
        ZoomableImageCanvas(
            image = image,
            isActivePage = true,
            enableSwipeDismiss = false,
            resetZoomSignal = resetSignal,
            onTap = {},
            onScaleChanged = { currentScale = it },
            onSwipeDismissFractionChanged = {},
            onDismiss = onDismiss,
            errorTextColor = palette.muted,
        )
        AnimatedVisibility(
            visible = currentScale > MIN_SCALE + 0.08f,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 18.dp),
        ) {
            ZoomResetPill(
                scale = currentScale,
                onClick = { resetSignal++ },
            )
        }
    }
}

@Composable
private fun PiImageGalleryContent(
    sources: List<PiImageViewerSource>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    onRemoveAt: ((Int) -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val safeInitial = initialIndex.coerceIn(0, (sources.size - 1).coerceAtLeast(0))
    val pagerState = rememberPagerState(initialPage = safeInitial) { sources.size }
    val thumbListState = rememberLazyListState()

    var chromeVisible by remember { mutableStateOf(true) }
    var activeScale by remember { mutableFloatStateOf(MIN_SCALE) }
    var dismissFraction by remember { mutableFloatStateOf(0f) }
    var resetZoomSignal by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }

    val activeIndex = pagerState.currentPage.coerceIn(0, (sources.size - 1).coerceAtLeast(0))
    val activeSource = sources.getOrNull(activeIndex)

    // 切页时重置当前倍率读数与缩略图滚动居中。
    LaunchedEffect(activeIndex, sources.size) {
        activeScale = MIN_SCALE
        dismissFraction = 0f
        if (sources.size > 1) {
            thumbListState.animateScrollToItem(
                index = activeIndex,
                scrollOffset = -120,
            )
        }
    }

    val activeSourcePixels by produceState<ImagePixels?>(null, activeSource?.cacheKey) {
        value = activeSource?.let { src ->
            withContext(Dispatchers.IO) { readSourcePixels(src) }
        }
    }

    fun saveCurrent() {
        val target = activeSource ?: return
        if (saving) return
        saving = true
        scope.launch {
            val sentence = withContext(Dispatchers.IO) { saveImage(context, target) }
            saving = false
            onMessage(sentence)
        }
    }

    fun shareCurrent() {
        val target = activeSource ?: return
        if (sharing) return
        sharing = true
        scope.launch {
            val prep = withContext(Dispatchers.IO) { runCatching { prepareShareIntent(context, target) } }
            val error = prep.fold(
                onSuccess = { chooser ->
                    runCatching { context.startActivity(chooser) }
                        .exceptionOrNull()
                        ?.let { err ->
                            tr(
                                "无法分享图片：${err.message ?: err::class.java.simpleName}",
                                "Unable to share image: ${err.message ?: err::class.java.simpleName}",
                            )
                        }
                },
                onFailure = { err ->
                    tr(
                        "无法分享图片：${err.message ?: err::class.java.simpleName}",
                        "Unable to share image: ${err.message ?: err::class.java.simpleName}",
                    )
                },
            )
            sharing = false
            if (error != null) onMessage(error)
        }
    }

    val pageKeys = remember(sources) {
        val seen = HashMap<String, Int>(sources.size)
        sources.map { src ->
            val base = src.cacheKey
            val occurrence = (seen[base] ?: 0) + 1
            seen[base] = occurrence
            "$base#$occurrence"
        }
    }

    val backdropAlpha = (1f - dismissFraction * 0.78f).coerceIn(0.18f, 1f)
    val effectiveChromeVisible = chromeVisible && dismissFraction < 0.04f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GALLERY_BACKDROP.copy(alpha = backdropAlpha)),
    ) {
        HorizontalPager(
            state = pagerState,
            key = { page -> pageKeys.getOrNull(page) ?: page },
            pageSpacing = 16.dp,
            beyondViewportPageCount = 1,
            userScrollEnabled = activeScale <= MIN_SCALE + 0.02f && dismissFraction < 0.02f,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val pageSource = sources.getOrNull(page) ?: return@HorizontalPager
            val isCurrent = page == pagerState.currentPage
            ZoomableImageCanvas(
                image = pageSource,
                isActivePage = isCurrent,
                enableSwipeDismiss = true,
                resetZoomSignal = if (isCurrent) resetZoomSignal else 0,
                onTap = { chromeVisible = !chromeVisible },
                onScaleChanged = { s ->
                    if (isCurrent) activeScale = s
                },
                onSwipeDismissFractionChanged = { f ->
                    if (isCurrent) dismissFraction = f
                },
                onDismiss = onDismiss,
                errorTextColor = GALLERY_SUBTEXT,
            )
        }

        // 顶部沉浸式栏：关闭 + 页码计数 / 分辨率信息 + 缩放复位胶囊
        AnimatedVisibility(
            visible = effectiveChromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.72f),
                                Color.Black.copy(alpha = 0.30f),
                                Color.Transparent,
                            ),
                        ),
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GalleryCircleIconButton(
                        icon = PiIcons.Close,
                        contentDescription = tr("关闭", "Close"),
                        onClick = onDismiss,
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (sources.size > 1) {
                            Text(
                                text = "${activeIndex + 1} / ${sources.size}",
                                style = PiTheme.text.mono.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                            )
                        }
                        val metaLine = remember(activeSourcePixels, activeSource?.mimeType) {
                            formatImageMetaLine(activeSourcePixels, activeSource?.mimeType.orEmpty())
                        }
                        if (metaLine != null) {
                            Text(
                                text = metaLine,
                                style = PiTheme.text.monoSmall,
                                color = GALLERY_SUBTEXT,
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier.width(56.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (activeScale > MIN_SCALE + 0.08f) {
                            ZoomResetPill(
                                scale = activeScale,
                                onClick = { resetZoomSignal++ },
                            )
                        }
                    }
                }
            }
        }

        // 底部沉浸式栏：多图缩略图切换条 + 分享 / 保存 /（可选）移除操作栏
        AnimatedVisibility(
            visible = effectiveChromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.42f),
                                Color.Black.copy(alpha = 0.80f),
                            ),
                        ),
                    )
                    .navigationBarsPadding()
                    .padding(top = 12.dp, bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (sources.size > 1) {
                    LazyRow(
                        state = thumbListState,
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        itemsIndexed(
                            items = sources,
                            key = { idx, src -> "$idx:${src.cacheKey.hashCode()}:${src.cacheKey.length}" },
                        ) { idx, src ->
                            GalleryScrubberThumb(
                                source = src,
                                selected = idx == activeIndex,
                                onClick = {
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GalleryActionPill(
                        icon = PiIcons.Share,
                        label = tr("分享", "Share"),
                        enabled = !sharing && activeSource != null,
                        onClick = { shareCurrent() },
                    )
                    GalleryActionPill(
                        icon = PiIcons.Download,
                        label = if (saving) tr("保存中…", "Saving…") else tr("保存", "Save"),
                        enabled = !saving && activeSource != null,
                        onClick = { saveCurrent() },
                    )
                    if (onRemoveAt != null) {
                        GalleryActionPill(
                            icon = PiIcons.Delete,
                            label = tr("移除", "Remove"),
                            enabled = activeSource != null,
                            destructive = true,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onRemoveAt(activeIndex)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImageCanvas(
    image: PiImageViewerSource,
    isActivePage: Boolean,
    enableSwipeDismiss: Boolean,
    resetZoomSignal: Int,
    onTap: () -> Unit,
    onScaleChanged: (Float) -> Unit,
    onSwipeDismissFractionChanged: (Float) -> Unit,
    onDismiss: () -> Unit,
    errorTextColor: Color,
) {
    val scope = rememberCoroutineScope()
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnScaleChanged by rememberUpdatedState(onScaleChanged)
    val currentOnSwipeFraction by rememberUpdatedState(onSwipeDismissFractionChanged)
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val boxWidthPx = constraints.maxWidth
        val boxHeightPx = constraints.maxHeight
        val dismissThresholdPx = with(density) { 120.dp.toPx() }
        val flingDismissMinOffsetPx = with(density) { 36.dp.toPx() }
        val flingDismissVelocityPxPerSec = with(density) { 850.dp.toPx() }

        val decodeState by produceState<ViewerDecodeState>(
            ViewerDecodeState.Pending,
            image.cacheKey,
            boxWidthPx,
            boxHeightPx,
        ) {
            val result = withContext(Dispatchers.IO) {
                PiImageCache.readThrough(image.cacheKey, boxWidthPx, boxHeightPx) {
                    underImageDecodeGate { decodePiImageSource(image, boxWidthPx, boxHeightPx) }
                }
            }
            value = if (result != null) ViewerDecodeState.Ready(result) else ViewerDecodeState.Failed
        }

        val animatedPainter = app.pi.bridge.rememberAnimatedPainterFor(image.cacheKey, boxWidthPx) {
            runCatching {
                when (image) {
                    is PiImageViewerSource.Wire ->
                        if (image.base64.length > 12_000_000) null else Base64.decode(image.base64, Base64.DEFAULT)
                    is PiImageViewerSource.HostFile ->
                        if (image.file.length() > MAX_INLINE_IMAGE_BYTES) null else image.file.readBytes()
                }
            }.getOrNull()
        }

        val sourcePixels by produceState<ImagePixels?>(null, image.cacheKey) {
            value = withContext(Dispatchers.IO) { readSourcePixels(image) }
        }

        when (val state = decodeState) {
            ViewerDecodeState.Pending -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(interactionSource = null, indication = null, onClick = { currentOnTap() }),
                )
            }

            ViewerDecodeState.Failed -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(interactionSource = null, indication = null, onClick = { currentOnTap() })
                        .padding(PiSpacing.pageHorizontal),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tr(
                            "这张图片无法解码（${image.mimeType.ifEmpty { "image" }}）。",
                            "Unable to decode this image (${image.mimeType.ifEmpty { "image" }}).",
                        ),
                        style = PiTheme.text.meta,
                        color = errorTextColor,
                    )
                }
            }

            is ViewerDecodeState.Ready -> {
                val decoded = state.bitmap
                val fit = viewerFit(boxWidthPx, boxHeightPx, decoded.width, decoded.height)
                val fittedWidth = decoded.width * fit
                val fittedHeight = decoded.height * fit

                val scale = remember(image.cacheKey) { Animatable(MIN_SCALE) }
                val panX = remember(image.cacheKey) { Animatable(0f) }
                val panY = remember(image.cacheKey) { Animatable(0f) }
                val dismissOffsetY = remember(image.cacheKey) { Animatable(0f) }

                var zoomIntent by remember(image.cacheKey) { mutableFloatStateOf(MIN_SCALE) }
                var animating by remember(image.cacheKey) { mutableStateOf(false) }
                var animationEpoch by remember(image.cacheKey) { mutableIntStateOf(0) }
                var block by remember(image.cacheKey) { mutableStateOf<DetailBlock?>(null) }

                val source = sourcePixels
                val maxScale = maxZoomForSource(
                    fittedWidthPx = fittedWidth,
                    fittedHeightPx = fittedHeight,
                    sourceWidthPx = source?.width,
                    sourceHeightPx = source?.height,
                    hardCeiling = MAX_SCALE,
                )
                val latestMaxScale by rememberUpdatedState(maxScale)
                val latestFittedWidth by rememberUpdatedState(fittedWidth)
                val latestFittedHeight by rememberUpdatedState(fittedHeight)
                val latestBoxWidth by rememberUpdatedState(boxWidthPx.toFloat())
                val latestBoxHeight by rememberUpdatedState(boxHeightPx.toFloat())

                // 翻走后重置离屏页缩放状态，保证滑回来时干净回到 1×。
                LaunchedEffect(isActivePage) {
                    if (!isActivePage && (scale.value != MIN_SCALE || panX.value != 0f || panY.value != 0f)) {
                        zoomIntent = MIN_SCALE
                        scale.snapTo(MIN_SCALE)
                        panX.snapTo(0f)
                        panY.snapTo(0f)
                        dismissOffsetY.snapTo(0f)
                        block = null
                    }
                }

                // 外部点击缩放复位胶囊（如 2.8×）时平滑回到 1×。
                LaunchedEffect(resetZoomSignal) {
                    if (resetZoomSignal > 0 && scale.value > MIN_SCALE + 0.01f) {
                        val epoch = ++animationEpoch
                        zoomIntent = MIN_SCALE
                        animating = true
                        try {
                            coroutineScope {
                                launch { scale.animateTo(MIN_SCALE, tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing)) }
                                launch { panX.animateTo(0f, tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing)) }
                                launch { panY.animateTo(0f, tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing)) }
                            }
                            currentOnScaleChanged(MIN_SCALE)
                        } finally {
                            if (animationEpoch == epoch) animating = false
                        }
                    }
                }

                // 源图尺寸异步读到后若上限降低，收紧当前倍率。
                LaunchedEffect(maxScale) {
                    if (scale.value > maxScale) {
                        scale.snapTo(maxScale)
                        val clamped = transformWithCentroid(
                            currentScale = maxScale,
                            currentPanX = panX.value,
                            currentPanY = panY.value,
                            zoomChange = 1f,
                            panDeltaX = 0f,
                            panDeltaY = 0f,
                            centroidX = latestBoxWidth / 2f,
                            centroidY = latestBoxHeight / 2f,
                            fittedWidthPx = fittedWidth,
                            fittedHeightPx = fittedHeight,
                            boxWidthPx = latestBoxWidth,
                            boxHeightPx = latestBoxHeight,
                            minScale = MIN_SCALE,
                            maxScale = maxScale,
                        )
                        panX.snapTo(clamped.panX)
                        panY.snapTo(clamped.panY)
                        zoomIntent = maxScale
                        currentOnScaleChanged(maxScale)
                    }
                }

                // 静止后按源图坐标区域高清解码（支持全 8 种 EXIF 方向）。
                LaunchedEffect(image.cacheKey, decoded, source) {
                    if (source == null) return@LaunchedEffect
                    snapshotFlow {
                        if (animating || abs(dismissOffsetY.value) > 1f) null
                        else ZoomProbe(scale.value, panX.value, panY.value)
                    }
                        .settledProbes(ZOOM_SETTLE_MILLIS)
                        .collectLatest { settled ->
                            val visible = zoomVisibleSourceRect(
                                boxWidthPx = boxWidthPx,
                                boxHeightPx = boxHeightPx,
                                baseWidthPx = decoded.width,
                                baseHeightPx = decoded.height,
                                sourceWidthPx = source.width,
                                sourceHeightPx = source.height,
                                scale = settled.scale,
                                panX = settled.panX,
                                panY = settled.panY,
                            )
                            if (visible == null) {
                                block = null
                                return@collectLatest
                            }
                            val held = block
                            val window = zoomDecodeWindow(
                                visible = visible,
                                sourceWidthPx = source.width,
                                sourceHeightPx = source.height,
                                baseWidthPx = decoded.width,
                                baseHeightPx = decoded.height,
                                budgetPixels = detailBudgetPixels(boxWidthPx, boxHeightPx),
                            )
                            when {
                                window == null -> if (held == null || !zoomDecodeWindowCovers(held.window, visible)) {
                                    block = null
                                }
                                held != null && zoomDecodeWindowCovers(held.window, visible) -> Unit
                                else -> {
                                    val decoded2 = withContext(Dispatchers.IO) {
                                        underImageDecodeGate { decodePiImageRegion(image, window, source) }
                                    }
                                    if (decoded2 != null) block = DetailBlock(window, decoded2)
                                }
                            }
                        }
                }

                // 视口坐标系手势层（位于 graphicsLayer 之外）：
                // 1) 双指捏合以手指中心为锚点，不漂移；
                // 2) 1× 水平滑动原样透传给 HorizontalPager，不打架；
                // 3) 1× 向下拖动跟手缩小+淡出背景，松手超过阈值关闭；
                // 4) 放大后单指 1:1 跟手平移；
                // 5) 单击显隐工具栏，双击以点击点为锚点平滑缩放 1× ⇄ ~2.75×。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(image.cacheKey, enableSwipeDismiss) {
                            val touchSlop = viewConfiguration.touchSlop
                            awaitEachGesture {
                                val firstDown = awaitFirstDown(requireUnconsumed = false)
                                var pastTouchSlop = false
                                var pinchActive = false
                                var verticalDismissMode = false
                                var horizontalIgnored = false
                                var totalDx = 0f
                                var totalDy = 0f
                                var lastMoveTimeMs = firstDown.uptimeMillis
                                var velocityY = 0f

                                do {
                                    val event = awaitPointerEvent()
                                    val pressedCount = event.changes.count { it.pressed }
                                    if (pressedCount == 0) break

                                    if (pressedCount >= 2) {
                                        pinchActive = true
                                        verticalDismissMode = false
                                        horizontalIgnored = false
                                        pastTouchSlop = true
                                        val zoom = event.calculateZoom()
                                        val pan = event.calculatePan()
                                        val centroid = event.calculateCentroid(useCurrent = false)
                                        if (zoom != 1f || pan != Offset.Zero) {
                                            event.changes.forEach { change ->
                                                if (change.positionChanged()) change.consume()
                                            }
                                            val softMin = MIN_SCALE * 0.85f
                                            val softMax = latestMaxScale * 1.12f
                                            val next = transformWithCentroid(
                                                currentScale = scale.value,
                                                currentPanX = panX.value,
                                                currentPanY = panY.value,
                                                zoomChange = zoom,
                                                panDeltaX = pan.x,
                                                panDeltaY = pan.y,
                                                centroidX = centroid.x,
                                                centroidY = centroid.y,
                                                fittedWidthPx = latestFittedWidth,
                                                fittedHeightPx = latestFittedHeight,
                                                boxWidthPx = latestBoxWidth,
                                                boxHeightPx = latestBoxHeight,
                                                minScale = softMin,
                                                maxScale = softMax,
                                            )
                                            zoomIntent = next.scale.coerceIn(MIN_SCALE, latestMaxScale)
                                            currentOnScaleChanged(next.scale)
                                            scope.launch {
                                                if (dismissOffsetY.value != 0f) {
                                                    dismissOffsetY.snapTo(0f)
                                                    currentOnSwipeFraction(0f)
                                                }
                                                scale.snapTo(next.scale)
                                                panX.snapTo(next.panX)
                                                panY.snapTo(next.panY)
                                            }
                                        }
                                    } else if (!pinchActive) {
                                        val pan = event.calculatePan()
                                        totalDx += pan.x
                                        totalDy += pan.y
                                        if (!pastTouchSlop && hypot(totalDx, totalDy) > touchSlop) {
                                            pastTouchSlop = true
                                            if (scale.value <= MIN_SCALE + 0.02f) {
                                                if (enableSwipeDismiss && totalDy > 0f && abs(totalDy) > abs(totalDx) * 1.15f) {
                                                    verticalDismissMode = true
                                                } else {
                                                    horizontalIgnored = true
                                                }
                                            }
                                        }

                                        if (pastTouchSlop && !horizontalIgnored) {
                                            if (scale.value > MIN_SCALE + 0.02f) {
                                                // 放大态 1:1 跟手平移
                                                event.changes.forEach { change ->
                                                    if (change.positionChanged()) change.consume()
                                                }
                                                val limitX = panLimit(scale.value, latestFittedWidth, latestBoxWidth)
                                                val limitY = panLimit(scale.value, latestFittedHeight, latestBoxHeight)
                                                val nextX = (panX.value + pan.x).coerceIn(-limitX, limitX)
                                                val nextY = (panY.value + pan.y).coerceIn(-limitY, limitY)
                                                scope.launch {
                                                    panX.snapTo(nextX)
                                                    panY.snapTo(nextY)
                                                }
                                            } else if (verticalDismissMode) {
                                                event.changes.forEach { change ->
                                                    if (change.positionChanged()) change.consume()
                                                }
                                                val nowMs = event.changes.firstOrNull()?.uptimeMillis ?: lastMoveTimeMs
                                                val dtSec = ((nowMs - lastMoveTimeMs).coerceAtLeast(1L)) / 1000f
                                                velocityY = pan.y / dtSec
                                                lastMoveTimeMs = nowMs
                                                val nextOffset = (dismissOffsetY.value + pan.y).coerceAtLeast(-32f)
                                                val fraction = swipeDismissProgress(nextOffset.coerceAtLeast(0f), dismissThresholdPx * 1.8f)
                                                currentOnSwipeFraction(fraction)
                                                scope.launch { dismissOffsetY.snapTo(nextOffset) }
                                            }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })

                                // 抬手收尾：弹性缩放回弹 / 下拉关闭判定
                                if (verticalDismissMode) {
                                    val dragged = dismissOffsetY.value
                                    val shouldDismiss = dragged >= dismissThresholdPx ||
                                        (dragged >= flingDismissMinOffsetPx && velocityY >= flingDismissVelocityPxPerSec)
                                    if (shouldDismiss) {
                                        scope.launch {
                                            currentOnSwipeFraction(1f)
                                            dismissOffsetY.animateTo(
                                                targetValue = latestBoxHeight * 0.45f,
                                                animationSpec = tween(140, easing = FastOutSlowInEasing),
                                            )
                                            currentOnDismiss()
                                        }
                                    } else {
                                        scope.launch {
                                            dismissOffsetY.animateTo(
                                                targetValue = 0f,
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                                    stiffness = Spring.StiffnessMediumLow,
                                                ),
                                            )
                                            currentOnSwipeFraction(0f)
                                        }
                                    }
                                } else if (scale.value < MIN_SCALE || scale.value > latestMaxScale) {
                                    val targetScale = scale.value.coerceIn(MIN_SCALE, latestMaxScale)
                                    val limitX = panLimit(targetScale, latestFittedWidth, latestBoxWidth)
                                    val limitY = panLimit(targetScale, latestFittedHeight, latestBoxHeight)
                                    val targetX = if (targetScale <= MIN_SCALE) 0f else panX.value.coerceIn(-limitX, limitX)
                                    val targetY = if (targetScale <= MIN_SCALE) 0f else panY.value.coerceIn(-limitY, limitY)
                                    zoomIntent = targetScale
                                    val epoch = ++animationEpoch
                                    scope.launch {
                                        animating = true
                                        try {
                                            coroutineScope {
                                                launch { scale.animateTo(targetScale, spring(stiffness = Spring.StiffnessMediumLow)) }
                                                launch { panX.animateTo(targetX, spring(stiffness = Spring.StiffnessMediumLow)) }
                                                launch { panY.animateTo(targetY, spring(stiffness = Spring.StiffnessMediumLow)) }
                                            }
                                            currentOnScaleChanged(targetScale)
                                        } finally {
                                            if (animationEpoch == epoch) animating = false
                                        }
                                    }
                                }
                            }
                        }
                        .pointerInput(image.cacheKey) {
                            detectTapGestures(
                                onTap = { currentOnTap() },
                                onDoubleTap = { tapOffset ->
                                    val target = doubleTapZoomTarget(
                                        currentScale = zoomIntent,
                                        tapX = tapOffset.x,
                                        tapY = tapOffset.y,
                                        fittedWidthPx = latestFittedWidth,
                                        fittedHeightPx = latestFittedHeight,
                                        boxWidthPx = latestBoxWidth,
                                        boxHeightPx = latestBoxHeight,
                                        minScale = MIN_SCALE,
                                        maxScale = latestMaxScale,
                                    )
                                    zoomIntent = target.scale
                                    currentOnScaleChanged(target.scale)
                                    val epoch = ++animationEpoch
                                    scope.launch {
                                        animating = true
                                        try {
                                            coroutineScope {
                                                launch {
                                                    scale.animateTo(
                                                        target.scale,
                                                        tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing),
                                                    )
                                                }
                                                launch {
                                                    panX.animateTo(
                                                        target.panX,
                                                        tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing),
                                                    )
                                                }
                                                launch {
                                                    panY.animateTo(
                                                        target.panY,
                                                        tween(ZOOM_ANIMATION_MILLIS, easing = FastOutSlowInEasing),
                                                    )
                                                }
                                            }
                                            currentOnScaleChanged(target.scale)
                                        } finally {
                                            if (animationEpoch == epoch) animating = false
                                        }
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val dismissDrag = dismissOffsetY.value
                    val dismissScale = if (dismissDrag > 0f) {
                        val p = swipeDismissProgress(dismissDrag, dismissThresholdPx * 2.2f)
                        (1f - p * 0.16f).coerceIn(0.84f, 1f)
                    } else {
                        1f
                    }
                    Box(
                        modifier = Modifier
                            .size(
                                width = with(density) { fittedWidth.toDp() },
                                height = with(density) { fittedHeight.toDp() },
                            )
                            .graphicsLayer {
                                val effectiveScale = scale.value * dismissScale
                                scaleX = effectiveScale
                                scaleY = effectiveScale
                                translationX = panX.value
                                translationY = panY.value + dismissDrag
                            },
                        contentAlignment = Alignment.TopStart,
                    ) {
                        if (animatedPainter != null) {
                            Image(
                                painter = animatedPainter,
                                contentDescription = tr("放大的图片", "Zoomed image"),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Image(
                                bitmap = decoded.asImageBitmap(),
                                contentDescription = tr("放大的图片", "Zoomed image"),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        val held = if (animatedPainter != null) null else block
                        if (source != null && held != null) {
                            val at = zoomDecodePlacement(
                                window = held.window,
                                boxWidthPx = boxWidthPx,
                                boxHeightPx = boxHeightPx,
                                baseWidthPx = decoded.width,
                                baseHeightPx = decoded.height,
                                sourceWidthPx = source.width,
                                sourceHeightPx = source.height,
                            )
                            Image(
                                bitmap = held.bitmap.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier
                                    .offset(
                                        x = with(density) { at.left.toDp() },
                                        y = with(density) { at.top.toDp() },
                                    )
                                    .size(
                                        width = with(density) { at.width.toDp() },
                                        height = with(density) { at.height.toDp() },
                                    ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryCircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(GALLERY_PILL_BG)
            .border(0.5.dp, GALLERY_PILL_BORDER, CircleShape)
            .clickable(onClickLabel = contentDescription, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ZoomResetPill(
    scale: Float,
    onClick: () -> Unit,
) {
    val label = String.format(Locale.US, "%.1f×", scale)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(GALLERY_PILL_BG)
            .border(0.5.dp, GALLERY_PILL_BORDER, RoundedCornerShape(999.dp))
            .clickable(onClickLabel = tr("重置缩放", "Reset zoom"), onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
            color = Color.White,
        )
    }
}

@Composable
private fun GalleryActionPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val contentColor = when {
        !enabled -> GALLERY_SUBTEXT.copy(alpha = 0.5f)
        destructive -> GALLERY_DESTRUCTIVE
        else -> Color.White
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(GALLERY_PILL_BG)
            .border(
                width = 0.5.dp,
                color = if (destructive) GALLERY_DESTRUCTIVE.copy(alpha = 0.35f) else GALLERY_PILL_BORDER,
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(enabled = enabled, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = contentColor,
        )
    }
}

@Composable
private fun GalleryScrubberThumb(
    source: PiImageViewerSource,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val thumbSizeDp = if (selected) 48.dp else 42.dp
    val thumbPx = with(LocalDensity.current) { 56.dp.roundToPx() }
    val bitmap by produceState<Bitmap?>(null, source.cacheKey, thumbPx) {
        value = withContext(Dispatchers.IO) {
            PiImageCache.readThrough(source.cacheKey, thumbPx, thumbPx) {
                underImageDecodeGate { decodePiImageSource(source, thumbPx, thumbPx) }
            }
        }
    }
    Surface(
        modifier = Modifier
            .size(thumbSizeDp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = Color(0xFF1C1C22),
        border = BorderStroke(
            width = if (selected) 2.dp else 0.75.dp,
            color = if (selected) Color.White else GALLERY_PILL_BORDER,
        ),
    ) {
        val decoded = bitmap
        if (decoded != null) {
            Image(
                bitmap = decoded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun formatImageMetaLine(pixels: ImagePixels?, mimeType: String): String? {
    val subtype = mimeType.substringBefore(';').substringAfter('/', "")
        .uppercase(Locale.US)
        .let { if (it == "JPEG") "JPG" else it }
        .takeIf { it.isNotBlank() && it != "*" }
    val dims = pixels?.let { "${it.width}×${it.height}" }
    return listOfNotNull(dims, subtype).joinToString(" · ").takeIf { it.isNotEmpty() }
}

private fun decodePiImageSource(image: PiImageViewerSource, width: Int, height: Int): Bitmap? =
    when (image) {
        is PiImageViewerSource.Wire -> decodePiImage(image.base64, width, height)
        is PiImageViewerSource.HostFile -> decodePiImageFile(image.file, width, height)
    }

private suspend fun <T> underImageDecodeGate(block: suspend () -> T): T =
    piImageDecodeGate.withPermit { block() }

private data class DetailBlock(val window: ZoomDecodeWindow, val bitmap: Bitmap)

/**
 * 区域高清解码：按源图坐标只解当前视口可见块，支持全部 8 种 EXIF 方向（将已摆正坐标映射回
 * 存储坐标解码后再摆正），确保 12MP 竖拍相机照片放大后同样清晰锐利且不侧倒。
 */
private fun decodePiImageRegion(
    image: PiImageViewerSource,
    window: ZoomDecodeWindow,
    source: ImagePixels,
): Bitmap? = runCatching {
    if (window.width <= 0 || window.height <= 0 || window.sample <= 0) return null
    val bytes = when (image) {
        is PiImageViewerSource.Wire -> Base64.decode(image.base64, Base64.DEFAULT)
        is PiImageViewerSource.HostFile -> image.file.readBytes()
    }
    val transform = PiExifOrientation.transformFor(PiExifOrientation.read(bytes))
    val swapsAxes = PiExifOrientation.swapsAxes(transform)
    val expectedStoredWidth = if (swapsAxes) source.height else source.width
    val expectedStoredHeight = if (swapsAxes) source.width else source.height

    val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
    } else {
        @Suppress("DEPRECATION")
        BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
    } ?: return null
    try {
        if (decoder.width != expectedStoredWidth || decoder.height != expectedStoredHeight) return null
        val storedRect = orientedRectToStoredRect(
            rect = SourceRect(window.left, window.top, window.right, window.bottom),
            orientedWidth = source.width,
            orientedHeight = source.height,
            transform = transform,
        )
        val rawRegion = decoder.decodeRegion(
            Rect(storedRect.left, storedRect.top, storedRect.right, storedRect.bottom),
            BitmapFactory.Options().apply { inSampleSize = window.sample },
        ) ?: return null
        if (transform == PiExifOrientation.Transform.NONE) return rawRegion
        val matrix = Matrix().apply {
            setValues(PiExifOrientation.matrixFor(transform, rawRegion.width, rawRegion.height))
        }
        val rotated = runCatching {
            Bitmap.createBitmap(rawRegion, 0, 0, rawRegion.width, rawRegion.height, matrix, false)
        }.getOrNull()
        if (rotated !== rawRegion) rawRegion.recycle()
        rotated
    } finally {
        decoder.recycle()
    }
}.getOrNull()

private fun readSourcePixels(image: PiImageViewerSource): ImagePixels? = when (image) {
    is PiImageViewerSource.Wire -> naturalImagePixels(image.base64)
    is PiImageViewerSource.HostFile -> readImageHeader(hostFileHeaderBytes(image.file))
}

private fun hostFileHeaderBytes(file: File): ByteArray = runCatching {
    file.inputStream().use { input ->
        val buffer = ByteArray(HEADER_JPEG_SEARCH_BYTES)
        var read = 0
        while (read < buffer.size) {
            val count = input.read(buffer, read, buffer.size - read)
            if (count <= 0) break
            read += count
        }
        if (read == buffer.size) buffer else buffer.copyOf(read)
    }
}.getOrDefault(ByteArray(0))

private fun saveImage(context: Context, image: PiImageViewerSource): String = try {
    when (image) {
        is PiImageViewerSource.Wire -> {
            val name = wireImageName(image.mimeType, System.currentTimeMillis())
            AppFileExport.export(
                context = context,
                name = name,
                text = null,
                base64 = image.base64,
                mimeType = image.mimeType,
            )
            tr("已保存到 Download/$name", "Saved to Download/$name")
        }

        is PiImageViewerSource.HostFile -> {
            AppFileExport.export(
                context = context,
                name = image.file.name,
                text = null,
                base64 = null,
                mimeType = image.mimeType,
                sourceFile = image.file,
            )
            tr("已保存到 Download/${image.file.name}", "Saved to Download/${image.file.name}")
        }
    }
} catch (error: DeviceActionException) {
    tr("保存失败：${error.denial.reason}", "Save failed: ${error.denial.reason}") + (error.denial.hint?.let { " $it" } ?: "")
} catch (error: Exception) {
    tr("保存失败：${error::class.java.simpleName}: ${error.message}", "Save failed: ${error::class.java.simpleName}: ${error.message}")
}

/**
 * 在 IO 线程准备好系统分享所需的 FileProvider URI 与 Chooser Intent（含 ClipData 预览与读权限），
 * 由调用方切回主线程启动 Activity。
 */
private fun prepareShareIntent(context: Context, image: PiImageViewerSource): Intent {
    val authority = "${context.packageName}.fileprovider"
    val shareFile: File = when (image) {
        is PiImageViewerSource.HostFile -> {
            if (runCatching { FileProvider.getUriForFile(context, authority, image.file) }.isSuccess) {
                image.file
            } else {
                stageShareFile(context, AppFileExport.sanitizeName(image.file.name.ifBlank { "image.png" })) { out ->
                    image.file.inputStream().use { it.copyTo(out) }
                }
            }
        }
        is PiImageViewerSource.Wire -> {
            val name = wireImageName(image.mimeType, System.currentTimeMillis())
            val bytes = Base64.decode(image.base64, Base64.DEFAULT)
            if (bytes.isEmpty()) throw IllegalStateException("empty image")
            stageShareFile(context, name) { out -> out.write(bytes) }
        }
    }
    val uri = FileProvider.getUriForFile(context, authority, shareFile)
    val mime = image.mimeType.substringBefore(';').trim().let {
        if (it.startsWith("image/")) it else "image/*"
    }
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, tr("分享图片", "Share image")).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

private fun stageShareFile(context: Context, name: String, write: (java.io.OutputStream) -> Unit): File {
    val cacheDir = File(context.filesDir, "pi/share-cache").apply { mkdirs() }
    val cutoffMs = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
    cacheDir.listFiles()?.forEach { stale ->
        if (stale.isFile && stale.lastModified() < cutoffMs) runCatching { stale.delete() }
    }
    val target = File(cacheDir, "${System.currentTimeMillis()}_$name")
    target.outputStream().use(write)
    return target
}

private fun wireImageName(mimeType: String, nowMs: Long): String {
    val subtype = mimeType.substringBefore(';').substringAfter('/', "").lowercase(Locale.US)
        .let { if (it == "svg+xml") "svg" else it }
    val extension = subtype.filter { it.isLetterOrDigit() }.ifEmpty { "img" }
    return "pi-image-$nowMs.$extension"
}

private val GALLERY_BACKDROP = Color(0xFF0A0A0D)
private val GALLERY_PILL_BG = Color(0xB818181D)
private val GALLERY_PILL_BORDER = Color(0x38FFFFFF)
private val GALLERY_SUBTEXT = Color(0xFFB8B8C2)
private val GALLERY_DESTRUCTIVE = Color(0xFFFF7A7A)

private const val MIN_SCALE = 1f
private const val MAX_SCALE = 8f
private const val ZOOM_ANIMATION_MILLIS = 220
private const val ZOOM_SETTLE_MILLIS = 100L

private sealed interface ViewerDecodeState {
    data object Pending : ViewerDecodeState
    data class Ready(val bitmap: Bitmap) : ViewerDecodeState
    data object Failed : ViewerDecodeState
}
