package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceShizukuPolicyTest {

    @Test
    fun fallbackCoordinator_entersCooldownOnFailureAndResetsCleanly() {
        val coord = DeviceShizukuPolicy.FallbackCoordinator(cooldownMs = 60_000L)
        assertFalse(coord.shouldPreferRemoteProcess(nowMs = 1_000L))
        assertNull(coord.lastBindError())
        assertEquals(DeviceShizukuPolicy.ExecutionBackend.NONE, coord.lastActiveBackend())

        coord.recordUserServiceFailure("等待 Shizuku UserService 绑定超时（3500ms）", nowMs = 10_000L)
        assertTrue(coord.shouldPreferRemoteProcess(nowMs = 10_001L))
        assertTrue(coord.shouldPreferRemoteProcess(nowMs = 69_999L))
        assertFalse(coord.shouldPreferRemoteProcess(nowMs = 70_000L))
        assertTrue(coord.lastBindError().orEmpty().contains("超时"))

        coord.recordRemoteProcessSuccess()
        assertEquals(DeviceShizukuPolicy.ExecutionBackend.REMOTE_PROCESS, coord.lastActiveBackend())

        coord.reset()
        assertFalse(coord.shouldPreferRemoteProcess(nowMs = 15_000L))
        assertNull(coord.lastBindError())
        assertEquals(DeviceShizukuPolicy.ExecutionBackend.NONE, coord.lastActiveBackend())

        coord.recordUserServiceSuccess()
        assertEquals(DeviceShizukuPolicy.ExecutionBackend.USER_SERVICE, coord.lastActiveBackend())
    }

    @Test
    fun shellQuoteAndEnvPrefix_escapeSafelyAndDropInvalidKeys() {
        assertEquals("'hello'\\''world'", DeviceShizukuPolicy.shellQuote("hello'world"))
        val cmd = DeviceShizukuPolicy.buildCommandWithEnvPrefix(
            command = "echo \$FOO",
            env = linkedMapOf(
                "FOO" to "bar'baz",
                "BAD-KEY" to "ignored",
                "1NUM" to "ignored",
                "VALID_2" to "ok",
            ),
        )
        assertTrue(cmd.startsWith("export FOO='bar'\\''baz'; export VALID_2='ok'; echo \$FOO"))
        assertFalse(cmd.contains("BAD-KEY"))
        assertFalse(cmd.contains("1NUM"))
    }

    @Test
    fun validators_rejectInjectionInputs() {
        assertTrue(DeviceShizukuPolicy.isValidPackageName("app.pi"))
        assertFalse(DeviceShizukuPolicy.isValidPackageName("app.pi; rm -rf /"))

        assertEquals("global", DeviceShizukuPolicy.normalizeSettingsNamespace(" GLOBAL "))
        assertNull(DeviceShizukuPolicy.normalizeSettingsNamespace("unknown"))

        assertEquals("allow", DeviceShizukuPolicy.normalizeAppOpsMode("ALLOW"))
        assertNull(DeviceShizukuPolicy.normalizeAppOpsMode("allow; id"))

        assertTrue(DeviceShizukuPolicy.isValidPermissionName("android.permission.DUMP"))
        assertFalse(DeviceShizukuPolicy.isValidPermissionName("android.permission.DUMP && id"))

        assertTrue(DeviceShizukuPolicy.isValidServiceName("package"))
        assertFalse(DeviceShizukuPolicy.isValidServiceName("package; whoami"))
    }

    @Test
    fun structuredCommandBuilders_quoteAllArguments() {
        assertEquals(
            "settings put 'global' 'settings_enable_monitor_phantom_procs' '0'",
            DeviceShizukuPolicy.buildSettingsCommand("put", "global", "settings_enable_monitor_phantom_procs", "0"),
        )
        assertEquals(
            "cmd appops set 'app.pi' 'RUN_ANY_IN_BACKGROUND' 'allow'",
            DeviceShizukuPolicy.buildAppOpsCommand("set", "app.pi", "RUN_ANY_IN_BACKGROUND", "allow"),
        )
        assertEquals(
            "pm grant 'app.pi' 'android.permission.DUMP'",
            DeviceShizukuPolicy.buildPermissionCommand("grant", "app.pi", "android.permission.DUMP"),
        )
        assertEquals("pm list packages -f -3", DeviceShizukuPolicy.buildPackagesCommand(includeSystem = false))
        assertEquals("pm list packages -f", DeviceShizukuPolicy.buildPackagesCommand(includeSystem = true))
    }

    @Test
    fun outputParsers_extractPackagesServicesAndSettings() {
        val pkgOut = """
            package:/data/app/~~abc/app.pi/base.apk=app.pi
            package:/system/priv-app/Settings/Settings.apk=com.android.settings
        """.trimIndent()
        val pkgs = DeviceShizukuPolicy.parsePackagesListOutput(pkgOut, filter = "app.pi", limit = 10)
        assertEquals(1, pkgs.length())
        assertEquals("app.pi", pkgs.getJSONObject(0).getString("packageName"))
        assertTrue(pkgs.getJSONObject(0).getString("apkPath").endsWith("base.apk"))

        val svcOut = """
            Found 2 services:
            0	package: [android.content.pm.IPackageManager]
            1	activity: [android.app.IActivityManager]
        """.trimIndent()
        val svcs = DeviceShizukuPolicy.parseServiceListOutput(svcOut, filter = "activity", limit = 10)
        assertEquals(1, svcs.length())
        assertEquals("activity", svcs.getJSONObject(0).getString("name"))
        assertEquals("android.app.IActivityManager", svcs.getJSONObject(0).getString("interface"))

        val settingsOut = "adb_enabled=1\nsettings_enable_monitor_phantom_procs=0\n"
        val entries = DeviceShizukuPolicy.parseSettingsListOutput(settingsOut, filter = "phantom", limit = 10)
        assertEquals(1, entries.length())
        assertEquals("settings_enable_monitor_phantom_procs", entries.getJSONObject(0).getString("key"))
        assertEquals("0", entries.getJSONObject(0).getString("value"))
    }

    @Test
    fun formatHardeningFailureDetail_surfacesActionableMessage() {
        assertEquals(
            "Shizuku 不可用",
            DeviceShizukuPolicy.formatHardeningFailureDetail(-1, "ignored", "Shizuku 不可用"),
        )
        assertTrue(
            DeviceShizukuPolicy.formatHardeningFailureDetail(1, "Permission denied\nmore", null)
                .contains("Permission denied"),
        )
        assertTrue(
            DeviceShizukuPolicy.formatHardeningFailureDetail(null, null, null)
                .contains("退出码 -1"),
        )
    }
}
