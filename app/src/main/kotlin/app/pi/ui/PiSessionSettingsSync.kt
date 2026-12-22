package app.pi.ui

import app.pi.concurrency.runSuspendCatching

import android.app.Application
import androidx.lifecycle.viewModelScope
import app.pi.engine.EngineFailureClassify
import app.pi.engine.PiEngineHost
import app.pi.engine.PiEngineSession
import app.pi.i18n.AppLanguage
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.packages.PiResourceCatalog
import app.pi.runtime.GuestEngine
import app.pi.runtime.RuntimeChoice
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.RuntimeSelection
import app.pi.runtime.termux.GuestSystem
import app.pi.session.ResumeTarget
import app.pi.settings.PiSettingsFileStore
import app.pi.settings.readBoolean
import app.pi.settings.readString
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.PiThemeLoader
import app.pi.ui.theme.PiThemeScope
import app.pi.ui.theme.PiTypographyProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Seed the app-side preferences and palette before the engine is up.
 */
internal fun PiSessionViewModel.startUiPreferencesImpl(systemDark: Boolean) {
    lastSystemDark = systemDark
    refreshPrefs()
    refreshTheme(systemDark)
}

/** Re-read pi's theme selection and re-resolve the palette (dual-system aware). */
internal fun PiSessionViewModel.refreshThemeImpl(systemDark: Boolean = lastSystemDark) {
    lastSystemDark = systemDark
    viewModelScope.launch {
        val configured = configuredThemePaths()
        val setting = runSuspendCatching { settingsStore.readString("theme") }.getOrNull()
        val activeLayout = host.paths().layout()
        val packageThemes: List<PiThemeEntry> = if (session?.state?.value == PiEngineSession.EngineState.Ready) {
            val loaded = withTimeoutOrNull(400) {
                runSuspendCatching { extensionsAccess()?.resources?.loaded() }.getOrNull()
            }
            val rawThemes = when (loaded) {
                is PiResourceCatalog.Parsed.Ok -> loaded.value.themes
                else -> emptyList()
            }
            rawThemes.mapNotNull { t ->
                val name = t.name?.trim()?.takeIf { it.isNotEmpty() && !it.contains('/') } ?: return@mapNotNull null
                val guestPath = t.path?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val hostFile = if (guestPath.startsWith("/")) {
                    activeLayout.guestToHost(guestPath)
                } else {
                    File(defaultWorkspace(), guestPath)
                } ?: return@mapNotNull null
                if (!hostFile.isFile) return@mapNotNull null
                PiThemeEntry(name = name, path = hostFile.absolutePath, scope = PiThemeScope.Package)
            }
        } else {
            emptyList()
        }
        val resolved = withContext(Dispatchers.IO) {
            PiThemeLoader.load(
                agentDir = activeLayout.hostAgentDir,
                workspace = defaultWorkspace(),
                configured = configured,
                setting = setting,
                systemDark = systemDark,
                extraThemes = packageThemes,
            )
        }
        val entries = withContext(Dispatchers.IO) {
            runSuspendCatching {
                PiThemeLoader.discover(activeLayout.hostAgentDir, defaultWorkspace(), configured, packageThemes)
            }.getOrDefault(emptyList())
        }
        _theme.value = resolved
        _themeEntries.value = entries
    }
}

/** The `themes` setting, verbatim; used for discovery and for name lookup. */
private fun PiSessionViewModel.configuredThemePaths(): List<String> =
    runSuspendCatching {
        (settingsStore.read("themes") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
            .orEmpty()
    }.getOrDefault(emptyList())

internal fun PiSessionViewModel.refreshPrefsImpl() {
    viewModelScope.launch {
        val prefs = withContext(Dispatchers.IO) { readPrefs() }
        _state.update { s -> s.copy(prefs = prefs) }
    }
}

internal fun PiSessionViewModel.readPrefs(): UiPrefs {
    fun string(key: String, fallback: String): String =
        settingsStore.readString(key)?.takeIf { it.isNotBlank() } ?: fallback

    fun bool(key: String, fallback: Boolean): Boolean =
        settingsStore.readBoolean(key) ?: fallback

    fun raw(key: String): String? =
        (settingsStore.read(key) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

    val langWire = raw(PiLocale.SETTING_KEY)
    if (langWire != null) {
        val targetLang = AppLanguage.fromWire(langWire)
        if (targetLang != PiLocale.language) {
            PiLocale.setLanguage(getApplication<Application>(), targetLang)
        }
    }

    val textSizeSp = PiTypographyProfile.textSizeOf(raw("app.appearance.fontSize"))
    val density = PiTypographyProfile.densityOf(raw("app.appearance.typography"))

    return UiPrefs(
        typographyProfile = PiTypographyProfile.build(
            textSizeSp = textSizeSp,
            density = density,
            proseFont = string("app.appearance.proseFont", PiTypographyProfile.FONT_SANS),
            codeFont = string("app.appearance.codeFont", PiTypographyProfile.CODE_JETBRAINS),
            codeLigatures = bool("app.appearance.codeLigatures", true),
        ),
        showTimestamps = bool("app.appearance.showTimestamps", false),
        thinkingCollapsedByDefault = bool("app.appearance.thinkingCollapsedByDefault", true),
        expandToolsByDefault = bool("app.tools.expandByDefault", false),
        toolDisplayMode = app.pi.ui.chat.activity.ActivityDisplayMode.normalize(
            raw(app.pi.ui.chat.activity.ActivityDisplayMode.SETTING_KEY),
        ),
        hideThinkingBlock = bool("hideThinkingBlock", false),
        showCompactionCostNotices = bool("notices.compactionCosts", bool("showCacheMissNotices", false)),
    )
}

internal fun PiSessionViewModel.onSettingWrittenImpl(key: String) {
    if (key == PiLocale.SETTING_KEY) {
        val lang = AppLanguage.fromWire(settingsStore.readString(key))
        PiLocale.setLanguage(getApplication<Application>(), lang)
        app.pi.service.PiEngineService.refreshLocale()
        refreshCommands()
        return
    }
    val inProject = (settingsStore as? PiSettingsFileStore)?.isOverriddenInProject(key) == true
    val isCleared = settingsStore.read(key) == null
    if (key == "theme") {
        refreshTheme()
        syncEngineSetting(key, forceReload = inProject || isCleared)
        return
    }
    var syncedViaDirectRpc = false
    if (!inProject && !isCleared) {
        when (key) {
            "steeringMode" -> queueModeOf(settingsStore.readString(key))?.let {
                setSteeringMode(it)
                syncedViaDirectRpc = true
            }
            "followUpMode" -> queueModeOf(settingsStore.readString(key))?.let {
                setFollowUpMode(it)
                syncedViaDirectRpc = true
            }
            "compaction.enabled" -> settingsStore.readBoolean(key)?.let {
                setAutoCompaction(it)
                syncedViaDirectRpc = true
            }
            "retry.enabled" -> settingsStore.readBoolean(key)?.let {
                setAutoRetry(it)
                syncedViaDirectRpc = true
            }
            "cacheWarming" -> settingsStore.readString(key)?.let { mode ->
                val adv = session?.advanced ?: return@let
                syncedViaDirectRpc = true
                viewModelScope.launch {
                    runSuspendCatching { adv.setCacheMode(mode) }
                    invalidateSettingsCache()
                }
            }
        }
    }
    if (key == "markdown.mermaid") {
        app.pi.ui.render.PiMermaidModeSource.invalidate()
    }
    if (key == "markdown.showLinkUrls") {
        app.pi.ui.render.PiMarkdownLinkUrlSource.invalidate()
    }
    if (
        key == "hideThinkingBlock" ||
        key == "markdown.mermaid" ||
        key == "markdown.showLinkUrls" ||
        key.startsWith("app.appearance.") ||
        key.startsWith("app.tools.") ||
        key.startsWith("notices.") ||
        key == "themes"
    ) {
        refreshPrefs()
        if (key == "themes") refreshTheme()
    }
    if (key == "enableSkillCommands") {
        refreshCommands()
    }
    if (!syncedViaDirectRpc && !key.startsWith("app.")) {
        syncEngineSetting(key, forceReload = inProject || isCleared)
    }
}

private fun PiSessionViewModel.syncEngineSetting(key: String? = null, forceReload: Boolean = false) {
    val c = session?.commands ?: return
    val sdkCall = if (forceReload) null else key?.let { sdkSetterFor(it) }
    viewModelScope.launch {
        if (sdkCall != null) {
            val (method, params) = sdkCall
            val ok = runSuspendCatching { c.settingsSet(method, params) }.isSuccess
            if (ok) {
                invalidateSettingsCache()
                return@launch
            }
        }
        runSuspendCatching { c.settingsReload() }
        invalidateSettingsCache()
    }
}

private fun PiSessionViewModel.sdkSetterFor(key: String): Pair<String, List<JsonElement>>? {
    val raw = settingsStore.read(key) ?: return null
    return when (key) {
        "theme" -> (raw as? JsonPrimitive)?.content?.let { "setTheme" to listOf(JsonPrimitive(it)) }
        "defaultThinkingLevel" -> (raw as? JsonPrimitive)?.content?.let { "setDefaultThinkingLevel" to listOf(JsonPrimitive(it)) }
        "treeFilterMode" -> (raw as? JsonPrimitive)?.content?.let { "setTreeFilterMode" to listOf(JsonPrimitive(it)) }
        "transport" -> (raw as? JsonPrimitive)?.content?.let { "setTransport" to listOf(JsonPrimitive(it)) }
        "httpIdleTimeoutMs" -> {
            val text = (raw as? JsonPrimitive)?.content?.trim()
            val ms = when {
                text == null -> null
                text.equals("disabled", ignoreCase = true) -> 0
                else -> text.toIntOrNull()
            }
            ms?.let { "setHttpIdleTimeoutMs" to listOf(JsonPrimitive(it)) }
        }
        "warnings.anthropicExtraUsage" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { enabled ->
            val current = (settingsStore.read("warnings") as? kotlinx.serialization.json.JsonObject)?.toMutableMap()
                ?: mutableMapOf()
            current["anthropicExtraUsage"] = JsonPrimitive(enabled)
            "setWarnings" to listOf(kotlinx.serialization.json.JsonObject(current))
        }
        "cacheWarming" -> (raw as? JsonPrimitive)?.content?.let { "setCacheWarmingMode" to listOf(JsonPrimitive(it)) }
        "notices.cacheMisses" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setNotice" to listOf(JsonPrimitive("cacheMisses"), JsonPrimitive(it)) }
        "notices.cacheWarming" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setNotice" to listOf(JsonPrimitive("cacheWarming"), JsonPrimitive(it)) }
        "notices.compactionCosts" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setNotice" to listOf(JsonPrimitive("compactionCosts"), JsonPrimitive(it)) }
        "notices.reasoningDrops" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setNotice" to listOf(JsonPrimitive("reasoningDrops"), JsonPrimitive(it)) }
        "hideThinkingBlock" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setHideThinkingBlock" to listOf(JsonPrimitive(it)) }
        "enableSkillCommands" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setEnableSkillCommands" to listOf(JsonPrimitive(it)) }
        "images.autoResize" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setImageAutoResize" to listOf(JsonPrimitive(it)) }
        "images.blockImages" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setBlockImages" to listOf(JsonPrimitive(it)) }
        "enableAnalytics" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setEnableAnalytics" to listOf(JsonPrimitive(it)) }
        "defaultProjectTrust" -> (raw as? JsonPrimitive)?.content?.let { "setDefaultProjectTrust" to listOf(JsonPrimitive(it)) }
        "shellPath" -> (raw as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { "setShellPath" to listOf(JsonPrimitive(it)) }
        "shellCommandPrefix" -> (raw as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { "setShellCommandPrefix" to listOf(JsonPrimitive(it)) }
        "enabledModels" -> (raw as? JsonArray)?.let { arr -> "setEnabledModels" to listOf(arr) }
        "markdown.mermaid" -> (raw as? JsonPrimitive)?.content?.let { "setMermaidRenderingMode" to listOf(JsonPrimitive(it)) }
        "markdown.showLinkUrls" -> (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { "setShowLinkUrls" to listOf(JsonPrimitive(it)) }
        "npmCommand" -> (raw as? JsonArray)?.let { arr -> "setNpmCommand" to listOf(arr) }
        else -> null
    }
}

/** Currently running Ubuntu container engine, or null when stopped or running Termux Native. */
internal fun PiSessionViewModel.activeRuntimeEngineImpl(): GuestEngine? = host.activeEngine

/** Current engine session state, or null when stopped. */
internal fun PiSessionViewModel.liveEngineStateImpl(): PiEngineSession.EngineState? = session?.state?.value

/** Non-destructive payload repair (re-extracts built-in payloads without wiping user installs). */
internal fun PiSessionViewModel.repairRuntimeImpl() = boot(rebuild = false, forceRepair = true)

/**
 * Direct, probe-free, atomic Ubuntu container runtime switch.
 *
 * 1. Immediately verifies local prerequisites (binaries / Root for Chroot) without any 60-second probe gate.
 * 2. Refuses cleanly if an AI turn is currently running (never kills an active turn).
 * 3. Boots the real `sdk-host` on [engine] with `awaitHandshake = true` BEFORE committing
 *    [RuntimePreferences.selectedEngine].
 * 4. If handshake fails, leaves the previous working engine untouched on disk, restores the
 *    previous engine cleanly, and reports the exact real error.
 */
internal fun PiSessionViewModel.selectRuntimeEngineImpl(engine: GuestEngine) {
    val context = getApplication<Application>()
    val prefs = RuntimePreferences.get(context)
    if (prefs.selectedSystem != GuestSystem.Ubuntu) return

    val selection = RuntimeSelection.of(context, host.paths())
    val previousEngine = prefs.selectedEngine
    val engineLabel = RuntimeChoice.displayName(engine)

    if (engine == previousEngine && host.activeEngine == engine && session != null) {
        notifyUser(tr("当前已运行在 $engineLabel。", "Already running on $engineLabel."))
        return
    }
    if (host.turnRunning) {
        notifyUser(
            tr("当前有回合正在运行，请等待结束后再切换容器引擎。", "A turn is currently running; wait for it to finish before switching container engine."),
            warning = true,
        )
        return
    }

    val generation = ++runtimeSwitchGeneration
    runtimeSwitchJob?.cancel()
    runtimeSwitchJob = viewModelScope.launch {
        _runtimeSwitch.value = RuntimeSwitchState(
            inFlight = true,
            label = tr("正在切换到 $engineLabel…", "Switching to $engineLabel…"),
            targetEngine = engine,
        )
        val avail = withContext(Dispatchers.IO) {
            selection.availability(engine, forceRefreshRoot = engine == GuestEngine.Chroot)
        }
        if (generation != runtimeSwitchGeneration) return@launch
        if (!avail.available) {
            _runtimeSwitch.value = RuntimeSwitchState()
            val detail = avail.detail?.takeIf { it.isNotBlank() }
                ?: tr("缺少必要组件或权限。", "Missing required components or permissions.")
            notifyUser(
                tr("无法切换到 $engineLabel：$detail", "Cannot switch to $engineLabel: $detail"),
                warning = true,
            )
            return@launch
        }

        val resume = resumeTarget()
        val launch = when (resume) {
            is ResumeTarget.ById -> launchOptions(continueSessionId = resume.id)
            is ResumeTarget.ByPath -> launchOptions(resumeSessionPath = resume.guestPath)
            ResumeTarget.None -> launchOptions()
        }
        val hadRunningEngine = session != null

        engineTransition = true
        val outcome = try {
            detachCurrentEngine()
            host.boot(
                workspaceProvider = ::defaultWorkspace,
                launch = launch,
                targetSystem = GuestSystem.Ubuntu,
                targetEngineOverride = engine,
                awaitHandshake = true,
            )
        } finally {
            engineTransition = false
        }

        if (generation != runtimeSwitchGeneration) return@launch

        when (outcome) {
            is PiEngineHost.Boot.Ready -> {
                selection.setSelectedEngine(engine)
                attach(outcome.session)
                _runtimeSwitch.value = RuntimeSwitchState()
                notifyUser(tr("已切换到 $engineLabel。", "Switched to $engineLabel."))
            }
            is PiEngineHost.Boot.Failed -> {
                val reason = outcome.detail?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(140)
                    ?: outcome.message
                var restoredOk = false
                if (hadRunningEngine) {
                    val rollbackEngine = if (previousEngine != engine) previousEngine else GuestEngine.Proot
                    _runtimeSwitch.value = RuntimeSwitchState(
                        inFlight = true,
                        label = tr("正在恢复 ${RuntimeChoice.displayName(rollbackEngine)}…", "Restoring ${RuntimeChoice.displayName(rollbackEngine)}…"),
                        targetEngine = rollbackEngine,
                    )
                    engineTransition = true
                    val restored = try {
                        host.boot(
                            workspaceProvider = ::defaultWorkspace,
                            launch = launch,
                            targetSystem = GuestSystem.Ubuntu,
                            targetEngineOverride = rollbackEngine,
                            awaitHandshake = true,
                        )
                    } finally {
                        engineTransition = false
                    }
                    if (generation != runtimeSwitchGeneration) return@launch
                    when (restored) {
                        is PiEngineHost.Boot.Ready -> {
                            attach(restored.session)
                            restoredOk = true
                        }
                        is PiEngineHost.Boot.Failed -> {
                            val fallback = withContext(Dispatchers.IO) { computeFallbackOption(restored.system) }
                            _state.update { s ->
                                s.copy(
                                    boot = Boot.Failed(
                                        failure = EngineFailureClassify.provisioning(
                                            system = restored.system,
                                            message = restored.message,
                                            detail = restored.detail,
                                            cause = restored.cause,
                                        ),
                                        fallback = fallback,
                                    ),
                                )
                            }
                            syncEngineService(engineAttached = false, bootInProgress = false)
                            reportWakeLockNeed()
                        }
                        else -> {
                            syncEngineService(engineAttached = false, bootInProgress = false)
                            reportWakeLockNeed()
                        }
                    }
                }
                _runtimeSwitch.value = RuntimeSwitchState()
                notifyUser(
                    if (restoredOk || !hadRunningEngine) {
                        tr(
                            "切换 $engineLabel 失败（已保持 ${RuntimeChoice.displayName(previousEngine)}）：$reason",
                            "Failed to switch to $engineLabel (kept ${RuntimeChoice.displayName(previousEngine)}): $reason",
                        )
                    } else {
                        tr(
                            "切换 $engineLabel 失败，且恢复 ${RuntimeChoice.displayName(previousEngine)} 也失败：$reason",
                            "Failed to switch to $engineLabel and restoring ${RuntimeChoice.displayName(previousEngine)} also failed: $reason",
                        )
                    },
                    warning = true,
                )
            }
            else -> {
                _runtimeSwitch.value = RuntimeSwitchState()
            }
        }
    }
}

internal fun PiSessionViewModel.invalidateSettingsCacheImpl() {
    (settingsStore as? PiSettingsFileStore)?.invalidate()
}
