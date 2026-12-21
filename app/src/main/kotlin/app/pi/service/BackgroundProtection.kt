package app.pi.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceShizuku
import app.pi.bridge.DeviceShizukuPolicy
import app.pi.runtime.ChrootCommand
import app.pi.runtime.GuestTreeReaper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure, Android-free background survival policy & shell script builders (unit-tested on bare JVM).
 */
object BackgroundProtectionPolicy {

    enum class OemFamily {
        Xiaomi,
        Oppo,
        Vivo,
        Huawei,
        Samsung,
        Generic,
    }

    fun classifyOem(manufacturer: String?, brand: String?): OemFamily {
        val combined = "${manufacturer.orEmpty()} ${brand.orEmpty()}".lowercase()
        return when {
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") -> OemFamily.Xiaomi
            combined.contains("oppo") || combined.contains("oneplus") || combined.contains("realme") -> OemFamily.Oppo
            combined.contains("vivo") || combined.contains("iqoo") -> OemFamily.Vivo
            combined.contains("huawei") || combined.contains("honor") -> OemFamily.Huawei
            combined.contains("samsung") -> OemFamily.Samsung
            else -> OemFamily.Generic
        }
    }

    /**
     * Parses `Settings.Global.getInt(cr, "settings_enable_monitor_phantom_procs", -1)`.
     *
     * On API < 31 Android had no PhantomProcessList, so child processes are unrestricted.
     * On API >= 31, `0` means the user (or Shizuku/Root) explicitly disabled phantom process
     * monitoring; `1` or absent (`-1`) means monitoring is active by default.
     */
    fun isPhantomMonitorDisabled(rawGlobalValue: Int?, sdkInt: Int): Boolean {
        if (sdkInt < 31) return true
        return rawGlobalValue == 0
    }

    /**
     * Shell script executed via Shizuku (ADB UID 2000) or Root (UID 0) to disable Android's
     * Phantom Process Killer and whitelist [packageName] from Doze & background restrictions.
     */
    fun systemAntiKillScript(packageName: String): String {
        val pkg = sanitizePackageName(packageName)
        return listOf(
            "device_config set_sync_disabled_for_tests persistent 2>/dev/null || true",
            "device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true",
            "settings put global settings_enable_monitor_phantom_procs 0 2>/dev/null || true",
            "dumpsys deviceidle whitelist +$pkg 2>/dev/null || cmd deviceidle whitelist +$pkg 2>/dev/null || true",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true",
        ).joinToString("; ")
    }

    /**
     * Root-only kernel OOM immunity script: pins every PID in [pids] to `oom_score_adj = -1000`
     * so Linux kernel OOM killer & Android `lmkd` ALWAYS kill other apps first and never touch
     * the app process or its Ubuntu/Termux engine process tree.
     */
    fun rootOomShieldScript(
        packageName: String,
        pids: Collection<Int>,
        includeSystemRules: Boolean,
    ): String {
        val cleanPids = pids.filter { it > 0 }.distinct()
        val parts = mutableListOf<String>()
        if (includeSystemRules) {
            parts.add(systemAntiKillScript(packageName))
        }
        if (cleanPids.isNotEmpty()) {
            val pidList = cleanPids.joinToString(" ")
            parts.add("for p in $pidList; do [ -w /proc/\$p/oom_score_adj ] && echo -1000 > /proc/\$p/oom_score_adj 2>/dev/null || true; done")
        }
        return parts.joinToString("; ")
    }

    private fun sanitizePackageName(pkg: String): String =
        pkg.filter { it.isLetterOrDigit() || it == '.' || it == '_' }.ifEmpty { "app.pi" }
}

/**
 * Real-time background survival manager for BOTH **Ubuntu 24.04** and **Termux Native**:
 *  - Audits the 3 real Android system permissions needed to keep background engines alive
 *    (Battery Optimization Unrestricted, Persistent Notification, Child-Process / Background Limits).
 *  - On Rooted devices: silently pins `app.pi` + the active engine PID tree to `oom_score_adj = -1000`
 *    and lifts Android's PhantomProcessList + Doze restrictions on every engine boot.
 *  - On Shizuku-authorized devices: silently lifts Android's PhantomProcessList + Doze + AppOps
 *    background restrictions on engine boot.
 *  - Provides direct 1-tap system permission dialogs & OEM background settings intents.
 */
object BackgroundProtection {

    private const val TAG = "PiBgProtection"
    private const val SETTING_MONITOR_PHANTOM_PROCS = "settings_enable_monitor_phantom_procs"
    private const val ROOT_APPLY_TIMEOUT_MS = 4_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val systemRulesApplied = AtomicBoolean(false)
    private val lastOomProtectedCount = AtomicInteger(0)

    data class Status(
        val ignoringBatteryOptimizations: Boolean,
        val notificationsEnabled: Boolean,
        val phantomMonitorDisabled: Boolean,
        val sdkRequiresPhantomControl: Boolean,
        val rootAvailable: Boolean,
        val shizukuReady: Boolean,
        val serviceRunning: Boolean,
        val serviceBound: Boolean,
        val wakeLockHeld: Boolean,
        val wifiLockHeld: Boolean,
        val oomProtectedPids: Int,
        val lastServiceError: String?,
        val oem: BackgroundProtectionPolicy.OemFamily,
    ) {
        val childProcessProtected: Boolean
            get() = !sdkRequiresPhantomControl || phantomMonitorDisabled

        val allPermissionsReady: Boolean
            get() = ignoringBatteryOptimizations && notificationsEnabled && childProcessProtected
    }

    data class HardeningResult(
        val ok: Boolean,
        val via: String,
        val detail: String,
    )

    /** Fast snapshot of current Android background permissions & live service/lock state. */
    fun audit(context: Context): Status {
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(PowerManager::class.java)
        val ignoringBattery = runCatching {
            pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
        }.getOrDefault(false)
        val notifications = runCatching {
            NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
        }.getOrDefault(true)
        val rawPhantom = runCatching {
            Settings.Global.getInt(appCtx.contentResolver, SETTING_MONITOR_PHANTOM_PROCS, -1)
        }.getOrNull()
        val sdkInt = Build.VERSION.SDK_INT
        val phantomDisabled = BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawPhantom, sdkInt)
        val rootAvailable = runCatching { ChrootCommand.detectCapabilities(forceRefresh = false).hasRoot }
            .getOrDefault(false)
        val shizukuReady = runCatching { DeviceShizuku.isReady() }.getOrDefault(false)

        return Status(
            ignoringBatteryOptimizations = ignoringBattery,
            notificationsEnabled = notifications,
            phantomMonitorDisabled = phantomDisabled,
            sdkRequiresPhantomControl = sdkInt >= Build.VERSION_CODES.S,
            rootAvailable = rootAvailable,
            shizukuReady = shizukuReady,
            serviceRunning = PiEngineService.isRunning(),
            serviceBound = PiEngineService.isServiceBound(),
            wakeLockHeld = PiEngineService.isWakeLockHeld(),
            wifiLockHeld = PiEngineService.isWifiLockHeld(),
            oomProtectedPids = lastOomProtectedCount.get(),
            lastServiceError = PiEngineService.lastStartError,
            oem = BackgroundProtectionPolicy.classifyOem(Build.MANUFACTURER, Build.BRAND),
        )
    }

    /**
     * Best-effort silent hardening invoked automatically after spawning either the Ubuntu or
     * Termux engine:
     *  - If Root is available: writes `oom_score_adj = -1000` to `app.pi` + the engine PID tree
     *    and applies Android PhantomProcess/Doze whitelist rules once per process.
     *  - Else if Shizuku is already granted: applies PhantomProcess/Doze/AppOps whitelist rules
     *    once per process (zero prompts, zero UI interruption).
     */
    fun applyProcessImmunityAsync(context: Context, enginePid: Int? = null) {
        val appCtx = context.applicationContext
        scope.launch {
            runCatching { applyProcessImmunitySync(appCtx, enginePid, forceSystemRules = false) }
                .onFailure { Log.w(TAG, "Silent background hardening skipped: ${it.message}") }
        }
    }

    /** Explicit hardening triggered when the user taps the permission row with Root or Shizuku ready. */
    fun applyPrivilegedHardening(context: Context, enginePid: Int? = null): HardeningResult =
        applyProcessImmunitySync(context.applicationContext, enginePid, forceSystemRules = true)

    private fun applyProcessImmunitySync(
        appCtx: Context,
        enginePid: Int?,
        forceSystemRules: Boolean,
    ): HardeningResult {
        val pkg = appCtx.packageName
        val hasRoot = runCatching { ChrootCommand.detectCapabilities(forceRefresh = false).hasRoot }
            .getOrDefault(false)
        if (hasRoot) {
            val pids = collectProtectedPids(enginePid)
            val includeRules = forceSystemRules || !systemRulesApplied.get()
            val script = BackgroundProtectionPolicy.rootOomShieldScript(pkg, pids, includeRules)
            val ok = runRootScript(script)
            if (ok) {
                if (includeRules) systemRulesApplied.set(true)
                lastOomProtectedCount.set(pids.size)
                return HardeningResult(
                    ok = true,
                    via = "Root",
                    detail = "已为 ${pids.size} 个进程写入内核免杀优先级 (-1000) 并解除系统子进程限制。",
                )
            }
            return HardeningResult(
                ok = false,
                via = "Root",
                detail = "Root 命令执行未完成，请检查 Root 授权状态。",
            )
        }

        if (DeviceShizuku.isReady()) {
            if (!forceSystemRules && systemRulesApplied.get()) {
                return HardeningResult(
                    ok = true,
                    via = "Shizuku",
                    detail = "系统子进程限制与后台白名单已生效。",
                )
            }
            val script = BackgroundProtectionPolicy.systemAntiKillScript(pkg)
            var thrownMessage: String? = null
            val result = try {
                DeviceShizuku.execSync(context = appCtx, command = script, timeoutMs = 12_000)
            } catch (error: DeviceActionException) {
                thrownMessage = error.denial.reason
                null
            } catch (error: Throwable) {
                thrownMessage = error.message ?: error::class.java.simpleName
                null
            }
            val exitCode = result?.optInt("exitCode", -1) ?: -1
            if (exitCode == 0) {
                systemRulesApplied.set(true)
                val backend = result?.optString("backend").orEmpty()
                val viaTag = if (backend == DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS.wireName) {
                    "Shizuku（直连通道）"
                } else {
                    "Shizuku"
                }
                return HardeningResult(
                    ok = true,
                    via = viaTag,
                    detail = "已通过 $viaTag 解除子进程限制并加入系统后台白名单。",
                )
            }
            return HardeningResult(
                ok = false,
                via = "Shizuku",
                detail = DeviceShizukuPolicy.formatHardeningFailureDetail(
                    exitCode = if (result != null) exitCode else null,
                    stderr = result?.optString("stderr"),
                    errorMessage = thrownMessage,
                ),
            )
        }

        return HardeningResult(
            ok = false,
            via = "None",
            detail = "未检测到 Root 或已授权的 Shizuku。",
        )
    }

    private fun collectProtectedPids(enginePid: Int?): List<Int> {
        val pids = LinkedHashSet<Int>()
        pids.add(Process.myPid())
        if (enginePid != null && enginePid > 0) {
            pids.add(enginePid)
            runCatching {
                GuestTreeReaper.capture(enginePid)?.ordered?.forEach { (pid, _) ->
                    if (pid > 0) pids.add(pid)
                }
            }
        }
        return pids.toList()
    }

    private fun runRootScript(script: String): Boolean {
        if (script.isBlank()) return false
        return runCatching {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(ROOT_APPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
            proc.exitValue() == 0
        }.getOrDefault(false)
    }

    /** Opens the direct Android system dialog requesting unrestricted battery usage for this app. */
    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
        val pkg = context.packageName
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, direct)) return true
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, list)) return true
        return openAppDetails(context)
    }

    /** Opens the system notification settings screen for this app. */
    fun openNotificationSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent) || openAppDetails(context)
    }

    /** Opens Android Developer Options (where Android 14+ exposes "Disable child process restrictions"). */
    fun openDeveloperOptions(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent) || openOemBackgroundSettings(context)
    }

    /** Opens OEM-specific battery/autostart settings (HyperOS/MIUI, ColorOS, OriginOS, etc.) with safe fallback. */
    fun openOemBackgroundSettings(context: Context): Boolean {
        val pkg = context.packageName
        val oem = BackgroundProtectionPolicy.classifyOem(Build.MANUFACTURER, Build.BRAND)
        val candidates = when (oem) {
            BackgroundProtectionPolicy.OemFamily.Xiaomi -> listOf(
                Intent().apply {
                    component = ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                    putExtra("package_name", pkg)
                    putExtra("package_label", "Pi")
                },
                Intent().apply {
                    component = ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                },
            )
            BackgroundProtectionPolicy.OemFamily.Oppo -> listOf(
                Intent().apply {
                    component = ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                },
                Intent().apply {
                    component = ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity")
                },
            )
            BackgroundProtectionPolicy.OemFamily.Vivo -> listOf(
                Intent().apply {
                    component = ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                },
            )
            BackgroundProtectionPolicy.OemFamily.Huawei -> listOf(
                Intent().apply {
                    component = ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
                },
            )
            else -> emptyList()
        }
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStartActivity(context, intent)) return true
        }
        return openAppDetails(context)
    }

    fun openAppDetails(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean =
        runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
}
