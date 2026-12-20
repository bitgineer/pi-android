package app.pi.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Feather-light, whisper-crisp tactile feedback vocabulary backed by native
 * Android `View.performHapticFeedback`. Strictly respects the user's system
 * haptic setting and avoids heavy buzzes (`CONFIRM`/`REJECT`/`LONG_PRESS`).
 */
object PiTactile {

    private fun ultraLightCode(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ->
            HapticFeedbackConstants.TEXT_HANDLE_MOVE
        else -> HapticFeedbackConstants.CLOCK_TICK
    }

    /** Whisper-light micro-detent: chips, toggles, cards, compact icon buttons. */
    fun tick(view: View) {
        view.performHapticFeedback(ultraLightCode())
    }

    /** Feather-light neutral tap: buttons, text actions, list rows. */
    fun click(view: View) {
        view.performHapticFeedback(ultraLightCode())
    }

    /** Clean, restrained confirmation: send, save, copy. */
    fun confirm(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Subtle cancel/warning tap without heavy buzz. */
    fun reject(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Feather-light toggle tap. */
    fun toggle(view: View, checked: Boolean) {
        view.performHapticFeedback(ultraLightCode())
    }

    /** Restrained long-press anchor. */
    fun longPress(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
}
