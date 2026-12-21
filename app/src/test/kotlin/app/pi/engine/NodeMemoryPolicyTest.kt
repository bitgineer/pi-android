package app.pi.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeMemoryPolicyTest {

    @Test
    fun computeMaxOldSpaceMb_scalesAndClampsAcrossDeviceRamTiers() {
        assertEquals(NodeMemoryPolicy.FALLBACK_OLD_SPACE_MB, NodeMemoryPolicy.computeMaxOldSpaceMb(-1L))
        assertEquals(NodeMemoryPolicy.FALLBACK_OLD_SPACE_MB, NodeMemoryPolicy.computeMaxOldSpaceMb(0L))
        assertEquals(512, NodeMemoryPolicy.computeMaxOldSpaceMb(4_096L))
        assertEquals(960, NodeMemoryPolicy.computeMaxOldSpaceMb(8_192L))
        assertEquals(1472, NodeMemoryPolicy.computeMaxOldSpaceMb(12_288L))
        assertEquals(1536, NodeMemoryPolicy.computeMaxOldSpaceMb(16_384L))
        assertEquals(1536, NodeMemoryPolicy.computeMaxOldSpaceMb(24_576L))
    }

    @Test
    fun nodeV8Flags_andSdkHostLaunchOrdering() {
        val flags = NodeMemoryPolicy.nodeV8Flags(12_288L)
        assertEquals(listOf("--max-old-space-size=1472", "--max-semi-space-size=16"), flags)

        val argv = SdkHostLaunch.argv(
            cwd = "/home/pi",
            agentDir = "/home/pi/.pi/agent",
            node = "/data/user/0/app.pi/files/tmx/usr/bin/node",
            entry = "/data/user/0/app.pi/files/tmx/opt/pi/sdk-host/host.bundle.mjs",
            nodeFlags = flags,
        )
        assertEquals("/data/user/0/app.pi/files/tmx/usr/bin/node", argv[0])
        assertEquals("--max-old-space-size=1472", argv[1])
        assertEquals("--max-semi-space-size=16", argv[2])
        assertEquals("/data/user/0/app.pi/files/tmx/opt/pi/sdk-host/host.bundle.mjs", argv[3])
    }

    @Test
    fun runtimeEnv_boundsLibuvThreadPool() {
        val env = NodeMemoryPolicy.runtimeEnv()
        assertEquals("4", env["UV_THREADPOOL_SIZE"])
        assertEquals("1", env["NODE_NO_WARNINGS"])
        assertTrue(env.size == 2)
    }
}
