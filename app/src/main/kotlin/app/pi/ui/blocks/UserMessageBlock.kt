package app.pi.ui.blocks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.pi.protocol.PiImage
import app.pi.protocol.UserMessage
import app.pi.ui.chat.MessageActionTarget
import app.pi.ui.chat.MessageRole
import app.pi.ui.components.PiDepth
import app.pi.ui.components.piSurface
import app.pi.ui.render.PiMarkdownText
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiSpacing

/**
 * `user-message`, to the **frozen v2 board** (`design/ui-refactor/design-demos/
 * direction-b-v2.html:1599-1605`, and again at `:2454-2460`):
 *
 * ```jsx
 * <div style={{background:'var(--user-bg)',borderRadius:12,padding:12,marginBottom:10}}>
 *   <div className="t14" style={{color:'var(--user-text)'}}>…正文…</div>
 *   <ImageGrid n={1} mb={8}/>
 *   <div className="rw" style={{justifyContent:'flex-end'}}>
 *     <span className="mono t12 c-muted">14:02</span>
 *   </div>
 * </div>
 * ```
 *
 * So the bubble is **full width** — the board's own caption for the row is 「用户消息：
 * 满宽气泡，右下角时间」 — in `--user-bg` (`#343541`) with `--user-text` (`#D4D4D4`)
 * prose, radius 12, padding 12, a 10 bottom margin, and the turn's timestamp once in
 * the bottom-right corner in the machine face at 12. It is deliberately **not** a
 * right-aligned chat bubble: the container is what distinguishes the user's turn from
 * the assistant's container-less prose (`06 §2`), and a bubble with a tail would say
 * the opposite.
 *
 * **Frozen board vs the older prose specs (for the owner of the design docs — not
 * changed here).** `docs/pi-android-ui-spec.md:447`/`:824` and
 * `design/ui-refactor/02-real-content.md:222` still describe 16dp radius, 14dp padding
 * and a 15/23 body, and `design/ui-refactor/05-compose-migration-plan.md:253` records an
 * explicit decision to keep the bubble at 16dp. The board is the newer, frozen artefact,
 * so this file follows 12 / 12 / `t14` (14/23). That is also why the radius no longer
 * comes from `PiShapes.card`: `card` is still the older spec's 16dp and is shared with
 * other blocks.
 *
 * The block's actions come from **one long press on the whole bubble**: a haptic tick and a bottom
 * sheet (复制全部 / 选择文字 / 引用 / 编辑并从此分叉 / 从这里继续 / 加标签 / 从上下文隐藏), see
 * [MessageActionTarget]. The text is deliberately not in a system selection container any more —
 * that made the same gesture mean two things depending on where the finger landed; free selection
 * is the sheet's 「选择文字」. The attachment grid that opens the full-screen viewer
 * ([onImageClick]) is unchanged.
 *
 * F15: pi sends the user's own text through
 * `Markdown` with `userMessageText` as `defaultTextStyle.color`
 * (`components/user-message.ts:40-56`), so a pasted fence or `**bold**` used to
 * reach the screen as source here and as prose in every assistant message.
 * [PiMarkdownText]'s `textColor` is that base foreground; the per-token colours
 * (headings, links, code) still come from the palette on top of it, exactly as
 * pi layers them. **Known limit:** pi passes `preserveOrderedListMarkers` and
 * `preserveBackslashEscapes` at that call site and this renderer exposes neither
 * (`ui/render/PiMarkdown.kt` has no such parameter), so a list pi would leave
 * numbered from its source may be renumbered by the library's own renderer — not
 * verifiable without the renderer artifact, recorded rather than promised.
 */
@Composable
fun UserMessageBlock(
    item: UserMessage,
    modifier: Modifier = Modifier,
    /** §4.8: 编辑并从此分叉 — `session.forkFrom(entryId)`; null hides the action. */
    onForkFromMessage: ((String) -> Unit)? = null,
    /** A tap on an attached image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
    /**
     * `app.appearance.showTimestamps`. **Off hides this bubble's clock**, and off is the
     * default.
     *
     * The clock used to be drawn unconditionally — which is exactly why the switch looked
     * broken: the only thing it reached was the date separators (`ChatScreen`'s
     * `visibleItems`), so turning it off emptied the separators and left a clock on every one
     * of the user's own messages. That is the one timestamp anyone notices, because it sits
     * on the row they just wrote.
     */
    showTimestamps: Boolean = false,
) {
    val palette = PiTheme.palette
    val screenWidthDp = app.pi.ui.theme.piWindowWidthDp()
    val imageOnly = item.text.isEmpty() && item.images.isNotEmpty()
    val horizontalPad = if (imageOnly) 6.dp else 14.dp
    val verticalPad = if (imageOnly) 6.dp else 10.dp
    val bubbleMaxContentWidth = ((screenWidthDp.dp - PiSpacing.pageHorizontal * 2) * 0.86f - horizontalPad * 2)
        .coerceAtLeast(140.dp)
    val singleImageClick: ((PiImage) -> Unit)? = onImageClick?.let { open -> { img -> open(listOf(img), 0) } }

    BlockColumn(modifier) {
        // 气泡右对齐、宽度跟内容走、最宽 86%；MessageActionTarget 只包住气泡本身，不吞掉左侧空白画布。
        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val width = constraints.maxWidth
                    val placeable = measurable.measure(
                        constraints.copy(minWidth = 0, maxWidth = (width * 0.86f).roundToInt()),
                    )
                    layout(width, placeable.height) { placeable.placeRelative(width - placeable.width, 0) }
                }
                .padding(bottom = 10.dp),
        ) {
            MessageActionTarget(
                item = item,
                role = MessageRole.User,
                text = item.text,
                onEditAndFork = onForkFromMessage?.let { fork -> { fork(item.key) } },
            ) {
            Surface(
                color = Color.Transparent,
                contentColor = contentColorFor(palette.userMessageBg),
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp),
                modifier = Modifier.piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp),
                    containerColor = palette.userMessageBg,
                    borderColor = palette.borderMuted.copy(alpha = 0.42f),
                    borderWidth = 0.5.dp,
                ),
            ) {
            Column(
                modifier = Modifier.padding(horizontal = horizontalPad, vertical = verticalPad),
                verticalArrangement = Arrangement.spacedBy(if (imageOnly) 4.dp else PiSpacing.blockGap),
            ) {
                if (item.text.isNotEmpty()) {
                    val transform = app.pi.ui.extension.LocalMarkdownTransform.current
                    val shownText by androidx.compose.runtime.produceState(item.text, item.key, item.text, transform) {
                        value = if (transform == null) item.text else transform.transform(item.text, "user", item.key)
                    }
                    PiMarkdownText(
                        markdown = shownText,
                        modifier = Modifier,
                        textColor = palette.userMessageText,
                        onImageClick = singleImageClick,
                    )
                }
                if (item.images.isNotEmpty()) {
                    val gridModifier = if (item.images.size == 1) {
                        Modifier
                    } else {
                        Modifier.widthIn(min = 200.dp, max = bubbleMaxContentWidth)
                    }
                    ImageGridBlock(
                        images = item.images,
                        modifier = gridModifier,
                        onImageClick = onImageClick,
                        maxWidthDp = bubbleMaxContentWidth,
                    )
                }
                if (showTimestamps) {
                    Text(
                        text = formatClock(item.ts),
                        modifier = Modifier
                            .align(Alignment.End)
                            .then(if (imageOnly) Modifier.padding(horizontal = 4.dp) else Modifier),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                    )
                }
            }
            }
        }
        }
    }
}
