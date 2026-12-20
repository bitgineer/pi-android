package app.pi.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Global zero-ripple luxury press indication.
 *
 * Replaces Material's spreading grey ripple with a calm, uniform surface tint
 * that settles rapidly on press (60ms) and releases smoothly (140ms). Paired
 * with [piPressScale] and feather-light [PiTactile] micro-haptics, every button,
 * capsule, card, and list row shares one consistent tactile feel.
 */
data class PiPressIndication(
    private val isDark: Boolean,
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PiPressIndicationNode(interactionSource, isDark)

    private class PiPressIndicationNode(
        private val interactionSource: InteractionSource,
        private val isDark: Boolean,
    ) : Modifier.Node(), DrawModifierNode {

        private val pressAlpha = Animatable(0f)
        private var animJob: Job? = null

        override fun onAttach() {
            coroutineScope.launch {
                interactionSource.interactions.collect { interaction ->
                    when (interaction) {
                        is PressInteraction.Press -> {
                            animJob?.cancel()
                            animJob = coroutineScope.launch {
                                pressAlpha.animateTo(
                                    targetValue = if (isDark) 0.068f else 0.048f,
                                    animationSpec = tween(durationMillis = 60),
                                )
                            }
                        }
                        is PressInteraction.Release,
                        is PressInteraction.Cancel,
                        -> {
                            animJob?.cancel()
                            animJob = coroutineScope.launch {
                                pressAlpha.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(durationMillis = 140),
                                )
                            }
                        }
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            val alpha = pressAlpha.value
            if (alpha > 0.001f) {
                val tint = if (isDark) Color.White else Color.Black
                drawRect(color = tint.copy(alpha = alpha))
            }
        }
    }
}
