package app.pi.ui.settings

import androidx.compose.foundation.BorderStroke

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.ui.components.EffectiveKind
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiDialogBody
import app.pi.ui.components.PiDialogTitle
import app.pi.ui.components.PiStatusBadge
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiRadius
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * The settings surfaces' v2 geometry and the components the settings screens
 * share (card, badge, switch, dialog).
 *
 * 分组标题（`PiSettingsSectionHeader`）已删：设置面现在只有**一张接一张的卡**，
 * 卡里也不分组 —— 与「设备能力」页同一套（没有节标题、没有「N 项」、没有文字尾巴）。
 *
 * ## Why the numbers live here instead of `PiSpacing` / `PiShapes`
 *
 * `06-v2-construction-reference.md` §2 是本次施工的唯一取值表，它以
 * `design-demos/direction-b-v2.html` 为准：屏水平 14、行 `padding:10px 12px`、
 * 分组容器圆角 10、徽标圆角 999、开关 38×22。这些值和 `PiSpacing`
 * （`screen = 16`、`PiShapes.card = 16`，来自已被宣布过时的旧 spec）不是同一套数。
 *
 * `ui/theme/PiTheme.kt` 由另一批（B7）负责折进新令牌，所以这一批不碰它，
 * 也不 import 同一批正在写、API 未定稿的 `PiStateChip` / `PiMeter`：设置页需要
 * 的徽标与开关在这里就地实现，取值全部照 §2 抄，等令牌批次落地后可以整体替换。
 */

/** `06 §2` 的取值，按「一处一个数字」收录；命名按语义，不按像素。 */
internal object PiSettingsMetrics {

    /** `06 §2`「屏水平 14px」：设置页所有横向留白。 */
    val pageHorizontal: Dp = 14.dp

    /**
     * 行内边距，**全设置面统一** `14 横向 / 10 纵向`（「设备能力」页那一套）。
     *
     * `06 §2` 原稿写的是 `padding:10px 12px`，本次按设备能力页的实际取值收到 14：
     * 卡外页边也是 14，横向对齐之后文字离屏边 28，且与卡内 hairline 的 14 缩进
     * （[dividerInset]）落在同一条竖线上。
     */
    val rowPaddingVertical: Dp = 10.dp
    val rowPaddingHorizontal: Dp = 14.dp

    /** `06 §2`「副行 12 灰、mt 3」：标题行到副行之间。 */
    val supportingGap: Dp = 3.dp

    /** `06 §2`「标题 15/500」的标题到徽标间距。 */
    val titleGap: Dp = 7.dp

    /** `06 §2`「卡片内 12px」/「设备桥卡 14px」：卡片内边距两档。 */
    val cardPadding: Dp = 12.dp
    val cardPaddingLoose: Dp = 14.dp

    /** 说明卡与页脚这类块之间的纵向呼吸（v2 的 6–10px 一档）。 */
    val notePaddingVertical: Dp = 6.dp

    /** `06 §2`「分组块 marginTop:18px」。 */
    val groupGap: Dp = 18.dp

    /** `06 §2`「分组头 padding:0 14px; margin-bottom:7px」。 */
    val groupHeaderGap: Dp = 7.dp

    /** `06 §2`「列表分隔线左侧 inset 14px」。 */
    val dividerInset: Dp = 14.dp

    /** 统一分组卡片圆角（绑定 [PiRadius.card]）。 */
    val cardRadius: Dp = PiRadius.card

    /** `06 §2`「行内 10px gap」。 */
    val rowGap: Dp = 10.dp

    /** `06 §2`「chevron 14」。 */
    val chevronSize: Dp = 14.dp

    /** `06 §2`「「当前生效值」左缘 2px accent 条（top/bottom 各缩进 8）」。 */
    val currentBarWidth: Dp = 2.dp
    val currentBarInset: Dp = 8.dp

    /**
     * `06 §2`「线宽：全篇只有 1px」，用于搜索命中的左缘竖线与卡片描边；
     * 与 `PiSpacing.hairline` / `PiSpacing.hairline` 同值，令牌批次合并后只留一个。
     */
    val hairline: Dp = 1.dp

    /** `06 §2`「徽标：色块 5×5 圆角 1、`padding:1px 7px 1px 6px`」。 */
    val badgeDot: Dp = 5.dp
    val badgeDotRadius: Dp = 1.dp
    val badgeGap: Dp = 5.dp
    val badgePaddingStart: Dp = 6.dp
    val badgePaddingEnd: Dp = 7.dp
    val badgePaddingVertical: Dp = 1.dp

    /** `06 §2`「chip：高 26 圆角 999 `padding:0 9px`」。 */
    val chipHeight: Dp = 26.dp
    val chipPaddingHorizontal: Dp = 9.dp

    /** `06 §2`「开关：`38×22` 圆角 999 `padding:2`，旋钮 16」。 */
    val switchWidth: Dp = 38.dp
    val switchHeight: Dp = 22.dp
    val switchPadding: Dp = 2.dp
    val switchKnob: Dp = 16.dp

    /** 搜索框（绑定 [PiRadius.field]）。 */
    val searchFieldHeight: Dp = 44.dp
    val searchFieldRadius: Dp = PiRadius.field
    val searchIconSize: Dp = 16.dp

    /** 卡片内的前置图标（v2 的图标只用 16/17/18/20 几档；卡头取 18）。 */
    val cardIconSize: Dp = 18.dp
    val searchIconGap: Dp = 9.dp

    /** 弹层顶部圆角（绑定 [PiRadius.sheetTop]）。 */
    val sheetTopRadius: Dp = PiRadius.sheetTop
    val sheetHandleWidth: Dp = 32.dp
    val sheetHandleHeight: Dp = 3.dp

    /** `06 §2`「sheet：头 `padding:12px 14px 8px`、正文最大 420、页脚 `10px 14px 14px`」。 */
    val sheetHeadTop: Dp = 12.dp
    val sheetHeadBottom: Dp = 8.dp
    val sheetBodyMax: Dp = 420.dp
    val sheetFooterTop: Dp = 10.dp
    val sheetFooterBottom: Dp = 14.dp

    /**
     * 清单编辑器内嵌的滚动区上限。§2 只给了 sheet 正文的 420；这个列表下面还有
     * 输入框与按钮，所以收紧一档，值来自 v2 HTML（`EditorSheetBody('list')` 的可视高度）。
     * 主题列表不在这里：它要占屏幕的一半以上，由主题 sheet 自己按屏高算。
     */
    val sheetListMax: Dp = 300.dp

    /** `06 §2`「页脚说明 16px 14px 0、13/1.6」。 */
    val footerTop: Dp = 16.dp
}

/** 统一卡片形状（绑定 [PiShapes.card]）。 */
internal val PiSettingsCardShape = PiShapes.card

/**
 * `PiSettingsCard` 内部一次显示多少行之后开始收敛（多出来的折进一条「显示全部 N 个」）。
 *
 * 一处一个数字：原来的 8 是「模型」那一屏私有的 `COLLAPSE_ABOVE`
 * （`ModelsScreen.kt`，由原 PiModelsScreen 合并而来），而「扩展包与项目信任」
 * 这一屏的主题段同样是**长列表**
 * （实机一张卡里 14 行），两份阈值各写一遍就会各漂各的 —— 同一个构件、同一个屏幕族，
 * 只能有一个数字。
 */
internal const val PiSettingsCollapseAbove = 8

/**
 * 设置面每一屏最外层容器要吃掉的**状态栏顶距**，一处一次。
 *
 * ## 为什么需要它（这不是审美，是布局事实）
 *
 * 应用是 edge-to-edge 的（`MainActivity.enableEdgeToEdge()`），所以状态栏**不再预留**位置，
 * 它变成 `Scaffold` 的 inner padding 交下来 —— material3 的 `ScaffoldLayout` 在没有 `topBar`
 * 时 `innerPadding.top = contentWindowInsets` 的顶距（`Scaffold.kt`，1.3.2），也就是状态栏
 * 高度。于是：
 *
 *  - M3 的 `TopAppBar` 自己带 `TopAppBarDefaults.windowInsets`，会把这一条吃掉（许可页、
 *    终端页就是这样，`TerminalScreen.kt` 的 KDoc 原话：「the status bar is consumed by the
 *    `TopAppBar` itself」）；
 *  - 本应用**手绘**的 [app.pi.ui.PiTopBar] 不吃 —— `ChatScreen.kt` 的手绘顶栏因此必须自己
 *    `.statusBarsPadding()`，那里的注释写的正是这件事。
 *
 * 设置面十屏全部是手绘顶栏，而它们此前只消费了 `contentPadding` 的**底边**，顶边无人认领：
 * 顶栏 48dp 从 y=0 开始画，**和状态栏画在同一条带子里**（实机截图：标题「扩展包与项目信任」
 * 被时钟 19:54 与状态栏图标压在中间）。这是布局 bug，不是风格选择 —— `06 §2`「设备：状态栏
 * 32、屏幕可布局区从它之下开始」说的就是 UI 从状态栏之下起算。
 *
 * ## 为什么放在这里而不是塞进 `PiTopBar`
 *
 * `PiTopBar` 的调用者里已经有按 `contentPadding` 自己补过这一条的屏
 * （`ProjectScreen.kt:541`、`SessionsScreen.kt:195` 的 `.padding(contentPadding)`），改
 * `PiTopBar` 会让它们**补两次**（正是 `TerminalScreen` KDoc 里那个「第二条空带子」）。所以
 * 这条补在「只吃底边」的那一族身上，一处一个 `Modifier`，不多不少。
 */
internal fun Modifier.settingsPageTopInset(contentPadding: PaddingValues): Modifier =
    padding(top = contentPadding.calculateTopPadding())

/**
 * `06 §2`「组内 inset hairline（`borderMuted` 55%），无描边无阴影」，厚度取 0.5dp：
 * 卡内的线比页面级分栏更细（与工作区那一版同一条规矩）。
 *
 * `outlineVariant` 就是 `borderMuted.copy(alpha = 0.55f)`（`PiPalette.colorScheme()`），
 * 所以这里直接用它，不再自造一个透明度。
 */
/**
 * 设置面唯一的一种卡：圆角 10、`surfaceContainerLow` 底、1px `outlineVariant` 描边，
 * 左右各留 14px 页边（v2 的 `Card` 是 `margin:0 14px`）。
 *
 * 描边原先默认关闭，只有"需要让相邻卡分开"的调用点才传。实际结果是：深色底上
 * `surfaceContainerLow` 与页面底只差一档，卡与卡又贴在一起时整屏读作一整块灰面。
 * 现在默认就是这条 1px 细线，需要无描边的调用点显式传 `BorderStroke(0.dp, Color.Transparent)`。
 *
 * **卡内不加任何 padding**：行自己带 `14 横向 / 10 纵向`，所以文本离屏边 28px，
 * 卡内第一行的上沿与最后一行下沿不需要卡再补一层。「设备能力」页的那张卡与
 * 设置分组页的卡是**同一个**构件，视觉不再分叉。
 */
@Composable
internal fun PiSettingsCard(
    modifier: Modifier = Modifier,
    border: BorderStroke? = null,
    content: @Composable () -> Unit,
) {
    // A `BorderStroke` carries a brush; every caller passes a solid colour, so the
    // rim colour is read back out of it rather than forcing a signature change.
    val explicitRim = (border?.brush as? androidx.compose.ui.graphics.SolidColor)?.value
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PiSettingsMetrics.pageHorizontal)
            .piSurface(
                depth = PiDepth.Card,
                shape = PiShapes.card,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                // `null` lets the level pick the default hairline strength; an explicit
                // stroke (an accent-highlighted card) is honoured with its own alpha.
                borderColor = explicitRim,
            ),
    ) {
        content()
    }
}

@Composable
internal fun PiSettingsBadge(
    label: String,
    tone: Color,
    modifier: Modifier = Modifier,
    glyph: String? = null,
) {
    PiStatusBadge(
        label = label,
        tone = tone,
        modifier = modifier,
        dot = true,
        glyph = glyph,
        pill = true,
    )
}

@Composable
internal fun PiSettingsEffectiveBadge(
    kind: EffectiveKind,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val (label, tone) = when (kind) {
        EffectiveKind.Immediate -> return
        EffectiveKind.Reload -> tr("需重载", "Reload") to palette.accent
        EffectiveKind.NewSession -> tr("新会话", "New session") to palette.muted
        EffectiveKind.RestartEngine -> tr("需重启引擎", "Restart engine") to palette.warning
        EffectiveKind.AutoRestartEngine -> tr("自动重启引擎", "Auto-restarts engine") to palette.accent
        EffectiveKind.RestartApp -> tr("需重启", "Restart app") to palette.warning
    }
    PiSettingsBadge(label = label, tone = tone, modifier = modifier)
}

/**
 * v2 的对话框（`06 §2`：最大宽 330、圆角 14、底色 `surf-high`、1px `borderMuted`
 * 描边、`padding:18px 16px 12px`、scrim `rgba(0,0,0,.32)`、无阴影）。
 *
 * 外壳本身在 `ui/components/PiDialog.kt` —— 那是扩展对话框与设置对话框共用的构件
 * （两边原先一个用 `AlertDialog` + `surf-low`、一个自绘 `Dialog` + `surf-high`）。
 * 这里只是设置页的薄封装：v2 的标题（15/600）、可选副行（12 muted）、正文
 * （14 正文色）与行尾按钮（`padding:7px 12px`）。
 *
 * 按钮是文案 + 回调而不是 composable 槽：v2 的对话框按钮是
 * `padding:7px 12px; border-radius:8` 的纯文字，M3 的 `TextButton` 是 40dp 高、
 * 带水波纹的另一套取值，槽会把它漏回来。
 *
 * @param sub v2 标题下那行 12 灰的副行（`phone45` 用它写生效徽标词）。
 * @param body 正文一段；`phone45` 的正文以「「设置名」」开头，调用方自己拼。
 * @param content 富正文（多段、可滚动、选项列表），与 [body] 二选一。
 * @param confirmationTone 主按钮的非 accent 色（v2 的删除确认用 `error`）。
 * @param confirmationEnabled 关闭态用 `muted`（`phone25` 画的就是被拒的删除）。
 */
@Composable
internal fun PiSettingsDialog(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    body: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
    confirmationLabel: String? = null,
    onConfirm: (() -> Unit)? = null,
    confirmationEnabled: Boolean = true,
    confirmationTone: Color? = null,
    dismissalLabel: String? = null,
    onDismissButton: (() -> Unit)? = null,
) {
    PiDialog(onDismissRequest = onDismissRequest, modifier = modifier) {
        PiDialogTitle(title)
        if (sub != null) {
            Spacer(Modifier.height(PiSettingsMetrics.supportingGap))
            Text(
                sub,
                style = PiTheme.text.meta,
                color = PiTheme.palette.muted,
            )
        }
        if (body != null) {
            PiDialogBody(body)
        }
        if (content != null) {
            Spacer(Modifier.height(PiSettingsMetrics.rowGap))
            content()
        }
        if (confirmationLabel != null || dismissalLabel != null) {
            PiDialogActions {
                if (dismissalLabel != null) {
                    PiDialogAction(
                        label = dismissalLabel,
                        onClick = onDismissButton ?: onDismissRequest,
                        primary = false,
                    )
                }
                if (confirmationLabel != null) {
                    PiDialogAction(
                        label = confirmationLabel,
                        onClick = onConfirm ?: onDismissRequest,
                        primary = true,
                        enabled = confirmationEnabled,
                        tone = confirmationTone,
                    )
                }
            }
        }
    }
}
