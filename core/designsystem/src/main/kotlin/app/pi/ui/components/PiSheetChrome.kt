package app.pi.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiRadius
import app.pi.ui.theme.PiShapes

/**
 * 底部弹层「看起来是同一个东西」的那一层：视觉常量、把手、视觉壳。
 *
 * 全 App 所有底部弹层现在统一走 [PiSheet]（基于原生全屏 `Dialog` + [PiSheetChromeFrame]），
 * 彻底移除 Material3 `ModalBottomSheet` 的 `Hidden` 态隐形窗口竞态，视觉常量、圆角、
 * 顶部细描边与把手全部由此文件唯一定义。
 */
object PiSheetChromeMetrics {

    /** 顶部圆角 24（与 [PiRadius.sheetTop] / [PiRadius.dialog] 统一）。 */
    val topRadius: Dp = PiRadius.sheetTop

    /** 面板形状：两个上角圆、两个下角贴屏底不圆。 */
    val shape: RoundedCornerShape = PiShapes.sheet

    /** 轻盈把手 `32×3.5` 胶囊条（克制低对比，不再像一根突兀黑条）。 */
    val handleWidth: Dp = 36.dp
    val handleHeight: Dp = 4.dp

    /** 把手圆角 999。 */
    val handleRadius: Dp = 999.dp

    /** 把手上方 8、下方 6。 */
    val handleTopPadding: Dp = 8.dp
    val handleBottomGap: Dp = 6.dp

    /** 头部 `12px 14px 8px`；14 与设置面的页边同值。 */
    val headTop: Dp = 12.dp
    val headBottom: Dp = 8.dp
    val headHorizontal: Dp = 14.dp

    /** 页脚 `10px 14px 14px`。 */
    val footerTop: Dp = 10.dp
    val footerBottom: Dp = 14.dp
    val footerHorizontal: Dp = 14.dp

    /**
     * 遮罩 `0x52`（82/255 ≈ 32%）黑。
     *
     * 为什么是整数而不是 `Color.Black.copy(alpha = 0.32f)`：浮点的 0.32 是 81.6/255，
     * 与稿子的 `rgba(0,0,0,.32)` 换算结果差一档；两套壳各写一遍就会各漂各的，用同一个
     * 字面量则改遮罩只需改一处。
     */
    val scrim: Color = Color(0x42000000)

    /** 面板底色 `surfaceContainerHigh`：深色浮起、浅色纯白。 */
    val containerColor: Color
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /**
     * 弹层内部卡片/输入框底色：与 [containerColor] 明确拉开一档，彻底消除深色/浅色下
     * 卡片或输入框融进弹层背景的问题。
     */
    val sheetCardBg: Color
        @Composable
        @ReadOnlyComposable
        get() = if (app.pi.ui.theme.PiTheme.isDark) {
            MaterialTheme.colorScheme.surfaceContainerLow
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }

    /** 弹层内部次按钮/控件底色：清晰可辨的 tonal 填充。 */
    val sheetControlBg: Color
        @Composable
        @ReadOnlyComposable
        get() = if (app.pi.ui.theme.PiTheme.isDark) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }

    /** 把手色：柔和低饱和度提示条，不抢标题焦点。 */
    val handleColor: Color
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.outlineVariant.copy(
            alpha = if (app.pi.ui.theme.PiTheme.isDark) 0.72f else 0.55f,
        )
}

/**
 * 弹层顶部的把手本体，**含把手下方那 6dp 间距**，全 App 同一个。
 *
 * 为什么把「下方 6dp」放在这个组件里而不是留给两个壳各自加：这条间距就是把手与标题之间
 * 的距离，它属于把手这块视觉，而不是属于哪一种容器。放在外面，两套壳就会一个有一个没有
 * —— 上一轮正是这样。
 *
 * @param modifier 调用方加在外层 `Box` 上的修饰符（宽度、对齐之类）。默认值让上一轮的
 *   无参调用照旧成立。
 */
@Composable
fun PiSheetHandle(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                top = PiSheetChromeMetrics.handleTopPadding,
                bottom = PiSheetChromeMetrics.handleBottomGap,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(
                    width = PiSheetChromeMetrics.handleWidth,
                    height = PiSheetChromeMetrics.handleHeight,
                )
                .background(
                    PiSheetChromeMetrics.handleColor,
                    RoundedCornerShape(PiSheetChromeMetrics.handleRadius),
                ),
        )
    }
}

/**
 * 弹层外壳的**视觉部分**：材质（[PiDepth.Overlay]：柔和环境阴影 + 纵向微光泽 + 顶部高光描边）
 * + 顶部圆角 + content 槽。
 *
 * 它只负责看起来像不像同一个弹层：不接管手势、不接管动画、不接管高度。要不要
 * `Dialog`、面板能长多高、下滑怎么关，全部由调用方决定 —— 这里的 `content` 就是一个普通的
 * 内容槽。
 *
 * ## 为什么材质在这里，而不是每个弹层自己画
 *
 * 弹层是全 App 唯一「整块浮在内容之上」的窗口级表面。它原来只有一块纯色底 + 一条 1px 上沿，
 * 与对话顶栏那两颗已经长出阴影与高光的胶囊不是同一种材质 —— 同一个 App 里两种浮起方式。
 * 现在它走 [piSurface]，与胶囊、菜单、对话框共用同一套深度参数。
 *
 * @param modifier 外壳自身的修饰符（宽度、位移、手势之类）。
 */
@Composable
internal fun PiSheetChromeFrame(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.piSurface(
            depth = PiDepth.Overlay,
            shape = PiSheetChromeMetrics.shape,
            containerColor = PiSheetChromeMetrics.containerColor,
        ),
        content = content,
    )
}
