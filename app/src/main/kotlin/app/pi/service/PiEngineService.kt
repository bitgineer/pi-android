package app.pi.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pi.MainActivity
import app.pi.PiApplication
import app.pi.R
import app.pi.bridge.MediaJobManager
import app.pi.i18n.PiLocale
import app.pi.i18n.PiStrings

/**
 * Always-on foreground keep-alive service with a zero-button, real-time minimalist status notification:
 *  - Idle: clean single-line status (`PI 运行中` / `PI is running`)
 *  - AI working: live phase (`正在启动` / `正在思考` / `正在回复` / `正在执行 · <tool>`)
 *  - Native media / GPU jobs: real progress bar (`视频合成` / `网页渲染` / `着色器渲染` / `视频抽帧` / `系统命令`)
 *    with trailing-edge throttling so SystemUI never drops rapid progress updates.
 */
class PiEngineService : Service() {

    enum class AgentPhase {
        Idle,
        Booting,
        Thinking,
        Replying,
        RunningTool,
        Busy,
    }

    data class AgentStatus(
        val phase: AgentPhase = AgentPhase.Idle,
        val detail: String? = null,
    )

    private data class RenderedNotif(
        val key: String,
        val title: String,
        val text: String?,
        val progress: Int,
        val indeterminate: Boolean,
        val showProgress: Boolean,
        val urgentTransition: Boolean,
        val promoteLiveUpdate: Boolean = false,
        val shortCriticalText: String? = null,
    )

    private class LocalBinder : Binder()

    private val localBinder = LocalBinder()

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var foregroundStarted: Boolean = false

    @Volatile
    private var lastForegroundType: Int = 0

    private val wakeLockLock = Any()
    private val notifyLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeLockRenewRunnable: Runnable? = null
    private var lastNotifyElapsedMs: Long = 0L
    private var lastPostedKey: String? = null
    private var lastPostedCategory: String? = null
    private var pendingNotifyRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (PiEngineLifecyclePolicy.startCommand(intent?.action, systemRestart = intent == null)) {
            PiEngineLifecyclePolicy.StartCommand.StopEngine -> {
                if (!foregroundStarted) {
                    runCatching { startForegroundWithNotification() }
                }
                MediaJobManager.cancelAllActive()
                stopEngineAndSelf()
            }
            PiEngineLifecyclePolicy.StartCommand.CancelMediaJobs -> {
                if (!foregroundStarted) {
                    runCatching { startForegroundWithNotification() }
                }
                MediaJobManager.cancelAllActive()
                activeMediaJob = MediaJobManager.activeSnapshot()
                if (!engineRequestsForeground && !desiredWorkActive && activeMediaJob == null && activeTerminalCount <= 0) {
                    stopServiceOnlyInternal()
                } else {
                    applyCombinedState(immediate = true)
                }
            }
            PiEngineLifecyclePolicy.StartCommand.MediaJobUpdate -> {
                if (activeMediaJob == null && !engineRequestsForeground && !desiredWorkActive && activeTerminalCount <= 0) {
                    if (!foregroundStarted) {
                        runCatching { startForegroundWithNotification() }
                    }
                    stopServiceOnlyInternal()
                } else {
                    startForegroundWithNotification()
                }
            }
            PiEngineLifecyclePolicy.StartCommand.StartEngine -> {
                engineRequestsForeground = true
                startForegroundWithNotification()
            }
        }
        return START_NOT_STICKY
    }

    private fun desiredForegroundType(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && activeMediaJob != null ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else -> 0
    }

    private fun shouldHoldLocksNow(): Boolean =
        PiEngineLifecyclePolicy.shouldHoldWakeLock(
            booting = currentAgentStatus.phase == AgentPhase.Booting,
            turnRunning = desiredWorkActive,
            mediaJobsActive = activeMediaJob != null,
            terminalSessionsActive = activeTerminalCount > 0,
            engineAttached = engineRequestsForeground,
        )

    private fun startForegroundWithNotification() {
        if (shouldHoldLocksNow()) acquireWakeLock() else releaseWakeLock()
        val type = desiredForegroundType()
        val rendered = renderCurrentState()
        val notification = buildNotification(rendered)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            type,
        )
        lastForegroundType = type
        lastStartError = null
        synchronized(notifyLock) {
            lastPostedKey = rendered.key
            lastPostedCategory = rendered.categoryKey()
            lastNotifyElapsedMs = SystemClock.elapsedRealtime()
            pendingNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingNotifyRunnable = null
        }
        foregroundStarted = true
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val mediaFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            0
        }
        val keepEngineAlive = engineRequestsForeground || desiredWorkActive || activeTerminalCount > 0
        if (PiEngineLifecyclePolicy.shouldDemoteMediaTimeoutToSpecialUse(fgsType, mediaFlag, keepEngineAlive)) {
            MediaJobManager.cancelAllActive()
            activeMediaJob = null
            runCatching { startForegroundWithNotification() }
                .onFailure { stopServiceOnlyInternal() }
            return
        }
        stopServiceOnlyInternal()
    }

    private fun RenderedNotif.categoryKey(): String = key.substringBefore('|')

    private fun renderCurrentState(): RenderedNotif {
        val mediaJob = activeMediaJob
        if (mediaJob != null) {
            val title = formatMediaKindTitle(mediaJob.kind)
            val stageLabel = formatMediaStageLabel(mediaJob.stage, mediaJob.kind)
            if (mediaJob.kind == "shizuku_exec") {
                return RenderedNotif(
                    key = "media:${mediaJob.primaryJobId}|$title|$stageLabel",
                    title = title,
                    text = stageLabel,
                    progress = 0,
                    indeterminate = false,
                    showProgress = false,
                    urgentTransition = true,
                    promoteLiveUpdate = true,
                    shortCriticalText = formatShortCriticalText(
                        phase = null,
                        mediaKind = mediaJob.kind,
                        progress = 0,
                        indeterminate = true,
                    ),
                )
            }
            val progress = mediaJob.progress.coerceIn(0, 100)
            val indeterminate = progress <= 0 && (mediaJob.stage == "queued" || mediaJob.stage == "preparing")
            val text = if (mediaJob.activeCount > 1) {
                PiStrings.get(R.string.media_job_text_multi, stageLabel, progress, mediaJob.activeCount - 1)
            } else {
                PiStrings.get(R.string.media_job_text, stageLabel, progress)
            }
            val urgent = progress == 0 || progress >= 100
            return RenderedNotif(
                key = "media:${mediaJob.primaryJobId}|$title|$text|$progress|$indeterminate",
                title = title,
                text = text,
                progress = progress,
                indeterminate = indeterminate,
                showProgress = true,
                urgentTransition = urgent,
                promoteLiveUpdate = true,
                shortCriticalText = formatShortCriticalText(
                    phase = null,
                    mediaKind = mediaJob.kind,
                    progress = progress,
                    indeterminate = indeterminate,
                ),
            )
        }

        val status = currentAgentStatus
        return when (status.phase) {
            AgentPhase.Booting -> RenderedNotif(
                key = "boot|starting",
                title = PiStrings.get(R.string.notif_status_booting),
                text = null,
                progress = 0,
                indeterminate = true,
                showProgress = false,
                urgentTransition = true,
                promoteLiveUpdate = true,
                shortCriticalText = formatShortCriticalText(phase = AgentPhase.Booting),
            )
            AgentPhase.RunningTool -> {
                val tool = status.detail?.trim().orEmpty().ifEmpty { "tool" }
                val title = PiStrings.get(R.string.notif_status_running_tool, tool)
                RenderedNotif(
                    key = "tool|$tool",
                    title = title,
                    text = null,
                    progress = 0,
                    indeterminate = false,
                    showProgress = false,
                    urgentTransition = true,
                    promoteLiveUpdate = true,
                    shortCriticalText = formatShortCriticalText(phase = AgentPhase.RunningTool, detail = tool),
                )
            }
            AgentPhase.Thinking -> RenderedNotif(
                key = "thinking|active",
                title = PiStrings.get(R.string.notif_status_thinking),
                text = null,
                progress = 0,
                indeterminate = false,
                showProgress = false,
                urgentTransition = true,
                promoteLiveUpdate = true,
                shortCriticalText = formatShortCriticalText(phase = AgentPhase.Thinking),
            )
            AgentPhase.Replying -> RenderedNotif(
                key = "replying|active",
                title = PiStrings.get(R.string.notif_status_replying),
                text = null,
                progress = 0,
                indeterminate = false,
                showProgress = false,
                urgentTransition = true,
                promoteLiveUpdate = true,
                shortCriticalText = formatShortCriticalText(phase = AgentPhase.Replying),
            )
            AgentPhase.Busy -> {
                val detail = status.detail?.trim()?.takeIf { it.isNotEmpty() }
                val title = if (detail != null) {
                    PiStrings.get(R.string.notif_status_busy_detail, detail)
                } else {
                    PiStrings.get(R.string.notif_status_working)
                }
                RenderedNotif(
                    key = "busy|${detail.orEmpty()}",
                    title = title,
                    text = null,
                    progress = 0,
                    indeterminate = false,
                    showProgress = false,
                    urgentTransition = true,
                    promoteLiveUpdate = true,
                    shortCriticalText = formatShortCriticalText(phase = AgentPhase.Busy, detail = detail),
                )
            }
            AgentPhase.Idle -> {
                val title = if (desiredWorkActive) {
                    PiStrings.get(R.string.notif_status_working)
                } else {
                    PiStrings.get(R.string.engine_running_title)
                }
                RenderedNotif(
                    key = "idle|$desiredWorkActive",
                    title = title,
                    text = null,
                    progress = 0,
                    indeterminate = false,
                    showProgress = false,
                    urgentTransition = true,
                    promoteLiveUpdate = desiredWorkActive,
                    shortCriticalText = if (desiredWorkActive) {
                        formatShortCriticalText(phase = AgentPhase.Busy)
                    } else {
                        null
                    },
                )
            }
        }
    }

    private fun buildNotification(rendered: RenderedNotif): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        if (rendered.showProgress) {
            if (Build.VERSION.SDK_INT >= 36) {
                val style = Notification.ProgressStyle()
                    .addProgressSegment(Notification.ProgressStyle.Segment(100))
                    .setStyledByProgress(true)
                if (rendered.indeterminate) {
                    style.setProgressIndeterminate(true)
                } else {
                    style.setProgress(rendered.progress)
                }
                val liveBuilder = Notification.Builder(this, PiApplication.CHANNEL_ENGINE)
                    .setSmallIcon(R.drawable.ic_launcher_monochrome)
                    .setContentTitle(rendered.title)
                    .setContentText(rendered.text)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(open)
                    .setStyle(style)
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (rendered.promoteLiveUpdate) {
                    liveBuilder.addExtras(
                        Bundle().apply {
                            putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                        },
                    )
                    rendered.shortCriticalText?.let { liveBuilder.setShortCriticalText(it) }
                }
                return liveBuilder.build()
            }
            return NotificationCompat.Builder(this, PiApplication.CHANNEL_ENGINE)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(rendered.title)
                .setContentText(rendered.text)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setProgress(100, rendered.progress, rendered.indeterminate)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        if (Build.VERSION.SDK_INT >= 36 && rendered.promoteLiveUpdate) {
            val liveBuilder = Notification.Builder(this, PiApplication.CHANNEL_ENGINE)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(rendered.title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addExtras(
                    Bundle().apply {
                        putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                    },
                )
            if (!rendered.text.isNullOrBlank()) {
                liveBuilder.setContentText(rendered.text)
            }
            rendered.shortCriticalText?.let { liveBuilder.setShortCriticalText(it) }
            return liveBuilder.build()
        }

        val builder = NotificationCompat.Builder(this, PiApplication.CHANNEL_ENGINE)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(rendered.title)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (!rendered.text.isNullOrBlank()) {
            builder.setContentText(rendered.text)
        }
        return builder.build()
    }

    /** Schedules or immediately posts the notification with trailing-edge throttling (350ms for progress ticks). */
    fun updateNotification(immediate: Boolean = false) {
        val rendered = renderCurrentState()
        val now = SystemClock.elapsedRealtime()
        val delayMs: Long
        synchronized(notifyLock) {
            if (rendered.key == lastPostedKey) return
            val categoryChanged = rendered.categoryKey() != lastPostedCategory
            val elapsed = now - lastNotifyElapsedMs
            if (immediate || categoryChanged || rendered.urgentTransition || elapsed >= NOTIFY_THROTTLE_MS) {
                pendingNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingNotifyRunnable = null
                lastPostedKey = rendered.key
                lastPostedCategory = rendered.categoryKey()
                lastNotifyElapsedMs = now
                delayMs = 0L
            } else {
                if (pendingNotifyRunnable != null) return
                delayMs = (NOTIFY_THROTTLE_MS - elapsed).coerceAtLeast(50L)
                val flush = Runnable {
                    if (instance !== this@PiEngineService || !foregroundStarted) return@Runnable
                    val latest = renderCurrentState()
                    synchronized(notifyLock) {
                        pendingNotifyRunnable = null
                        if (latest.key == lastPostedKey) return@Runnable
                        lastPostedKey = latest.key
                        lastPostedCategory = latest.categoryKey()
                        lastNotifyElapsedMs = SystemClock.elapsedRealtime()
                    }
                    postNotificationSafely(latest)
                }
                pendingNotifyRunnable = flush
                mainHandler.postDelayed(flush, delayMs)
                return
            }
        }
        if (delayMs == 0L) {
            postNotificationSafely(rendered)
        }
    }

    private fun postNotificationSafely(rendered: RenderedNotif) {
        if (!foregroundStarted || instance !== this) return
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID, buildNotification(rendered))
        }
    }

    private fun applyCombinedState(immediate: Boolean = false) {
        if (shouldHoldLocksNow()) acquireWakeLock() else releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            foregroundStarted &&
            desiredForegroundType() != lastForegroundType
        ) {
            val promoteOrDemote = {
                if (foregroundStarted && instance === this) {
                    runCatching { startForegroundWithNotification() }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                promoteOrDemote()
            } else {
                mainHandler.post(promoteOrDemote)
            }
            return
        }
        updateNotification(immediate = immediate)
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        synchronized(wakeLockLock) {
            val power = getSystemService(PowerManager::class.java)
            if (power != null) {
                val existing = wakeLock
                if (existing == null) {
                    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                        setReferenceCounted(false)
                        acquire(WAKE_LOCK_TIMEOUT_MS)
                    }
                } else {
                    // Refresh rolling lease so multi-hour background sessions never silently expire.
                    runCatching { existing.acquire(WAKE_LOCK_TIMEOUT_MS) }
                }
            }
            if (wifiLock?.isHeld != true) {
                val wifi = applicationContext.getSystemService(WifiManager::class.java)
                if (wifi != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    runCatching {
                        wifiLock = wifi.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }
                }
            }
            scheduleWakeLockRenewalLocked()
        }
    }

    private fun scheduleWakeLockRenewalLocked() {
        wakeLockRenewRunnable?.let { mainHandler.removeCallbacks(it) }
        val renew = Runnable {
            if (instance !== this@PiEngineService) return@Runnable
            if (shouldHoldLocksNow()) {
                acquireWakeLock()
            } else {
                releaseWakeLock()
            }
        }
        wakeLockRenewRunnable = renew
        mainHandler.postDelayed(renew, WAKE_LOCK_RENEW_INTERVAL_MS)
    }

    private fun stopEngineAndSelf() {
        engineRequestsForeground = false
        desiredWorkActive = false
        currentAgentStatus = AgentStatus()
        PiEngineController.stop()
        stopServiceOnlyInternal()
    }

    /** Stop the foreground service and release WakeLock/WifiLock WITHOUT stopping the engine process. */
    private fun stopServiceOnlyInternal() {
        releaseWakeLock()
        unbindIfBound()
        synchronized(notifyLock) {
            pendingNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingNotifyRunnable = null
            lastPostedKey = null
            lastPostedCategory = null
        }
        val stopBlock = {
            if (!foregroundStarted) {
                runCatching { startForegroundWithNotification() }
            }
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopBlock()
        } else {
            mainHandler.post(stopBlock)
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            wakeLockRenewRunnable?.let { mainHandler.removeCallbacks(it) }
            wakeLockRenewRunnable = null
            wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
            wakeLock = null
            wifiLock?.let { runCatching { if (it.isHeld) it.release() } }
            wifiLock = null
        }
    }

    override fun onDestroy() {
        synchronized(notifyLock) {
            pendingNotifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingNotifyRunnable = null
        }
        releaseWakeLock()
        unbindIfBound()
        instance = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = PiEngineLifecyclePolicy.ACTION_STOP
        const val ACTION_CANCEL_MEDIA_JOBS = PiEngineLifecyclePolicy.ACTION_CANCEL_MEDIA_JOBS
        const val ACTION_MEDIA_JOB_UPDATE = PiEngineLifecyclePolicy.ACTION_MEDIA_JOB_UPDATE

        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "pi:engine"
        private const val WIFI_LOCK_TAG = "pi:engine:wifi"
        private const val NOTIFY_THROTTLE_MS = 350L
        private const val WAKE_LOCK_TIMEOUT_MS = PiEngineLifecyclePolicy.WAKE_LOCK_LEASE_MS
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = PiEngineLifecyclePolicy.WAKE_LOCK_RENEW_INTERVAL_MS

        private val bindLock = Any()

        @Volatile
        private var instance: PiEngineService? = null

        @Volatile
        private var serviceBound: Boolean = false

        private var boundContext: Context? = null
        private var boundConnection: ServiceConnection? = null

        /** Last error from `startForegroundService`, cleared on next successful start. */
        @Volatile
        var lastStartError: String? = null
            private set

        /** Latest requested engine WakeLock/work state. */
        @Volatile
        private var desiredWorkActive: Boolean = false

        /** Number of running interactive terminal sessions (dev servers, shells). */
        @Volatile
        private var activeTerminalCount: Int = 0

        /** Latest high-level AI activity state shown in the minimalist notification. */
        @Volatile
        private var currentAgentStatus: AgentStatus = AgentStatus()

        /** Whether the engine ViewModel currently requests foreground protection (always on while alive). */
        @Volatile
        private var engineRequestsForeground: Boolean = false

        /** Latest snapshot of active native media/GPU jobs, or null when none are running. */
        @Volatile
        private var activeMediaJob: MediaJobManager.ActiveJobSnapshot? = null

        /** Whether the service exists right now. */
        fun isRunning(): Boolean = instance != null

        /** Whether the process holds a live `BIND_IMPORTANT` connection to the foreground service. */
        fun isServiceBound(): Boolean = serviceBound

        /** Ensures the foreground keep-alive service is started and bound with BIND_IMPORTANT (idempotent). */
        fun ensureRunning(context: Context) {
            engineRequestsForeground = true
            val appCtx = context.applicationContext
            ensureBound(appCtx)
            val live = instance
            if (live != null) {
                live.applyCombinedState(immediate = false)
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, PiEngineService::class.java),
                )
            }.onSuccess {
                lastStartError = null
            }.onFailure { err ->
                lastStartError = "${err::class.java.simpleName}: ${err.message ?: "startForegroundService failed"}"
            }
        }

        private fun ensureBound(appCtx: Context) {
            synchronized(bindLock) {
                if (boundConnection != null) return
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        serviceBound = true
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        serviceBound = false
                    }

                    override fun onNullBinding(name: ComponentName?) {
                        serviceBound = false
                    }
                }
                val ok = runCatching {
                    appCtx.bindService(
                        Intent(appCtx, PiEngineService::class.java),
                        conn,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                    )
                }.getOrDefault(false)
                if (ok) {
                    boundContext = appCtx
                    boundConnection = conn
                }
            }
        }

        private fun unbindIfBound() {
            synchronized(bindLock) {
                val ctx = boundContext
                val conn = boundConnection
                boundContext = null
                boundConnection = null
                serviceBound = false
                if (ctx != null && conn != null) {
                    runCatching { ctx.unbindService(conn) }
                }
            }
        }

        fun reportWork(active: Boolean) {
            desiredWorkActive = active
            instance?.applyCombinedState(immediate = true)
        }

        /** Updates WakeLock demand and high-level AI status together (change-gated by caller). */
        fun reportAgentState(active: Boolean, status: AgentStatus) {
            val changed = desiredWorkActive != active || currentAgentStatus != status
            desiredWorkActive = active
            currentAgentStatus = status
            if (changed) {
                instance?.applyCombinedState(immediate = true)
            }
        }

        /** Updates running interactive terminal session count so background dev servers stay protected. */
        fun reportTerminalSessions(count: Int) {
            val clamped = count.coerceAtLeast(0)
            if (activeTerminalCount == clamped) return
            activeTerminalCount = clamped
            instance?.applyCombinedState(immediate = false)
        }

        /** Re-renders the live notification immediately (e.g. after runtime language switch). */
        fun refreshLocale() {
            val live = instance ?: return
            synchronized(live.notifyLock) {
                live.lastPostedKey = null
            }
            live.updateNotification(immediate = true)
        }

        /**
         * Keeps the foreground service and WakeLock active whenever any native media/GPU render job
         * is running, updating the notification progress bar in real time, and restoring normal
         * agent status once the last job completes.
         */
        fun reportMediaJob(context: Context, snapshot: MediaJobManager.ActiveJobSnapshot?) {
            val prevKind = activeMediaJob?.kind
            val prevId = activeMediaJob?.primaryJobId
            activeMediaJob = snapshot
            val live = instance
            if (snapshot != null) {
                if (live != null) {
                    val immediate = prevId != snapshot.primaryJobId || prevKind != snapshot.kind || snapshot.progress >= 100
                    live.applyCombinedState(immediate = immediate)
                } else {
                    runCatching {
                        ContextCompat.startForegroundService(
                            context.applicationContext,
                            Intent(context.applicationContext, PiEngineService::class.java)
                                .setAction(ACTION_MEDIA_JOB_UPDATE),
                        )
                    }.onFailure { err ->
                        lastStartError = "${err::class.java.simpleName}: ${err.message ?: "startForegroundService failed"}"
                    }
                }
            } else if (live != null) {
                if (!engineRequestsForeground && !desiredWorkActive && activeTerminalCount <= 0) {
                    live.stopServiceOnlyInternal()
                } else {
                    live.applyCombinedState(immediate = true)
                }
            }
        }

        /** Stop the foreground service + WakeLock ONLY (never kills the engine process). */
        fun stopServiceOnly() {
            engineRequestsForeground = false
            desiredWorkActive = false
            currentAgentStatus = AgentStatus()
            val live = instance
            if (live == null) {
                unbindIfBound()
                return
            }
            if (activeMediaJob != null || activeTerminalCount > 0) {
                live.applyCombinedState(immediate = true)
            } else {
                live.stopServiceOnlyInternal()
            }
        }

        /** Stop the service **and the engine it exists for**, if it is running. */
        fun stopIfRunning() {
            engineRequestsForeground = false
            desiredWorkActive = false
            currentAgentStatus = AgentStatus()
            val live = instance
            if (live == null) {
                unbindIfBound()
                return
            }
            live.stopEngineAndSelf()
        }

        fun isWakeLockHeld(): Boolean = instance?.wakeLock?.isHeld == true

        fun isWifiLockHeld(): Boolean = instance?.wifiLock?.isHeld == true

        internal fun formatMediaKindTitle(kind: String, isZh: Boolean = PiLocale.isZh): String = when (kind) {
            "studio_render" -> if (isZh) "视频渲染" else "Studio Render"
            "studio_preview" -> if (isZh) "预览渲染" else "Studio Preview"
            "video_compose" -> if (isZh) "视频合成" else "Video Compose"
            "web_render", "gpu_web_video" -> if (isZh) "网页渲染" else "Web Render"
            "shader_render", "gpu_agsl_video" -> if (isZh) "着色器渲染" else "Shader Render"
            "extract_frames" -> if (isZh) "视频抽帧" else "Frame Extract"
            "shizuku_exec" -> if (isZh) "系统命令" else "System Command"
            else -> if (isZh) "后台任务" else "Background Task"
        }

        internal fun formatMediaStageLabel(stage: String, kind: String, isZh: Boolean = PiLocale.isZh): String {
            val trimmed = stage.trim()
            if (trimmed.isEmpty() || trimmed == kind) {
                return if (isZh) "处理中" else "Processing"
            }
            if (trimmed.startsWith("rendering_frame_")) {
                val frac = trimmed.removePrefix("rendering_frame_")
                return if (isZh) "渲染第 $frac 帧" else "Frame $frac"
            }
            if (trimmed.startsWith("extracting_")) {
                val frac = trimmed.removePrefix("extracting_")
                return if (isZh) "抽帧 $frac" else "Extracting $frac"
            }
            if (trimmed.startsWith("parallel_encode_x")) {
                val n = trimmed.removePrefix("parallel_encode_x")
                return if (isZh) "并行硬编 ×$n" else "Parallel ×$n"
            }
            return when (trimmed) {
                "queued" -> if (isZh) "排队中" else "Queued"
                "preparing" -> if (isZh) "准备中" else "Preparing"
                "cache_hit" -> if (isZh) "缓存命中" else "Cache hit"
                "tier0_passthrough" -> if (isZh) "无损直通" else "Passthrough"
                "tier1_gpu_gl" -> if (isZh) "GPU 硬编" else "GPU Render"
                "tier2_rendernode" -> if (isZh) "字幕硬编" else "Subtitle Render"
                "tier3_zero_copy_webview" -> if (isZh) "零拷贝网页硬编" else "Zero-Copy Web Render"
                "analyzing_audio" -> if (isZh) "分析音频" else "Analyzing audio"
                "encoding" -> if (isZh) "编码中" else "Encoding"
                "muxing_audio" -> if (isZh) "合入音轨" else "Muxing audio"
                "saving_to_gallery" -> if (isZh) "保存相册" else "Saving to gallery"
                "finalizing" -> if (isZh) "保存中" else "Finalizing"
                "loading_page" -> if (isZh) "加载页面" else "Loading page"
                "capturing_image" -> if (isZh) "截图中" else "Capturing"
                "exporting_pdf" -> if (isZh) "导出 PDF" else "Exporting PDF"
                "running" -> if (isZh) "执行中" else "Running"
                else -> trimmed
            }
        }

        /**
         * Formats the compact (<= 7 chars) Android 16/17 Live Update status-bar chip text.
         */
        internal fun formatShortCriticalText(
            phase: AgentPhase?,
            mediaKind: String? = null,
            progress: Int = 0,
            indeterminate: Boolean = false,
            detail: String? = null,
            isZh: Boolean = PiLocale.isZh,
        ): String {
            val raw = when {
                mediaKind == "shizuku_exec" -> if (isZh) "命令" else "Shell"
                mediaKind != null -> if (indeterminate) {
                    if (isZh) "准备中" else "Prep"
                } else {
                    "${progress.coerceIn(0, 100)}%"
                }
                phase == AgentPhase.Booting -> if (isZh) "启动中" else "Boot"
                phase == AgentPhase.Thinking -> if (isZh) "思考中" else "Think"
                phase == AgentPhase.Replying -> if (isZh) "回复中" else "Reply"
                phase == AgentPhase.RunningTool -> {
                    val shortTool = detail?.trim()?.takeIf { it.isNotEmpty() }
                    if (shortTool != null && shortTool.length <= 7) {
                        shortTool
                    } else if (isZh) {
                        "执行中"
                    } else {
                        "Tool"
                    }
                }
                phase == AgentPhase.Busy -> if (isZh) "处理中" else "Work"
                else -> "Pi"
            }
            return raw.take(7)
        }
    }
}
