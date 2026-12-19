package app.pi.ui.blocks

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import android.util.Base64
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlin.math.sqrt
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.i18n.tr
import app.pi.protocol.PiImage
import app.pi.ui.screens.PiExifOrientation
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 聊天上下文区域图片展示块（用户消息气泡、工具返回截图通用）：
 *
 *  - **单图**：按图片头信息（含 EXIF 方向）在帧 0 直接算出实际等比展示宽高（宽图贴满容器宽，
 *    竖屏长截图收窄至实际拟合宽度而非撑成大块灰边留白），`ContentScale.Fit` 保证 100% 完整
 *    不裁切、零布局跳动（严禁在 `LazyColumn` 行内使用 `BoxWithConstraints`）。
 *  - **多图**：2 张 1×2、3 张 1×3（告别畸形半行空洞）、4 张 2×2、5–9 张 3 列规整网格，
 *    超过 9 张在末格显示 `+N` 角标；每格保持 `ContentScale.Fit` 显示全图。
 *  - **画廊联动**：点击任意一格（包括 `+N` 格）都会把整组 [images] 与当前下标交给 [onImageClick]，
 *    直接打开可左右滑动的多图画廊，不再有任何图片被藏死看不见。
 */
@Composable
fun ImageGridBlock(
    images: List<PiImage>,
    modifier: Modifier = Modifier,
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
    maxWidthDp: Dp? = null,
    maxSingleHeightFraction: Float = SINGLE_IMAGE_MAX_HEIGHT_FRACTION,
) {
    if (images.isEmpty()) return
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val availableWidthDp = (maxWidthDp ?: (screenWidthDp.dp - PiSpacing.pageHorizontal * 2)).coerceAtLeast(120.dp)
    val spacing = PiSpacing.gutter

    if (images.size == 1) {
        val image = images[0]
        val headerAspect = remember(image.base64) { naturalImageAspect(image.base64) }
        val maxWidthPx = with(density) { availableWidthDp.roundToPx() }
        val capPx = with(density) { (screenHeightDp * maxSingleHeightFraction).dp.roundToPx() }
        val minWidthPx = with(density) { SINGLE_IMAGE_MIN_WIDTH.roundToPx() }
        val boxAspect = headerAspect ?: SINGLE_IMAGE_FALLBACK_ASPECT
        val displayBox = singleImageDisplayBoxPx(
            maxWidthPx = maxWidthPx,
            maxHeightPx = capPx,
            aspect = boxAspect,
            minWidthPx = minWidthPx,
        )
        val displayWidthDp = with(density) { displayBox.width.toDp() }
        val displayHeightDp = with(density) { displayBox.height.toDp() }

        DecodedImageSurface(
            image = image,
            index = 0,
            targetWidthPx = displayBox.width,
            targetHeightPx = displayBox.height,
            headerAspect = headerAspect,
            shape = PiShapes.card,
            modifier = modifier.size(width = displayWidthDp, height = displayHeightDp),
            onClick = onImageClick?.let { open -> { open(images, 0) } },
        )
        return
    }

    val visible = images.size.coerceAtMost(MAX_GRID_IMAGES)
    val columns = imageGridColumns(visible)
    val cellWidthDp = ((availableWidthDp - spacing * (columns - 1)) / columns.toFloat()).coerceAtLeast(64.dp)
    val cellPx = with(density) { cellWidthDp.roundToPx() }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        var index = 0
        while (index < visible) {
            val remaining = visible - index
            val inRow = remaining.coerceAtMost(columns)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                for (slot in 0 until inRow) {
                    val position = index + slot
                    val overflow = if (position == visible - 1 && images.size > MAX_GRID_IMAGES) {
                        images.size - MAX_GRID_IMAGES
                    } else {
                        0
                    }
                    val image = images[position]
                    val headerAspect = remember(image.base64) { naturalImageAspect(image.base64) }
                    DecodedImageSurface(
                        image = image,
                        index = position,
                        targetWidthPx = cellPx,
                        targetHeightPx = cellPx,
                        headerAspect = headerAspect,
                        overflow = overflow,
                        shape = PiShapes.card,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f),
                        onClick = onImageClick?.let { open -> { open(images, position) } },
                    )
                }
                for (empty in inRow until columns) {
                    Spacer(Modifier.weight(1f))
                }
            }
            index += inRow
        }
    }
}

/**
 * 专注折叠模式（Compact Trace）专属紧凑图片带：
 *  - 单图：紧凑等比缩略卡片（高度封顶 148dp），一眼看清又不抢正文视觉焦点；
 *  - 多图：恒定 96dp 高度横向胶片带，所有图片全部可见可横向滑动（不隐藏、不裁切），
 *    点击任意一张直接打开整组多图画廊并定位到该张。
 */
@Composable
internal fun CompactActivityImageStrip(
    images: List<PiImage>,
    maxWidthDp: Dp,
    modifier: Modifier = Modifier,
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) {
    if (images.isEmpty()) return
    val density = LocalDensity.current
    val safeMaxWidthDp = maxWidthDp.coerceAtLeast(120.dp)

    if (images.size == 1) {
        val image = images[0]
        val headerAspect = remember(image.base64) { naturalImageAspect(image.base64) }
        val maxWidthPx = with(density) { safeMaxWidthDp.roundToPx() }
        val capPx = with(density) { COMPACT_SINGLE_MAX_HEIGHT.roundToPx() }
        val minWidthPx = with(density) { 84.dp.roundToPx() }
        val displayBox = singleImageDisplayBoxPx(
            maxWidthPx = maxWidthPx,
            maxHeightPx = capPx,
            aspect = headerAspect ?: SINGLE_IMAGE_FALLBACK_ASPECT,
            minWidthPx = minWidthPx,
        )
        DecodedImageSurface(
            image = image,
            index = 0,
            targetWidthPx = displayBox.width,
            targetHeightPx = displayBox.height,
            headerAspect = headerAspect,
            shape = COMPACT_STRIP_SHAPE,
            modifier = modifier.size(
                width = with(density) { displayBox.width.toDp() },
                height = with(density) { displayBox.height.toDp() },
            ),
            onClick = onImageClick?.let { open -> { open(images, 0) } },
        )
        return
    }

    val stripHeightDp = COMPACT_MULTI_STRIP_HEIGHT
    val stripHeightPx = with(density) { stripHeightDp.roundToPx() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        images.forEachIndexed { idx, image ->
            val headerAspect = remember(image.base64) { naturalImageAspect(image.base64) }
            val cardWidthDp = compactStripCardWidthDp(headerAspect, stripHeightDp.value).dp
            val cardWidthPx = with(density) { cardWidthDp.roundToPx() }
            DecodedImageSurface(
                image = image,
                index = idx,
                targetWidthPx = cardWidthPx,
                targetHeightPx = stripHeightPx,
                headerAspect = headerAspect,
                badgeIndex = if (images.size >= 3) idx + 1 else null,
                shape = COMPACT_STRIP_SHAPE,
                modifier = Modifier
                    .width(cardWidthDp)
                    .height(stripHeightDp),
                onClick = onImageClick?.let { open -> { open(images, idx) } },
            )
        }
    }
}

@Composable
private fun DecodedImageSurface(
    image: PiImage,
    index: Int,
    targetWidthPx: Int,
    targetHeightPx: Int,
    headerAspect: Float?,
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    overflow: Int = 0,
    badgeIndex: Int? = null,
    onClick: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val boxAspect = if (targetHeightPx > 0) targetWidthPx.toFloat() / targetHeightPx else 1f
    val sample = fitBoxPx(targetWidthPx, targetHeightPx, headerAspect ?: boxAspect)
    val state by produceState<CellImage>(
        CellImage.Pending,
        image.base64,
        sample.width,
        sample.height,
    ) {
        value = CellImage.Ready(
            withContext(Dispatchers.IO) {
                PiImageCache.readThrough(image.base64, sample.width, sample.height) {
                    piImageDecodeGate.withPermit {
                        decodePiImage(image.base64, sample.width, sample.height)
                    }
                }
            },
        )
    }
    val decoded = (state as? CellImage.Ready)?.bitmap
    val isGif = remember(image.mimeType) {
        image.mimeType.substringBefore(';').trim().equals("image/gif", ignoreCase = true)
    }

    Surface(
        modifier = modifier
            .clip(shape)
            .then(
                if (onClick == null) {
                    Modifier
                } else {
                    Modifier.clickable(
                        onClickLabel = tr("查看大图", "View full image"),
                        onClick = onClick,
                    )
                },
            ),
        shape = shape,
        color = palette.cardBg,
        border = BorderStroke(PiSpacing.hairline, palette.borderMuted.copy(alpha = 0.5f)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (decoded != null) {
                Image(
                    bitmap = decoded.asImageBitmap(),
                    contentDescription = tr("第 ${index + 1} 张图片，点击查看大图", "Image ${index + 1}, tap to view full size"),
                    // 永远保持 Fit，缩略图必须完整呈现整张图内容，不裁切关键信息。
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (state is CellImage.Ready) {
                Column(
                    modifier = Modifier.padding(PiSpacing.inline),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = tr("图片 ${index + 1}", "Image ${index + 1}"),
                        style = PiTheme.text.monoSmall,
                        color = palette.toolOutput,
                    )
                    Text(
                        text = image.mimeType.ifEmpty { "image" },
                        style = PiTheme.text.monoSmall,
                        color = palette.toolOutput,
                    )
                }
            }

            if (isGif && overflow <= 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "GIF",
                        style = PiTheme.text.monoSmall.copy(
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                    )
                }
            }

            if (badgeIndex != null && overflow <= 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color.Black.copy(alpha = 0.54f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = badgeIndex.toString(),
                        style = PiTheme.text.monoSmall.copy(
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = Color.White,
                    )
                }
            }

            if (overflow > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.56f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+$overflow",
                        style = PiTheme.text.mono.copy(
                            fontSize = 18.sp,
                            lineHeight = 22.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Color(0xFFF7F8FA),
                    )
                }
            }
        }
    }
}

private sealed interface CellImage {
    data object Pending : CellImage
    data class Ready(val bitmap: Bitmap?) : CellImage
}

/**
 * Decoded from the wire's inline base64 (with EXIF orientation normalized); null keeps the placeholder.
 */
internal fun decodePiImage(base64: String, targetWidth: Int = 0, targetHeight: Int = 0): Bitmap? {
    if (!encodedImageWithinBudget(base64DecodedBytes(base64.length))) return null
    return runCatching { Base64.decode(base64, Base64.DEFAULT) }
        .getOrNull()
        ?.let { bytes -> decodePiImageBytes(bytes, targetWidth, targetHeight) }
}

/**
 * Decoded from a local host file (with EXIF orientation normalized and 8 MiB encoded guard).
 */
internal fun decodePiImageFile(file: File, targetWidth: Int = 0, targetHeight: Int = 0): Bitmap? {
    if (!encodedImageWithinBudget(file.length())) return null
    return runCatching { file.readBytes() }
        .getOrNull()
        ?.let { bytes -> decodePiImageBytes(bytes, targetWidth, targetHeight) }
}

/**
 * 统一位图解码入口：wire base64 与宿主文件共用，内含 SVG 栅格化、按框降采样、面积预算守卫，
 * 以及 EXIF 方向自动摆正（解决竖拍快路径 JPEG 在缩略图与全屏查看器中侧倒的问题）。
 */
private fun decodePiImageBytes(bytes: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap? =
    runCatching {
        if (app.pi.bridge.GuestImageBytes.looksLikeSvg(bytes)) {
            return@runCatching app.pi.bridge.rasterizeSvg(bytes, targetWidth * 2, allowUpscaleFactor = 8f)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    if (targetWidth > 0 && targetHeight > 0 && srcW > 0 && srcH > 0) {
                        var scale = minOf(
                            1.0,
                            maxOf(targetWidth.toDouble() / srcW.toDouble(), targetHeight.toDouble() / srcH.toDouble()),
                        )
                        var outW = (srcW * scale).roundToInt().coerceAtLeast(1)
                        var outH = (srcH * scale).roundToInt().coerceAtLeast(1)
                        val budget = targetWidth.toLong() * targetHeight.toLong() * DECODE_AREA_BUDGET_FACTOR
                        val area = outW.toLong() * outH.toLong()
                        if (budget > 0L && area > budget) {
                            scale *= sqrt(budget.toDouble() / area.toDouble())
                            outW = (srcW * scale).roundToInt().coerceAtLeast(1)
                            outH = (srcH * scale).roundToInt().coerceAtLeast(1)
                        }
                        if (outW < srcW || outH < srcH) {
                            decoder.setTargetSize(outW, outH)
                        }
                    }
                }
            }.getOrNull()
            if (decoded != null) return@runCatching decoded
        }
        val transform = PiExifOrientation.transformFor(PiExifOrientation.read(bytes))
        val swapsAxes = PiExifOrientation.swapsAxes(transform)
        val raw = if (targetWidth <= 0 || targetHeight <= 0) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } else {
            val reqW = if (swapsAxes) targetHeight else targetWidth
            val reqH = if (swapsAxes) targetWidth else targetHeight
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var width = bounds.outWidth
            var height = bounds.outHeight
            var sample = 1
            while (width / 2 >= reqW && height / 2 >= reqH) {
                width /= 2
                height /= 2
                sample *= 2
            }
            val budget = reqW.toLong() * reqH.toLong() * DECODE_AREA_BUDGET_FACTOR
            while (width >= 2 && height >= 2 && width.toLong() * height > budget) {
                width /= 2
                height /= 2
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } ?: return@runCatching null

        if (transform == PiExifOrientation.Transform.NONE) return@runCatching raw
        val matrix = Matrix().apply {
            setValues(PiExifOrientation.matrixFor(transform, raw.width, raw.height))
        }
        val oriented = runCatching {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false)
        }.getOrNull()
        if (oriented != null && oriented !== raw) {
            raw.recycle()
            oriented
        } else {
            raw
        }
    }.getOrNull()

private const val DECODE_AREA_BUDGET_FACTOR = 4L

/** 最多展示 3×3 = 9 张缩略图，超出部分由末格 `+N` 表示且点击可滑动浏览全组。 */
private const val MAX_GRID_IMAGES = 9

private val SINGLE_IMAGE_MIN_WIDTH = 96.dp
private val COMPACT_SINGLE_MAX_HEIGHT = 148.dp
private val COMPACT_MULTI_STRIP_HEIGHT = 96.dp
private val COMPACT_STRIP_SHAPE = RoundedCornerShape(10.dp)
