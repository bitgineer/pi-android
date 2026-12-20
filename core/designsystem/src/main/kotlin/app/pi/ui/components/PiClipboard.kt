package app.pi.ui.components

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Modern Android clipboard helper replacing Compose's deprecated `LocalClipboardManager`.
 *
 * - Synchronous (safe directly inside Compose click handlers without coroutine boilerplate).
 * - Supports Android 13+ (API 33) `ClipDescription.EXTRA_IS_SENSITIVE` so API keys, OAuth codes,
 *   and credentials are masked in the system clipboard preview overlay.
 * - Safe across minSdk 26..targetSdk 36.
 */
object PiClipboard {

    fun copyText(
        context: Context,
        text: String,
        label: String = "Pi",
        sensitive: Boolean = false,
    ): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        return runCatching {
            manager.setPrimaryClip(clip)
            true
        }.getOrDefault(false)
    }

    fun readText(context: Context): String? {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        return runCatching {
            val clip = manager.primaryClip ?: return@runCatching null
            if (clip.itemCount <= 0) return@runCatching null
            clip.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull()
    }
}

@Immutable
class PiClipboardHandle internal constructor(private val appContext: Context) {
    fun copy(text: String, label: String = "Pi", sensitive: Boolean = false): Boolean =
        PiClipboard.copyText(appContext, text, label = label, sensitive = sensitive)

    fun readText(): String? = PiClipboard.readText(appContext)
}

@Composable
fun rememberPiClipboard(): PiClipboardHandle {
    val appContext = LocalContext.current.applicationContext
    return remember(appContext) { PiClipboardHandle(appContext) }
}
