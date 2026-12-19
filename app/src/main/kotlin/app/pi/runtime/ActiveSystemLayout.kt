package app.pi.runtime

import android.content.Context
import app.pi.engine.PiEngineHost
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxEnvironment
import app.pi.runtime.termux.TermuxPaths
import app.pi.runtime.termux.TermuxProvisioner
import java.io.File

/**
 * Polymorphic layout and execution strategy for the active guest system.
 *
 * [PiPaths.layout] / [PiPaths.layoutFor] is the single factory that selects either
 * [UbuntuSystemLayout] or [TermuxSystemLayout]. Every downstream caller (`PiPaths`,
 * `AgentLayout`, `DeviceBridgeController`, `PtyLauncher`, `GuestCommand`, `PiEngineHost`,
 * `PiMentionSource`, `PiSessionWorkspaces`, `PiThemeLoader`, `ProjectScreen`) delegates
 * through this interface instead of branching on [GuestSystem] or hardcoding Ubuntu paths.
 */
sealed interface ActiveSystemLayout {
    val system: GuestSystem
    val paths: PiPaths

    val hostHome: File
    val hostAgentDir: File
    val hostProjectsRoot: File
    val hostBridgeFile: File
    val hostEngineDir: File
    val hostFdFile: File
    val hostMediaDir: File
    val hostCliBinDir: File

    /** Root directory shown as the system root in the file browser (`rootfs` vs `<files>/tmx`). */
    val fileBrowserRoot: File

    val guestHome: String
    val guestAgentDir: String
    val guestProjectsRoot: String
    val guestBridgeFile: String
    val guestEngineCli: String
    val guestNode: String
    val guestFd: String
    val guestPiDir: String
    val guestSdkHostEntry: String
    val guestNodeCompileCache: String
    val guestMediaDir: String
    val guestPimediaScript: String get() = "$guestMediaDir/pimedia.mjs"

    fun hostToGuest(hostFile: File): String

    /**
     * Map an absolute guest path back to its host [File], or `null` if it cannot be resolved.
     * Used by theme loaders, resource editors, and file jump helpers.
     */
    fun guestToHost(guestPath: String): File?

    /**
     * Whether switching to [hostWorkspace] requires an extra container bind mount (`-b`) and
     * therefore an engine restart. Always `false` on Termux (native Android filesystem), and
     * delegated to [GuestWorkspacePath.needsBind] on Ubuntu.
     */
    fun needsBindForWorkspace(hostWorkspace: File, guestWorkspace: String): Boolean

    fun isRuntimeReady(): Boolean
    fun isEngineInstalled(): Boolean
    fun isStampCurrent(revision: String): Boolean
    fun bridgeTokenFiles(): List<File>

    /** Quick-jump locations shown in the file browser sheet for this system. */
    fun quickJumpLocations(): List<QuickJumpLocation>

    fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan

    /**
     * Returns a direct native [NativeCommandPlan] when the active system executes
     * guest shell commands directly (Termux), or `null` when commands run inside
     * the Ubuntu container via [RuntimeSelection].
     */
    fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File? = null,
    ): NativeCommandPlan?

    data class NativeCommandPlan(
        val argv: List<String>,
        val builder: ProcessBuilder,
    )

    enum class QuickJumpKind { Root, Home, AgentConfig, Temp }

    data class QuickJumpLocation(
        val kind: QuickJumpKind,
        /** Relative path inside [fileBrowserRoot] (starting with `/`) passed to `onJumpContainer`. */
        val browserPath: String,
        /** Concise subtitle shown in the sheet (e.g. `/root`, `~/.pi/agent`, `$PREFIX`). */
        val subtitle: String,
    )
}

internal class UbuntuSystemLayout(
    override val paths: PiPaths,
) : ActiveSystemLayout {
    override val system: GuestSystem = GuestSystem.Ubuntu

    override val hostHome: File get() = File(paths.rootfs, "root")
    override val hostAgentDir: File get() = paths.ubuntuAgentDir
    override val hostProjectsRoot: File get() = paths.ubuntuProjectsRoot
    override val hostBridgeFile: File get() = File(paths.rootfs, "root/.pi/device-bridge.json")
    override val hostEngineDir: File get() = File(paths.rootfs, "opt/pi/node_modules/@earendil-works/pi-coding-agent")
    override val hostFdFile: File get() = File(paths.rootfs, "usr/local/bin/fd")
    override val hostMediaDir: File get() = File(paths.rootfs, "opt/pi/media")
    override val hostCliBinDir: File get() = File(paths.rootfs, "usr/local/bin")
    override val fileBrowserRoot: File get() = paths.rootfs

    override val guestHome: String = "/root"
    override val guestAgentDir: String = "/root/.pi/agent"
    override val guestProjectsRoot: String = GuestWorkspacePath.PROJECTS_ROOT_GUEST
    override val guestBridgeFile: String = "/root/.pi/device-bridge.json"
    override val guestEngineCli: String = "${PiEngineHost.ENGINE_GUEST_ROOT}/node_modules/${PiEngineHost.PI_PACKAGE}/dist/cli.js"
    override val guestNode: String = "/opt/node/bin/node"
    override val guestFd: String = "/usr/local/bin/fd"
    override val guestPiDir: String = "/opt/pi/node_modules/@earendil-works/pi-coding-agent"
    override val guestSdkHostEntry: String = "/opt/pi/sdk-host/host.bundle.mjs"
    override val guestNodeCompileCache: String = "/tmp/pi-node-compile-cache"
    override val guestMediaDir: String = "/opt/pi/media"

    override fun hostToGuest(hostFile: File): String =
        GuestWorkspacePath.hostToGuest(paths.rootfs, hostFile)

    override fun guestToHost(guestPath: String): File? {
        val clean = guestPath.trim()
        if (clean.isEmpty()) return null
        if (clean == "~") return hostHome
        if (clean.startsWith("~/")) return File(hostHome, clean.removePrefix("~/"))
        if (clean.startsWith("/storage/emulated/0/") || clean == "/storage/emulated/0") return File(clean)
        if (clean == "/sdcard" || clean.startsWith("/sdcard/")) return File(clean)
        if (clean.startsWith("/")) return File(paths.rootfs, clean.removePrefix("/"))
        return null
    }

    override fun needsBindForWorkspace(hostWorkspace: File, guestWorkspace: String): Boolean =
        GuestWorkspacePath.needsBind(paths.rootfs, hostWorkspace, guestWorkspace)

    override fun isRuntimeReady(): Boolean =
        paths.rootfs.isDirectory && paths.prootBinary().isFile && paths.prootLoader().isFile

    override fun isEngineInstalled(): Boolean =
        File(paths.rootfs, guestEngineCli.removePrefix("/")).isFile

    override fun isStampCurrent(revision: String): Boolean =
        paths.rootfs.isDirectory && paths.stampRevision() == revision

    override fun bridgeTokenFiles(): List<File> {
        if (!paths.rootfs.isDirectory) return emptyList()
        return listOf(
            File(paths.rootfs, "root/.pi/device-bridge.json"),
            File(paths.ubuntuAgentDir, "device-bridge.json"),
        )
    }

    override fun quickJumpLocations(): List<ActiveSystemLayout.QuickJumpLocation> = listOf(
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Root, "/", "/"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Home, "/root", "/root"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.AgentConfig, "/root/.pi/agent", "~/.pi/agent"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Temp, "/tmp", "/tmp"),
    )

    override fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan = PtyLauncher.prepareUbuntuDirectPty(
        context = context,
        paths = paths,
        guestCwdOverride = guestCwdOverride,
        command = command,
        allowProroot = allowProroot,
    )

    override fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File?,
    ): ActiveSystemLayout.NativeCommandPlan? = null
}

internal class TermuxSystemLayout(
    override val paths: PiPaths,
) : ActiveSystemLayout {
    val termux: TermuxPaths get() = paths.termux

    override val system: GuestSystem = GuestSystem.Termux

    override val hostHome: File get() = termux.home
    override val hostAgentDir: File get() = termux.agentDir
    override val hostProjectsRoot: File get() = termux.projectsRoot
    override val hostBridgeFile: File get() = termux.bridgeFile
    override val hostEngineDir: File get() = termux.piEngineDir
    override val hostFdFile: File get() = File(termux.bin, "fd")
    override val hostMediaDir: File get() = File(termux.prefix, "opt/pi/media")
    override val hostCliBinDir: File get() = termux.bin
    override val fileBrowserRoot: File get() = termux.root

    override val guestHome: String get() = termux.canonicalHomePath()
    override val guestAgentDir: String get() = termux.canonicalAgentDirPath()
    override val guestProjectsRoot: String get() = termux.canonicalProjectsRootPath()
    override val guestBridgeFile: String get() = termux.canonicalBridgeFilePath()
    override val guestEngineCli: String
        get() = if (File(termux.piEngineDir, "dist/bundle/cli.js").isFile) {
            "${termux.canonicalPiDirPath()}/dist/bundle/cli.js"
        } else {
            "${termux.canonicalPiDirPath()}/dist/cli.js"
        }
    override val guestNode: String get() = termux.canonicalNodePath()
    override val guestFd: String get() = "${termux.canonicalPrefixPath()}/bin/fd"
    override val guestPiDir: String get() = termux.canonicalPiDirPath()
    override val guestSdkHostEntry: String get() = termux.canonicalSdkHostEntryPath()
    override val guestNodeCompileCache: String get() = "${termux.canonicalPrefixPath()}/tmp/pi-node-compile-cache"
    override val guestMediaDir: String get() = "${termux.canonicalPrefixPath()}/opt/pi/media"

    override fun hostToGuest(hostFile: File): String =
        TermuxPaths.normalizeAndroidDataPath(hostFile.absolutePath)

    override fun guestToHost(guestPath: String): File? {
        val clean = guestPath.trim()
        if (clean.isEmpty()) return null
        if (clean == "~") return hostHome
        if (clean.startsWith("~/")) return File(hostHome, clean.removePrefix("~/"))
        if (clean.startsWith("/")) return File(clean)
        return null
    }

    /** Native Bionic processes access every host directory directly — never needs a container bind. */
    override fun needsBindForWorkspace(hostWorkspace: File, guestWorkspace: String): Boolean = false

    override fun isRuntimeReady(): Boolean =
        TermuxProvisioner.isReady(termux)

    override fun isEngineInstalled(): Boolean =
        File(termux.piEngineDir, "dist/bundle/cli.js").isFile ||
            File(termux.piEngineDir, "dist/cli.js").isFile

    override fun isStampCurrent(revision: String): Boolean =
        TermuxProvisioner.isReady(termux)

    override fun bridgeTokenFiles(): List<File> {
        if (!termux.root.isDirectory && paths.activeSystem != GuestSystem.Termux) return emptyList()
        return listOf(
            termux.bridgeFile,
            File(termux.agentDir, "device-bridge.json"),
        )
    }

    override fun quickJumpLocations(): List<ActiveSystemLayout.QuickJumpLocation> = listOf(
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Root, "/usr", "\$PREFIX"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Home, "/home", "~/ (tmx/home)"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.AgentConfig, "/home/.pi/agent", "~/.pi/agent"),
        ActiveSystemLayout.QuickJumpLocation(ActiveSystemLayout.QuickJumpKind.Temp, "/usr/tmp", "\$PREFIX/tmp"),
    )

    override fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan = PtyLauncher.prepareTermuxDirectPty(
        context = context,
        paths = paths,
        guestCwdOverride = guestCwdOverride,
        command = command,
    )

    override fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File?,
    ): ActiveSystemLayout.NativeCommandPlan {
        val argv = TermuxEnvironment.buildShellCommand(termux, guestCommand)
        val workDir = File(cwd).takeIf { it.isDirectory }
            ?: fallbackWorkDir?.apply { mkdirs() }
            ?: termux.home.apply { mkdirs() }
        val builder = TermuxEnvironment.configureProcessBuilder(
            ProcessBuilder(argv),
            paths = termux,
            cwd = workDir,
            extraEnv = extraEnv,
        )
        return ActiveSystemLayout.NativeCommandPlan(argv = argv, builder = builder)
    }
}
