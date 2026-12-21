package app.pi.ui.screens

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import app.pi.engine.EngineFailure
import app.pi.runtime.DualSystemSwitchState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.R
import app.pi.i18n.tr
import android.os.Build
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.RuntimeProvisioner.InstallMode
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxCapability
import app.pi.ui.Boot
import app.pi.ui.components.PiCard
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import app.pi.ui.theme.piStagger
import kotlin.math.roundToInt

/**
 * 首次安装、增量更新、无损修复与运行时重建引导页：
 *  - 与对话空白态一脉相承的双层边框品牌徽章 + 克制呼吸光晕；
 *  - 根据 [InstallMode] 展示准确语境文案（首次配置 / 增量更新 / 无损修复 / 重建环境）；
 *  - 连续丝滑进度条（含细粒度条数进度 + 柔和流光）与 4 阶段里程碑清单，覆盖从校验到引擎就绪全链路；
 *  - 失败态：结构化诊断卡 + 一键复制详情（含触觉反馈）+ 主操作重试与高危重建区分。
 */
@Composable
fun BootScreen(
    boot: Boot,
    onRetry: () -> Unit,
    onRebuild: () -> Unit,
    modifier: Modifier = Modifier,
    onChooseSystem: (GuestSystem) -> Unit = {},
    onFallbackSystem: (GuestSystem) -> Unit = {},
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val isDark = MaterialTheme.colorScheme.background.let { (it.red + it.green + it.blue) / 3f < 0.5f }
    // The boot screen is the app's first two seconds, and it used to arrive all at
    // once: emblem, heading, copy and card in the same frame. The emblem leads, the
    // content for the current state follows, and a *state* change (Idle → Working →
    // Failed) brings the next content in the same way. Phase changes inside Working
    // deliberately do not: the progress card has its own motion and re-entering on
    // every phase would read as flicker.
    val played = remember { mutableSetOf<Any>() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 440.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.piStagger(index = 0, key = "boot-emblem", played = played)) {
                BootEmblem(
                    working = boot is Boot.Working,
                    failed = boot is Boot.Failed,
                    isDark = isDark,
                )
            }
            Spacer(Modifier.height(22.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .piStagger(index = 1, key = bootStateKey(boot), played = played),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
            when (boot) {
                Boot.ChooseSystem -> {
                    val ctx = LocalContext.current
                    val termuxCap = remember(ctx) {
                        TermuxCapability.check(
                            ctx.applicationInfo.targetSdkVersion,
                            Build.SUPPORTED_ABIS,
                        )
                    }
                    BootHeading(tr("选择 Pi 运行系统", "Choose your Pi system"))
                    Spacer(Modifier.height(8.dp))
                    BootSubtitle(
                        tr(
                            "两套系统数据与工具链完全独立，之后随时可在「设置 → 引擎与运行环境」中切换或共存。",
                            "Both systems are completely isolated and can be switched or installed side-by-side anytime in Settings → Engine & Runtime.",
                        ),
                    )
                    Spacer(Modifier.height(20.dp))
                    FirstInstallSystemCard(
                        title = "Ubuntu 24.04",
                        badge = tr("推荐 · 离线内置", "Recommended · Offline"),
                        badgeTone = palette.accent,
                        description = tr(
                            "安装包内置完整 Ubuntu 24.04 与 Node.js / git / rg / fd，默认 tawcroot 引擎，另可选 proot / proroot / Root chroot，无需联网即可完成部署。",
                            "Built-in offline Ubuntu 24.04 with Node.js, git, rg, fd and Pi SDK. Uses tawcroot by default (plus proot / proroot / Root chroot).",
                        ),
                        actionLabel = tr("安装并进入 Ubuntu 24.04", "Install Ubuntu 24.04"),
                        enabled = true,
                        highlighted = true,
                        onClick = {
                            PiTactile.tick(view)
                            onChooseSystem(GuestSystem.Ubuntu)
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    FirstInstallSystemCard(
                        title = tr("Termux 原生第二系统", "Built-in Termux Native"),
                        badge = if (termuxCap.supported) {
                            tr("零容器 · 多镜像在线", "Zero Container · Online")
                        } else {
                            tr("需 sideload28 构建", "Requires sideload28")
                        },
                        badgeTone = if (termuxCap.supported) palette.success else palette.warning,
                        description = if (termuxCap.supported) {
                            tr(
                                "直接运行在 Android Bionic 原生环境，零容器转译开销；自动从多镜像源下载官方 Termux 引导包与 Node.js / git / rg / fd，并离线部署 Pi 引擎与全部原生扩展。",
                                "Runs natively on Android Bionic with zero container overhead. Auto-downloads official Termux bootstrap & Node.js/git/rg/fd via multi-mirror, with offline Pi SDK & all Android native extensions.",
                            )
                        } else {
                            termuxCap.reason ?: tr(
                                "当前安装包受 Android W^X 限制，请安装 sideload28（targetSdk 28）版本以启用内置 Termux。",
                                "Blocked by Android W^X on this APK; install the sideload28 (targetSdk 28) build to enable built-in Termux.",
                            )
                        },
                        actionLabel = tr("联网部署并进入 Termux", "Install & Launch Termux"),
                        enabled = termuxCap.supported,
                        highlighted = false,
                        onClick = {
                            PiTactile.tick(view)
                            onChooseSystem(GuestSystem.Termux)
                        },
                    )
                }

                Boot.Idle -> {
                    BootHeading(tr("准备本地 Pi 运行环境", "Ready to set up Pi"))
                    Spacer(Modifier.height(8.dp))
                    BootSubtitle(
                        tr(
                            "将在设备离线部署本地 Linux 容器与官方 Pi 引擎，无需 Root 权限。",
                            "Unpacks the local Linux container and official Pi engine offline on your device. No root required.",
                        ),
                    )
                    Spacer(Modifier.height(24.dp))
                    BootButton(
                        label = tr("开始准备", "Get started"),
                        onClick = {
                            PiTactile.tick(view)
                            onRetry()
                        },
                        icon = PiIcons.ArrowForward,
                    )
                }

                is Boot.Working -> {
                    val step = boot.step
                    val isTermux = step.phaseKey?.startsWith("termux.") == true
                    val (heading, subtitle) = modeCopy(step.mode, isTermux)
                    BootHeading(heading)
                    Spacer(Modifier.height(6.dp))
                    BootSubtitle(subtitle)
                    Spacer(Modifier.height(22.dp))
                    ProvisionProgressCard(step = step)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = if (isTermux) {
                            tr(
                                "Termux 原生 Bionic · 自动多镜像源 · 请保持前台直至就绪",
                                "Termux Native Bionic · Auto multi-mirror · Keep app in foreground",
                            )
                        } else {
                            tr(
                                "Ubuntu 24.04 本地离线 · 无需 Root · 请保持前台直至就绪",
                                "Ubuntu 24.04 local & offline · No root · Keep app in foreground",
                            )
                        },
                        style = PiTheme.text.meta,
                        color = palette.muted,
                        textAlign = TextAlign.Center,
                    )
                }

                is Boot.Failed -> {
                    val failure = boot.failure
                    val fallback = boot.fallback
                    BootFailureHeaderBadge(
                        system = failure.system,
                        stageLabel = failure.stageLabel,
                    )
                    Spacer(Modifier.height(10.dp))
                    BootHeading(failure.title)
                    Spacer(Modifier.height(16.dp))
                    BootFailureCard(failure = failure)
                    Spacer(Modifier.height(18.dp))

                    val secondary = failure.secondaryAction
                    if (secondary != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BootButton(
                                label = failure.primaryActionLabel,
                                onClick = {
                                    PiTactile.tick(view)
                                    onRetry()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            BootButton(
                                label = secondary.label,
                                onClick = {
                                    if (secondary.destructive) PiTactile.reject(view) else PiTactile.tick(view)
                                    when (secondary.mode) {
                                        EngineFailure.RecoveryAction.ResetSystem -> onRebuild()
                                        EngineFailure.RecoveryAction.Retry,
                                        EngineFailure.RecoveryAction.Repair,
                                        -> onRetry()
                                    }
                                },
                                destructive = secondary.destructive,
                                icon = null,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        BootButton(
                            label = failure.primaryActionLabel,
                            onClick = {
                                PiTactile.tick(view)
                                onRetry()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (fallback != null) {
                        Spacer(Modifier.height(10.dp))
                        BootFallbackButton(
                            fallback = fallback,
                            onClick = {
                                PiTactile.tick(view)
                                onFallbackSystem(fallback.system)
                            },
                        )
                    }

                    if (!failure.footnote.isNullOrBlank()) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = failure.footnote,
                            modifier = Modifier.fillMaxWidth(),
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                Boot.Ready -> Unit
            }
            }
        }
    }
}

/**
 * The entrance key for the boot screen's content: the boot **state**, not the
 * phase. Re-entering on every provisioning phase would fight the progress card's
 * own animation.
 */
private fun bootStateKey(boot: Boot): String = when (boot) {
    Boot.ChooseSystem -> "choose"
    Boot.Idle -> "idle"
    is Boot.Working -> "working"
    is Boot.Failed -> "failed"
    Boot.Ready -> "ready"
}

@Composable
private fun BootEmblem(
    working: Boolean,
    failed: Boolean,
    isDark: Boolean,
) {
    val palette = PiTheme.palette
    val outerShape = RoundedCornerShape(22.dp)
    val innerShape = RoundedCornerShape(19.dp)

    if (failed) {
        PiIconTile(
            icon = PiIcons.Error,
            size = 68.dp,
            iconSize = 30.dp,
            tone = palette.error,
            shape = outerShape,
        )
        return
    }

    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val pulseTransition = if (working && animEnabled) {
        rememberInfiniteTransition(label = "boot-emblem-pulse")
    } else {
        null
    }
    val haloScaleState = pulseTransition?.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "halo-scale",
    )
    val haloAlphaState = pulseTransition?.animateFloat(
        initialValue = 0.16f,
        targetValue = 0.04f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "halo-alpha",
    )

    Box(
        modifier = Modifier.size(88.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (working) {
            val haloAccent = palette.accent
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .graphicsLayer {
                        val s = haloScaleState?.value ?: 1.05f
                        scaleX = s
                        scaleY = s
                    }
                    .drawBehind {
                        val alpha = haloAlphaState?.value ?: 0.10f
                        val radius = CornerRadius(24.dp.toPx(), 24.dp.toPx())
                        drawRoundRect(
                            color = haloAccent.copy(alpha = alpha),
                            cornerRadius = radius,
                        )
                        drawRoundRect(
                            color = haloAccent.copy(alpha = (alpha * 2.2f).coerceIn(0f, 1f)),
                            cornerRadius = radius,
                            style = Stroke(width = 1.5.dp.toPx()),
                        )
                    },
            )
        }
        Box(
            modifier = Modifier
                .piSurface(
                    depth = PiDepth.Raised,
                    shape = outerShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                    borderWidth = PiSpacing.hairlineThin,
                ),
            propagateMinConstraints = true,
        ) {
            Image(
                painter = painterResource(id = R.drawable.pi_welcome_emblem),
                contentDescription = tr("Pi 徽章", "Pi emblem"),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .padding(3.dp)
                    .size(66.dp)
                    .clip(innerShape),
            )
        }
    }
}

@Composable
private fun ProvisionProgressCard(step: RuntimeProvisioner.Step) {
    val palette = PiTheme.palette
    val targetProgress = step.fraction.coerceIn(0.02f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "boot-progress",
    )
    val percent = (animatedProgress * 100f).roundToInt().coerceIn(0, 100)
    val activeStage = stageIndexFor(step)

    val isTermux = step.phaseKey?.startsWith("termux.") == true
    val stages = if (isTermux) {
        listOf(
            tr("检查运行条件与重定位约束", "Check capability & relocation"),
            tr("多镜像下载 Termux 与工具链", "Download Termux & toolchain"),
            tr("离线部署 Pi SDK 与宿主", "Deploy Pi SDK & host offline"),
            tr("验证原生环境并启动引擎", "Verify native env & launch"),
        )
    } else {
        listOf(
            tr("校验运行包与存储空间", "Verify packages & storage"),
            tr("解压 Ubuntu 24.04 与工具链", "Unpack Ubuntu 24.04 & toolchain"),
            tr("部署官方 Pi SDK 引擎", "Deploy official Pi SDK"),
            tr("环境自检并启动引擎", "Self-check & launch engine"),
        )
    }

    PiCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
        borderWidth = PiSpacing.hairlineThin,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. 当前活跃步骤 + 百分比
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
                        text = step.label,
                        style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!step.detail.isNullOrBlank()) {
                        Text(
                            text = step.detail,
                            style = PiTheme.text.monoSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = "$percent%",
                    style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.accent,
                )
            }

            // 2. 丝滑连续进度条（带柔和流光）
            ContinuousProgressBar(
                progress = animatedProgress,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                fillColor = palette.accent,
            )

            PiHairline()

            // 3. 四阶段清晰里程碑清单
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                stages.forEachIndexed { idx, title ->
                    MilestoneRow(
                        title = title,
                        completed = idx < activeStage,
                        active = idx == activeStage,
                    )
                }
            }
        }
    }
}

@Composable
private fun ContinuousProgressBar(
    progress: Float,
    trackColor: Color,
    fillColor: Color,
) {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val sheenState = if (animEnabled) {
        rememberInfiniteTransition(label = "boot-bar-sheen").animateFloat(
            initialValue = -0.35f,
            targetValue = 1.35f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sheen-offset",
        )
    } else {
        null
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(PiShapes.badge),
    ) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(
            color = trackColor,
            size = size,
            cornerRadius = radius,
        )
        val fillWidth = (size.width * progress.coerceIn(0f, 1f)).coerceAtLeast(size.height)
        drawRoundRect(
            color = fillColor,
            size = Size(fillWidth, size.height),
            cornerRadius = radius,
        )
        val sheenOffset = sheenState?.value
        if (sheenOffset != null && fillWidth > size.height * 2f) {
            val shimmerCenter = fillWidth * sheenOffset
            val shimmerHalf = (fillWidth * 0.24f).coerceAtLeast(24f)
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = 0.28f),
                        Color.Transparent,
                    ),
                    startX = shimmerCenter - shimmerHalf,
                    endX = shimmerCenter + shimmerHalf,
                ),
                size = Size(fillWidth, size.height),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun MilestoneRow(
    title: String,
    completed: Boolean,
    active: Boolean,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier.size(18.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                completed -> {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(palette.success.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PiIcons.Check,
                            contentDescription = null,
                            tint = palette.success,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
                active -> {
                    PiSpinner(
                        size = 14.dp,
                        strokeWidth = 1.7.dp,
                        color = palette.accent,
                    )
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .border(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape,
                            ),
                    )
                }
            }
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = PiTheme.text.meta.copy(
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = when {
                active -> MaterialTheme.colorScheme.onSurface
                completed -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> palette.muted.copy(alpha = 0.72f)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (active) {
            Text(
                text = tr("进行中", "Active"),
                style = PiTheme.text.monoSmall,
                color = palette.accent,
            )
        }
    }
}

@Composable
private fun FirstInstallSystemCard(
    title: String,
    badge: String,
    badgeTone: Color,
    description: String,
    actionLabel: String,
    enabled: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val shape = PiShapes.card
    val borderColor = if (highlighted) {
        palette.accent.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    PiCard(
        modifier = Modifier.fillMaxWidth(),
        depth = if (highlighted) PiDepth.Raised else PiDepth.Card,
        shape = shape,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = borderColor,
        borderWidth = if (highlighted) 1.dp else PiSpacing.hairlineThin,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(PiShapes.cardGroupInner)
                        .background(badgeTone.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = badge,
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = badgeTone,
                    )
                }
            }
            Text(
                text = description,
                style = PiTheme.text.meta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (enabled) {
                BootButton(
                    label = actionLabel,
                    onClick = onClick,
                    icon = PiIcons.ArrowForward,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun stageIndexFor(step: RuntimeProvisioner.Step): Int = when (step.phaseKey) {
    "audit", "migrate", "prepare", "rebuild", "termux.preflight" -> 0
    "ubuntu", "node", "rg", "fd", "git", "runtime", "termux.prebuilt", "termux.bootstrap", "termux.toolchain" -> 1
    "engine", "configure", "finalize", "termux.engine", "termux.sdkhost" -> 2
    "selfcheck", "launch", "termux.verify" -> 3
    else -> when {
        step.fraction < 0.20f -> 0
        step.fraction < 0.62f -> 1
        step.fraction < 0.86f -> 2
        else -> 3
    }
}

private fun modeCopy(mode: InstallMode, isTermux: Boolean = false): Pair<String, String> = when (mode) {
    InstallMode.FirstInstall -> if (isTermux) {
        tr("正在部署 Termux 原生第二系统", "Setting up Termux Native") to tr(
            "正在自动从多镜像源下载官方引导包与 Node.js 工具链，并离线部署 Pi 引擎与原生扩展。",
            "Downloading official Termux bootstrap & Node.js toolchain via multi-mirror and deploying Pi SDK offline.",
        )
    } else {
        tr("正在配置 Ubuntu 24.04 运行环境", "Setting up Ubuntu 24.04") to tr(
            "首次启动会在本机离线解压 Ubuntu 24.04 与官方 Pi 引擎，完成后日常启动只需数秒。",
            "First launch unpacks local Ubuntu 24.04 and the official Pi engine offline. Future launches take seconds.",
        )
    }
    InstallMode.Update -> tr("正在更新 Pi 运行环境", "Updating Pi runtime") to tr(
        "仅增量覆盖变更组件，你的工作区、会话记录与自定义环境均完整保留。",
        "Incrementally updating changed components while preserving all workspaces, sessions, and packages.",
    )
    InstallMode.Repair -> tr("正在无损修复运行环境", "Repairing runtime") to tr(
        "重新校验并补齐系统与引擎文件，不会删除你的用户数据或已装工具。",
        "Restoring runtime files safely without deleting your workspaces, sessions, or user packages.",
    )
    InstallMode.Rebuild -> tr("正在重建运行环境", "Rebuilding runtime") to tr(
        "清空易失运行时并重新部署；工作区、会话、设置与登录凭证均不受影响。",
        "Rebuilding ephemeral runtime cleanly. Workspaces, sessions, settings, and credentials remain intact.",
    )
}

@Composable
private fun BootHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun BootSubtitle(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        style = PiTheme.text.prose,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun BootFailureHeaderBadge(
    system: GuestSystem,
    stageLabel: String?,
) {
    val palette = PiTheme.palette
    val systemLabel = when (system) {
        GuestSystem.Ubuntu -> tr("Ubuntu 24.04", "Ubuntu 24.04")
        GuestSystem.Termux -> tr("Termux 原生", "Termux Native")
    }
    val text = if (!stageLabel.isNullOrBlank()) "$systemLabel · $stageLabel" else systemLabel
    Box(
        modifier = Modifier.piSurface(
            depth = PiDepth.Flat,
            shape = PiShapes.badge,
            containerColor = palette.error.copy(alpha = 0.08f),
            borderColor = palette.error.copy(alpha = 0.24f),
            borderWidth = PiSpacing.hairlineThin,
        ),
        propagateMinConstraints = true,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = palette.error,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BootFailureCard(failure: EngineFailure) {
    val palette = PiTheme.palette
    val context = LocalContext.current
    var copied by remember(failure) { mutableStateOf(false) }
    var detailsExpanded by remember(failure) { mutableStateOf(false) }
    val hasDetail = !failure.detail.isNullOrBlank()

    PiCard(
        modifier = Modifier.fillMaxWidth(),
        shape = PiShapes.card,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
        borderWidth = PiSpacing.hairlineThin,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = failure.explanation,
                style = PiTheme.text.prose,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (hasDetail) {
                PiHairline()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(PiShapes.tag)
                            .piClickable(
                                role = Role.Button,
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                            ) { detailsExpanded = !detailsExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PiIcon(
                            icon = if (detailsExpanded) PiIcons.ExpandLess else PiIcons.ExpandMore,
                            size = PiIconSize.Control,
                            tint = palette.muted,
                            contentDescription = null,
                        )
                        Text(
                            text = if (detailsExpanded) {
                                tr("收起技术日志", "Hide technical log")
                            } else {
                                tr("查看技术日志", "View technical log")
                            },
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .piInteractiveBackground(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = PiShapes.tag,
                                role = Role.Button,
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                            ) {
                                val dump = buildString {
                                    append("[")
                                    append(failure.system.name)
                                    append(" / ")
                                    append(failure.kind.name)
                                    append("] ")
                                    append(failure.title)
                                    append("\n")
                                    append(failure.explanation)
                                    if (!failure.detail.isNullOrBlank()) {
                                        append("\n\n")
                                        append(failure.detail)
                                    }
                                }
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("Pi Boot Diagnostics", dump))
                                copied = true
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PiIcon(
                            icon = if (copied) PiIcons.Check else PiIcons.Copy,
                            size = PiIconSize.Inline,
                            tint = if (copied) palette.success else MaterialTheme.colorScheme.onSurfaceVariant,
                            contentDescription = null,
                        )
                        Text(
                            text = if (copied) tr("已复制", "Copied") else tr("复制日志", "Copy log"),
                            style = PiTheme.text.meta,
                            color = if (copied) palette.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                AnimatedVisibility(visible = detailsExpanded) {
                    Text(
                        text = failure.detail.orEmpty(),
                        style = PiTheme.text.monoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(PiShapes.chip)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BootFallbackButton(
    fallback: DualSystemSwitchState.FallbackOption,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val shape = PiShapes.control
    val label = when (fallback.system) {
        GuestSystem.Ubuntu -> when {
            fallback.isReturnFromSwitch -> tr("切回 Ubuntu 24.04（立即可用）", "Switch back to Ubuntu 24.04")
            fallback.isAlreadyReady -> tr("切换到 Ubuntu 24.04", "Switch to Ubuntu 24.04")
            else -> tr("改用 Ubuntu 24.04（离线内置）", "Use Ubuntu 24.04 (Offline)")
        }
        GuestSystem.Termux -> when {
            fallback.isReturnFromSwitch -> tr("切回 Termux 原生", "Switch back to Termux Native")
            fallback.isAlreadyReady -> tr("切换到 Termux 原生", "Switch to Termux Native")
            else -> tr("改用 Termux 原生", "Use Termux Native")
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = palette.accent.copy(alpha = 0.42f),
                borderWidth = PiSpacing.hairlineThin,
                role = Role.Button,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Click,
                onClick = onClick,
            
            ),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PiIcon(
                icon = if (fallback.isReturnFromSwitch) {
                    PiIcons.ArrowBack
                } else {
                    PiIcons.ArrowForward
                },
                size = PiIconSize.Control,
                tint = palette.accent,
                contentDescription = null,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                color = palette.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BootButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    icon: ImageVector? = PiIcons.Refresh,
) {
    val palette = PiTheme.palette
    val shape = PiShapes.control
    val bg = if (destructive) palette.error.copy(alpha = 0.12f) else palette.accent
    val fg = if (destructive) palette.error else palette.contrastOn(palette.accent)
    Box(
        modifier = modifier
            .height(44.dp)
            .piInteractiveSurface(
                depth = if (destructive) PiDepth.Flat else PiDepth.Raised,
                shape = shape,
                containerColor = bg,
                borderColor = if (destructive) palette.error.copy(alpha = 0.38f) else null,
                borderWidth = if (destructive) PiSpacing.hairlineThin else 0.dp,
                role = Role.Button,
                pressedScale = PiMotion.pressScale,
                haptic = if (destructive) PiHaptic.Reject else PiHaptic.Confirm,
                onClick = onClick,
            
            ),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null && !destructive) {
                PiIcon(
                    icon = icon,
                    size = PiIconSize.Control,
                    tint = fg,
                    contentDescription = null,
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
