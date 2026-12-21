package app.pi.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.ui.components.LocalPiSheetDismiss
import app.pi.ui.components.PiCard
import app.pi.ui.components.PiCardGroupMetrics
import app.pi.ui.components.PiCardGroupPosition
import app.pi.ui.components.PiCardGroupRow
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSectionHeader
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiSheetChromeMetrics
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.StateTone
import app.pi.ui.theme.stateToneColor

internal object WsShape {
    val small = 10.dp
    val medium = 14.dp
}

// ------------------------------------------------------------------ Section Header ----

@Composable
internal fun WsSectionHeader(
    label: String,
    count: String? = null,
    aside: (@Composable () -> Unit)? = null,
) {
    PiSectionHeader(
        label = label,
        modifier = Modifier.padding(
            start = PiSettingsMetrics.pageHorizontal + 2.dp,
            end = PiSettingsMetrics.pageHorizontal + 2.dp,
            top = PiSettingsMetrics.groupGap,
            bottom = PiSettingsMetrics.groupHeaderGap,
        ),
        count = count,
        aside = aside,
    )
}

// ------------------------------------------------------------------ Badge & Chip ----

@Composable
internal fun WsBadge(
    text: String,
    tone: StateTone,
    modifier: Modifier = Modifier,
    mono: String? = null,
    glyph: String? = null,
    dot: Boolean = true,
) {
    val palette = PiTheme.palette
    val color = stateToneColor(tone, palette)
    val badgeShape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .clip(badgeShape)
            .background(color.copy(alpha = 0.11f))
            .padding(start = 6.dp, end = 7.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.badgeGap),
    ) {
        if (dot) {
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color),
            )
        }
        if (glyph != null) {
            Text(glyph, style = PiTheme.text.monoSmall, color = color, maxLines = 1)
        }
        if (text.isNotEmpty()) {
            Text(
                text,
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = color,
                maxLines = 1,
            )
        }
        if (mono != null) {
            Text(mono, style = PiTheme.text.monoSmall, color = color, maxLines = 1)
        }
    }
}

@Composable
internal fun WsChip(
    text: String,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    solid: Boolean = false,
    glyph: String? = null,
    glyphIcon: ImageVector? = null,
) {
    val isDark = PiTheme.isDark
    val palette = PiTheme.palette
    val chipShape = RoundedCornerShape(999.dp)
    val contentColor = if (solid) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
    val bgColor = if (solid) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceContainerLow
    val borderColor = if (solid) {
        Color.Transparent
    } else {
        palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f)
    }
    Row(
        modifier = modifier
            .height(if (solid) 30.dp else 28.dp)
            .piSurface(
                depth = if (solid) PiDepth.Raised else PiDepth.Flat,
                shape = chipShape,
                containerColor = bgColor,
                borderColor = if (solid) null else borderColor,
                borderWidth = if (solid) 0.dp else PiSpacing.hairlineThin,
            )
            .then(
                if (onClick != null) {
                    Modifier.piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = if (solid) 12.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (glyphIcon != null) {
            PiIcon(
                glyphIcon,
                size = PiIconSize.Inline,
                tint = if (solid) contentColor else palette.muted,
                contentDescription = null,
            )
        }
        if (glyph != null) {
            Text(
                glyph,
                style = PiTheme.text.monoSmall,
                color = if (solid) contentColor else palette.muted,
                maxLines = 1,
            )
        }
        Text(
            text,
            style = PiTheme.text.meta.copy(
                fontWeight = if (solid) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = contentColor,
            maxLines = 1,
        )
    }
}

// ------------------------------------------------------------------ Notice & Error ----

@Composable
internal fun WsNotice(
    text: String,
    modifier: Modifier = Modifier,
    tone: StateTone = StateTone.Muted,
    glyph: String = "·",
) {
    val color = stateToneColor(tone, PiTheme.palette)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = PiSettingsMetrics.pageHorizontal + 2.dp,
                vertical = PiSettingsMetrics.notePaddingVertical,
            ),
        horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.rowGap),
    ) {
        Text(glyph, style = PiTheme.text.monoSmall, color = color, maxLines = 1)
        Text(
            text,
            modifier = Modifier.weight(1f),
            style = PiTheme.text.meta,
            color = color,
        )
    }
}

@Composable
internal fun WsErrBlock(
    title: String,
    message: String?,
    modifier: Modifier = Modifier,
    detail: String? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = PiSettingsMetrics.pageHorizontal,
                vertical = PiSettingsMetrics.notePaddingVertical,
            )
            .piSurface(
                depth = PiDepth.Flat,
                shape = RoundedCornerShape(WsShape.medium),
                containerColor = palette.toolErrorBg,
                borderColor = palette.error.copy(alpha = 0.45f),
                borderWidth = PiSettingsMetrics.hairline,
            )
            .height(IntrinsicSize.Min),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(palette.error),
        )
        Column(
            Modifier
                .weight(1f)
                .padding(
                    horizontal = PiSettingsMetrics.cardPadding,
                    vertical = PiSettingsMetrics.rowPaddingVertical,
                ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.titleGap),
            ) {
                androidx.compose.foundation.Canvas(modifier = Modifier.size(11.dp)) {
                    val stroke = 1.5.dp.toPx()
                    val pad = size.width * 0.2f
                    drawLine(
                        color = palette.error,
                        start = Offset(pad, pad),
                        end = Offset(size.width - pad, size.height - pad),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = palette.error,
                        start = Offset(size.width - pad, pad),
                        end = Offset(pad, size.height - pad),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
                Text(
                    title,
                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                    color = palette.error,
                )
            }
            if (message != null) {
                Text(
                    message,
                    modifier = Modifier.padding(top = PiSettingsMetrics.supportingGap),
                    style = PiTheme.text.prose,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (detail != null) {
                Text(
                    if (open) tr("收起", "Hide") else tr("详情", "Details"),
                    modifier = Modifier
                        .padding(top = PiSettingsMetrics.notePaddingVertical)
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Click,
                        ) { open = !open },
                    style = PiTheme.text.meta,
                    color = palette.error,
                )
                if (open) {
                    Text(
                        detail,
                        modifier = Modifier.padding(top = PiSettingsMetrics.supportingGap),
                        style = PiTheme.text.monoSmall,
                        color = palette.bodyOnTool,
                    )
                }
            }
            if (actions != null) {
                Row(
                    modifier = Modifier.padding(top = PiSettingsMetrics.notePaddingVertical),
                    horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.pageHorizontal),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}

@Composable
internal fun WsErrAction(label: String, tone: Color? = null, onClick: () -> Unit) {
    Text(
        label,
        modifier = Modifier
            .clip(RoundedCornerShape(WsShape.small))
            .piClickable(
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp, vertical = 3.dp),
        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
        color = tone ?: PiTheme.palette.accent,
    )
}

// ------------------------------------------------------------------ Row & Cards ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WsRow(
    title: String,
    modifier: Modifier = Modifier,
    lead: (@Composable () -> Unit)? = null,
    leadSize: Dp = PiSpacing.glyphBox,
    leadBackground: Color? = null,
    leadBorderColor: Color? = null,
    mono: Boolean = false,
    strong: Boolean = false,
    titleColor: Color? = null,
    badge: (@Composable () -> Unit)? = null,
    meta: String? = null,
    metaMono: Boolean = false,
    value: (@Composable () -> Unit)? = null,
    trail: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val clickModifier = when {
        onClick != null && onLongClick != null -> Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
        )
        onClick != null -> Modifier.piClickable(
            pressedScale = PiMotion.pressScaleSubtle,
            haptic = PiHaptic.Click,
            onClick = onClick,
        )
        onLongClick != null -> Modifier.combinedClickable(
            onClick = {},
            onLongClick = onLongClick,
        )
        else -> Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(clickModifier)
            .padding(
                start = PiSettingsMetrics.rowPaddingHorizontal,
                end = if (trail != null) 8.dp else PiSettingsMetrics.rowPaddingHorizontal,
                top = PiSettingsMetrics.rowPaddingVertical,
                bottom = PiSettingsMetrics.rowPaddingVertical,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.rowGap),
    ) {
        if (lead != null) {
            val leadShape = RoundedCornerShape(if (leadSize >= 36.dp) 11.dp else WsShape.small)
            val resolvedBg = leadBackground ?: MaterialTheme.colorScheme.surfaceContainerHigh
            Box(
                modifier = Modifier
                    .size(leadSize)
                    .clip(leadShape)
                    .background(resolvedBg)
                    .then(
                        if (leadBorderColor != null && resolvedBg != Color.Transparent) {
                            Modifier.border(0.5.dp, leadBorderColor, leadShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                lead()
            }
        }
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.titleGap),
            ) {
                Text(
                    title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = if (mono) {
                        PiType.rowTitle.copy(fontFamily = PiTheme.text.mono.fontFamily)
                    } else {
                        PiType.rowTitle
                    },
                    color = titleColor ?: MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                badge?.invoke()
            }
            if (meta != null) {
                val metaStyle = if (metaMono) {
                    PiTheme.text.monoSmall
                } else {
                    PiTheme.text.meta.copy(fontFeatureSettings = "tnum")
                }
                Text(
                    meta,
                    modifier = Modifier.padding(top = PiSettingsMetrics.supportingGap),
                    style = metaStyle,
                    color = PiTheme.palette.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        value?.invoke()
        trail?.invoke()
    }
}

internal val WsIconHairlineStart: Dp =
    PiSettingsMetrics.rowPaddingHorizontal + PiSpacing.glyphBox + PiSettingsMetrics.rowGap

@Composable
internal fun WsHairline(
    inset: Boolean = true,
    startInset: Dp = PiSettingsMetrics.rowPaddingHorizontal,
) {
    PiHairline(insetStart = if (inset) startInset else 0.dp)
}

@Composable
internal fun WsMoreButton(onClick: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(WsShape.small))
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PiIcon(
            icon = PiIcons.MoreHorizontal,
            size = PiIconSize.Control,
            tint = PiTheme.palette.muted.copy(alpha = 0.75f),
            contentDescription = tr("更多操作", "More actions"),
        )
    }
}

internal val WsBinaryFileGlyph: ImageVector = ImageVector.Builder(
    name = "WsBinaryFile",
    defaultWidth = 18.dp,
    defaultHeight = 18.dp,
    viewportWidth = 18f,
    viewportHeight = 18f,
).addPath(
    pathData = PathParser().parsePathString(
        "M4.6 3.4h5.2l3.6 3.6v7.6H4.6z" + "M9.6 3.6v3.6h3.6",
    ).toNodes(),
    fill = null,
    stroke = SolidColor(Color.Black),
    strokeLineWidth = 1.5f,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round,
).addPath(
    pathData = PathParser().parsePathString(
        "M6 10.2h4.8a0.6 0.6 0 0 1 0.6 0.6v1.8a0.6 0.6 0 0 1 -0.6 0.6H6a0.6 0.6 0 0 1 -0.6 -0.6v-1.8a0.6 0.6 0 0 1 0.6 -0.6z",
    ).toNodes(),
    fill = SolidColor(Color.Black),
).build()

internal val LocalInsideWsSheet = compositionLocalOf { false }

/** Unified Material 3 card container matching `PiSettingsCard`. */
@Composable
internal fun WsCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val bg = if (LocalInsideWsSheet.current) {
        PiSheetChromeMetrics.sheetCardBg
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    PiCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PiSettingsMetrics.pageHorizontal),
        shape = RoundedCornerShape(WsShape.medium),
        containerColor = bg,
    ) {
        content()
    }
}

// ------------------------------------------------------------------ Sheet ----

@Composable
internal fun WsSheet(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleMono: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    footer: String? = null,
    maxBodyHeight: Dp = PiSettingsMetrics.sheetBodyMax,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = PiTheme.palette
    PiSheet(
        onDismiss = onClose,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = PiSheetChromeMetrics.headHorizontal,
                        end = PiSheetChromeMetrics.headHorizontal,
                        top = 2.dp,
                        bottom = PiSheetChromeMetrics.headBottom,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(WsSheetHeadGap),
                ) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f),
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    trailing?.invoke()
                    val sheetDismiss = LocalPiSheetDismiss.current
                    Box(
                        modifier = Modifier
                            .size(WsSheetCloseSize)
                            .piInteractiveBackground(
                                color = PiSheetChromeMetrics.sheetControlBg,
                                shape = CircleShape,
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) { (sheetDismiss ?: onClose)() },
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(
                            icon = PiIcons.Close,
                            size = PiIconSize.Control,
                            tint = palette.muted,
                            contentDescription = tr("关闭", "Close"),
                        )
                    }
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        modifier = Modifier.padding(top = WsSheetSubtitleGap),
                        style = if (subtitleMono) PiTheme.text.monoSmall else PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            CompositionLocalProvider(LocalInsideWsSheet provides true) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxBodyHeight)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = WsSheetBodyBottom),
                        content = content,
                    )
                }
            }

            if (footer != null) {
                PiHairline()
                Text(
                    text = footer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = PiSheetChromeMetrics.footerHorizontal,
                            end = PiSheetChromeMetrics.footerHorizontal,
                            top = PiSheetChromeMetrics.footerTop,
                            bottom = PiSheetChromeMetrics.footerBottom,
                        ),
                    style = PiTheme.text.meta,
                    color = palette.muted,
                )
            }
        }
    }
}

private val WsSheetHeadGap = 8.dp
private val WsSheetCloseSize = 34.dp
private val WsSheetSubtitleGap = 4.dp
private val WsSheetBodyBottom = 10.dp
