package app.pi.ui.blocks

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pi.protocol.DateSeparator
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme

/** 日期分隔条：柔和细线夹着一枚微描边居中日期胶囊。 */
@Composable
fun DateSeparatorBlock(
    item: DateSeparator,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val pillShape = PiShapes.badge
    val pillBg = lerp(palette.pageBg, palette.cardBg, 0.72f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PiHairline(modifier = Modifier.weight(1f))
        Surface(
            color = Color.Transparent,
            contentColor = contentColorFor(pillBg),
            shape = pillShape,
            modifier = Modifier
                .padding(horizontal = 10.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = pillShape,
                    containerColor = pillBg,
                    borderColor = palette.borderMuted.copy(alpha = 0.55f),
                    borderWidth = 0.5.dp,
                ),
        ) {
            Text(
                text = item.label.ifEmpty { formatClock(item.ts) },
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = palette.metaOnCanvas,
            )
        }
        PiHairline(modifier = Modifier.weight(1f))
    }
}
