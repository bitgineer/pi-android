package app.pi.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundProtectionPolicyTest {

    @Test
    fun classifyOem_recognizesMajorAndroidVendors() {
        assertEquals(BackgroundProtectionPolicy.OemFamily.Xiaomi, BackgroundProtectionPolicy.classifyOem("Xiaomi", "Redmi"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Xiaomi, BackgroundProtectionPolicy.classifyOem("XIAOMI", "POCO"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Oppo, BackgroundProtectionPolicy.classifyOem("OnePlus", "OnePlus"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Vivo, BackgroundProtectionPolicy.classifyOem("vivo", "iQOO"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Huawei, BackgroundProtectionPolicy.classifyOem("HONOR", "HONOR"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Samsung, BackgroundProtectionPolicy.classifyOem("samsung", "samsung"))
        assertEquals(BackgroundProtectionPolicy.OemFamily.Generic, BackgroundProtectionPolicy.classifyOem("Google", "google"))
    }

    @Test
    fun isPhantomMonitorDisabled_respectsAndroid12Boundary() {
        assertTrue(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = null, sdkInt = 30))
        assertTrue(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = 1, sdkInt = 30))

        assertFalse(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = null, sdkInt = 31))
        assertFalse(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = -1, sdkInt = 35))
        assertFalse(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = 1, sdkInt = 36))
        assertTrue(BackgroundProtectionPolicy.isPhantomMonitorDisabled(rawGlobalValue = 0, sdkInt = 35))
    }

    @Test
    fun systemAntiKillScript_sanitizesPackageAndSetsAllRules() {
        val script = BackgroundProtectionPolicy.systemAntiKillScript("app.pi; rm -rf /")
        assertTrue(script.contains("max_phantom_processes 2147483647"))
        assertTrue(script.contains("settings_enable_monitor_phantom_procs 0"))
        assertTrue(script.contains("deviceidle whitelist +app.pirmrf"))
        assertTrue(script.contains("RUN_ANY_IN_BACKGROUND allow"))
        assertFalse(script.contains("rm -rf"))
    }

    @Test
    fun rootOomShieldScript_writesMinus1000ForUniquePositivePids() {
        val withRules = BackgroundProtectionPolicy.rootOomShieldScript(
            packageName = "app.pi",
            pids = listOf(1001, 1002, 1001, -5, 0),
            includeSystemRules = true,
        )
        assertTrue(withRules.contains("max_phantom_processes 2147483647"))
        assertTrue(withRules.contains("for p in 1001 1002;"))
        assertTrue(withRules.contains("echo -1000 > /proc/\$p/oom_score_adj"))

        val pidOnly = BackgroundProtectionPolicy.rootOomShieldScript(
            packageName = "app.pi",
            pids = listOf(2020),
            includeSystemRules = false,
        )
        assertFalse(pidOnly.contains("max_phantom_processes"))
        assertTrue(pidOnly.contains("for p in 2020;"))
        assertTrue(pidOnly.contains("echo -1000 > /proc/\$p/oom_score_adj"))
    }
}
