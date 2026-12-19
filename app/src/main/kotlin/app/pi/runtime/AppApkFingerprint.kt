package app.pi.runtime

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat

/**
 * Process-wide cached fingerprint of the currently installed APK (`<lastUpdateTime>-<versionCode>`).
 *
 * Used by `PiEngineHost`, `TermuxProvisioner`, and `BuiltinMediaStore` as an O(1) gate so
 * unchanged cold launches perform zero `PackageManager` IPC calls after the first lookup and
 * never re-read APK assets until an actual APK install/upgrade occurs.
 */
object AppApkFingerprint {
    @Volatile
    private var cached: String? = null

    fun of(context: Context): String {
        cached?.let { return it }
        val appContext = context.applicationContext
        return runCatching {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            val versionCode = PackageInfoCompat.getLongVersionCode(info)
            "${info.lastUpdateTime}-$versionCode".also { cached = it }
        }.getOrElse { error ->
            "读不到：${error::class.java.simpleName}"
        }
    }
}
