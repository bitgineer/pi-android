package app.pi

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import app.pi.bridge.MediaJobManager
import app.pi.i18n.PiLocale
import app.pi.ui.theme.PiUiScale
import app.pi.i18n.PiStrings
import app.pi.runtime.PiCrashStore
import app.pi.service.PiEngineService
import app.pi.di.PiAppContainer
import app.pi.di.PiAppGraph
import dev.zacsweers.metro.createGraphFactory

/**
 * Process-wide entry point.
 *
 * Deliberately thin: the engine is *not* started here, and no `WebView` API is invoked
 * here (see `PiWebViewBootstrap.ensureWholeDocumentDraw()` for lazy one-time WebView setup).
 */
class PiApplication : Application() {

    /** Process-wide compile-time verified Metro DI dependency graph (zero cold-start cost). */
    val graph: PiAppGraph by lazy { createGraphFactory<PiAppGraph.Factory>().create(this) }

    /** Compatibility alias for callers reading `application.container`. */
    val container: PiAppContainer get() = graph

    override fun onCreate() {
        super.onCreate()
        instance = this
        PiActivityTracker.install(this)
        PiCrashStore.installUncaughtExceptionHandler(this)
        // PiLocale.init() invokes the callback once synchronously when ready.
        PiLocale.init(this) { createNotificationChannels() }
        PiUiScale.init(this)
        MediaJobManager.setObserver { snapshot ->
            PiEngineService.reportMediaJob(this, snapshot)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        PiLocale.onSystemConfigurationChanged(this, newConfig)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ENGINE) }
        val channel = NotificationChannel(
            CHANNEL_ENGINE,
            PiStrings.get(R.string.notif_channel_engine),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = PiStrings.get(R.string.notif_channel_engine_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val LEGACY_CHANNEL_ENGINE = "pi.engine"
        const val CHANNEL_ENGINE = "pi.engine.guard"

        lateinit var instance: PiApplication
            private set

        val context: Context get() = instance.applicationContext
    }
}
