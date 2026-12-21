#!/usr/bin/env node
/**
 * Static & architectural guard for Pi Android cold-startup speed invariants.
 *
 * Prevents regressions in the startup chain from tapping the App icon to AI ready:
 *  1. controller.mjs: lazy http-dispatcher (only when custom httpProxy / httpIdleTimeoutMs).
 *  2. controller.mjs: session.open embeds initial `state` (`snapshotOf(this)`).
 *  3. PiEngineHost.kt: `.scandir-fix.stamp` fast-path + parallel pre-spawn + `planDirect` (no `/bin/bash -c`).
 *  4. DeviceBridgeController.kt: `.pi-android-apk-stamp` fast-path + `usableCapabilities` snapshot in `device-bridge.json`.
 *  5. PiSessionViewModel.kt: zero-RTT `stateStore` attach, deduplicated `refreshStats()`, staggered background tasks, `bootInFlight` guard.
 *  6. MainActivity.kt: early `session.boot()` in `onCreate()` before `setContent {}`.
 *  7. sdk-host: `host.bundle.mjs` single-file bundle exists, `main.mjs` embeds hello in `host.ready` + preloads SDK + updates `PWD`, `PiEngineSession.kt` consumes `readyHello`.
 */
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const repo = resolve(fileURLToPath(new URL("..", import.meta.url)));
const failures = [];

function check(name, ok, detail) {
  if (!ok) failures.push(`${name}: ${detail}`);
}

// 1 & 2: controller.mjs
const controller = readFileSync(join(repo, "app/src/main/assets/guest/sdk-host/controller.mjs"), "utf8");
check(
  "controller.mjs lazy http-dispatcher",
  controller.includes("hasCustomHttp") &&
    controller.includes("if (hasCustomHttp)") &&
    !/this\.pushState\("extensions"\);\s*setImmediate\(\(\)\s*=>\s*void\s+this\.ensureHttpSettings\(\)\)/.test(controller),
  "ensureHttpSettings() must only run on startup when custom httpProxy or httpIdleTimeoutMs is configured",
);
check(
  "controller.mjs session.open embedded state",
  controller.includes("const initialState = snapshotOf(this)") &&
    /state:\s*initialState/.test(controller),
  "session.open response must embed initial state snapshot",
);

// 3: PiEngineHost.kt
const hostKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/engine/PiEngineHost.kt"), "utf8");
check(
  "PiEngineHost.kt .scandir-fix.stamp fast-path",
  hostKt.includes(".scandir-fix.stamp") && hostKt.includes("apkStamp()"),
  "installScandirFix must preserve .scandir-fix.stamp fast-path",
);
check(
  "PiEngineHost.kt direct node exec & parallel pre-spawn",
  hostKt.includes("selection.planDirect(") && hostKt.includes("async(Dispatchers.IO)"),
  "PiEngineHost must parallelize pre-spawn IO and use planDirect() without /bin/bash -c",
);

// 4: DeviceBridgeController.kt
const bridgeKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/DeviceBridgeController.kt"), "utf8");
check(
  "DeviceBridgeController.kt zero disk extension copy & usableCapabilities snapshot",
  !bridgeKt.includes("installExtensionAssets") && bridgeKt.includes("usableCapabilities"),
  "DeviceBridgeController must not copy extensions to disk and must write usableCapabilities into device-bridge.json",
);

// 5: PiSessionViewModel.kt + PiSessionEngineOps.kt
const vmKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/PiSessionViewModel.kt"), "utf8");
const engineOpsKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/PiSessionEngineOps.kt"), "utf8");
const vmAndEngineKt = vmKt + "\n" + engineOpsKt;
check(
  "PiSessionEngineOps.kt deduplicated startup refreshStats",
  /wasEngineState != PiEngineSession\.EngineState\.Busy &&\s+_state\.value\.stats == null/.test(vmAndEngineKt),
  "attach() must only call refreshStats() when _state.value.stats == null",
);
check(
  "PiSessionEngineOps.kt staggered startup background tasks",
  /delay\(400\)[\s\S]{0,120}refreshTrustPrompt\(\)[\s\S]{0,120}delay\(800\)[\s\S]{0,160}refreshSessions\(\)/.test(vmAndEngineKt),
  "attach() must keep staggered delays before refreshTrustPrompt() and background refreshSessions()",
);
check(
  "PiSessionViewModel / PiSessionEngineOps zero-RTT stateStore attach & bootInFlight guard",
  vmAndEngineKt.includes("val initialHostState = engine.commands.stateStore.state.value") &&
    /(private|internal) var bootInFlight: Boolean = false/.test(vmAndEngineKt),
  "attach() must reuse stateStore from session.open and boot() must guard concurrent calls with bootInFlight",
);

// 6: MainActivity.kt early boot
const mainActKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/MainActivity.kt"), "utf8");
const bootPos = mainActKt.indexOf("session.boot()");
const setContentPos = mainActKt.indexOf("setContent {");
check(
  "MainActivity.kt early boot before setContent",
  bootPos > 0 && setContentPos > 0 && bootPos < setContentPos,
  "MainActivity.onCreate() must call session.boot() before setContent {}",
);

// 7: sdk-host bundle, embedded host.ready hello, SDK preload, PWD sync & PiEngineSession readyHello
const bundlePath = join(repo, "app/src/main/assets/guest/sdk-host/host.bundle.mjs");
check(
  "sdk-host/host.bundle.mjs present",
  existsSync(bundlePath) && statSync(bundlePath).size > 50_000,
  "host.bundle.mjs must be built and checked into assets/guest/sdk-host/",
);
const mainMjs = readFileSync(join(repo, "app/src/main/assets/guest/sdk-host/main.mjs"), "utf8");
check(
  "sdk-host/main.mjs embedded hello, SDK preload & PWD sync",
  mainMjs.includes("...hostCmds.buildHelloPayload(reg)") &&
    mainMjs.includes("loadSdk(cfg.piDir)") &&
    mainMjs.includes("process.env.PWD = cfg.cwd"),
  "main.mjs must embed hello payload in host.ready, preload SDK via setImmediate, and keep process.env.PWD synced",
);
const sessionKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/engine/PiEngineSession.kt"), "utf8");
check(
  "PiEngineSession.kt consumes readyHello from host.ready",
  sessionKt.includes("private val readyHello") && sessionKt.includes("HostHello::fromJsonOrNull"),
  "PiEngineSession must consume embedded HostHello from host.ready to skip serial host.hello RTT",
);

// 8: Transcript card-toggle zero-jitter & tail-follow invariants
const blockChromeKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/blocks/BlockChrome.kt"), "utf8");
check(
  "BlockChrome.kt holds tail-follow & anchors only above viewportStartOffset",
  blockChromeKt.includes("onLocalLayoutToggle()") &&
    blockChromeKt.includes("shouldAnchorCollapsedRow(row.offset, info.viewportStartOffset)") &&
    !blockChromeKt.includes("if (expanding || isFollowing()) return"),
  "TranscriptRowAnchor.onBeforeToggle must call onLocalLayoutToggle() unconditionally and use shouldAnchorCollapsedRow(row.offset, info.viewportStartOffset)",
);

const tailFollowKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/chat/TailFollow.kt"), "utf8");
check(
  "TailFollow.kt preserves holdPositionUntilGrowth & blocks non-gesture re-arm",
  tailFollowKt.includes("holdPositionUntilGrowth") &&
    tailFollowKt.includes("val userScrolledToBottom = gesture || previousScrolling"),
  "TailFollow must hold viewport steady on local card toggles and only re-arm paused follow on user scroll or explicit reArm()",
);

const blocksDir = join(repo, "app/src/main/kotlin/app/pi/ui/blocks");
for (const entry of readdirSync(blocksDir)) {
  if (!entry.endsWith(".kt")) continue;
  const src = readFileSync(join(blocksDir, entry), "utf8");
  check(
    `ui/blocks/${entry} free of LazyColumn-fighting animateContentSize`,
    !src.includes("animateContentSize(") && !src.includes("import androidx.compose.animation.animateContentSize"),
    `${entry} must not attach animateContentSize inside transcript LazyColumn items`,
  );
}

// 9: Generic jiti extension accelerator + lazy keybindings in catalog.mjs
const jitiAccelPath = join(repo, "app/src/main/assets/guest/sdk-host/jiti-accel.mjs");
const catalogMjs = readFileSync(join(repo, "app/src/main/assets/guest/sdk-host/commands/catalog.mjs"), "utf8");
check(
  "sdk-host/jiti-accel.mjs wired in main.mjs",
  existsSync(jitiAccelPath) && mainMjs.includes("installJitiAccelerator()"),
  "main.mjs must install the generic jiti extension accelerator before loading the SDK",
);
check(
  "sdk-host/commands/catalog.mjs lazy keybindings on startup",
  catalogMjs.includes("ensureKeybindingsForShortcuts") &&
    !catalogMjs.includes(`reg.add("catalog.commands", async () => {\n    const s = controller.requireSession();\n    await ensureKeybindingsReady();`),
  "catalog.commands must use ensureKeybindingsForShortcuts(s) instead of unconditionally loading dist/core/keybindings.js",
);

// 10: PI_VERSION doc consistency (fetch-runtime.mjs vs AGENTS.md / README.md / README.zh-CN.md)
const fetchRuntimeSrc = readFileSync(join(repo, "tools/fetch-runtime.mjs"), "utf8");
const piVersionMatch = fetchRuntimeSrc.match(/const\s+PI_VERSION\s*=\s*"([^"]+)"/);
const piVersion = piVersionMatch?.[1] ?? "";
check("tools/fetch-runtime.mjs defines PI_VERSION", piVersion.length > 0, "Could not locate const PI_VERSION in tools/fetch-runtime.mjs");
if (piVersion) {
  for (const docFile of ["AGENTS.md", "README.md", "README.zh-CN.md"]) {
    const docSrc = readFileSync(join(repo, docFile), "utf8");
    check(
      `${docFile} matches PI_VERSION (${piVersion})`,
      docSrc.includes(piVersion),
      `${docFile} must mention the active PI_VERSION (${piVersion}) from tools/fetch-runtime.mjs`,
    );
  }
}

// 11: 2026-2027 Android / Compose 1.13 architecture & safety invariants
const manifestXml = readFileSync(join(repo, "app/src/main/AndroidManifest.xml"), "utf8");
check(
  "AndroidManifest.xml Android 16/17 Live Updates & network_security_config",
  manifestXml.includes("android.permission.POST_PROMOTED_NOTIFICATIONS") &&
    manifestXml.includes('android:networkSecurityConfig="@xml/network_security_config"') &&
    !manifestXml.includes('android:usesCleartextTraffic="true"'),
  "AndroidManifest.xml must declare POST_PROMOTED_NOTIFICATIONS and use @xml/network_security_config instead of raw usesCleartextTraffic",
);

const scopedVmKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/navigation/PiScopedViewModels.kt"), "utf8");
check(
  "PiScopedViewModels.kt fail-fast DI container invariant",
  !scopedVmKt.includes("?: PiAppContainer("),
  "PiScopedViewModels must fail fast instead of silently creating a duplicate PiAppContainer",
);

const piRootKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/PiRoot.kt"), "utf8");
check(
  "PiRoot.kt reports TTFD via ReportDrawnWhen & uses Navigation 3 PiTwoPaneSceneStrategy",
  piRootKt.includes("ReportDrawnWhen") &&
    piRootKt.includes("PiWidthClass.Expanded") &&
    piRootKt.includes("PiTwoPaneSceneStrategy"),
  "PiRoot.kt must report Time-To-Full-Display via ReportDrawnWhen and wire PiTwoPaneSceneStrategy",
);

const settingsStackKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/settings/PiSettingsStack.kt"), "utf8");
check(
  "PiSettingsStack.kt uses unified Navigation 3 PiTwoPaneSceneStrategy",
  settingsStackKt.includes("PiTwoPaneSceneStrategy") && settingsStackKt.includes("sceneStrategies ="),
  "PiSettingsStack.kt must render two-pane settings via Navigation 3 PiTwoPaneSceneStrategy instead of bypassing NavDisplay",
);

const appGraphKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/di/PiAppGraph.kt"), "utf8");
const piApplicationKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/PiApplication.kt"), "utf8");
check(
  "Metro compile-time @DependencyGraph wired in PiAppGraph & PiApplication",
  appGraphKt.includes("@DependencyGraph(AppScope::class)") &&
    appGraphKt.includes("@DependencyGraph.Factory") &&
    piApplicationKt.includes("createGraphFactory<PiAppGraph.Factory>()"),
  "PiAppGraph.kt must define Metro @DependencyGraph(AppScope::class) and PiApplication must instantiate it via createGraphFactory",
);

check(
  "MainActivity.kt installs AndroidX Core SplashScreen",
  mainActKt.includes("installSplashScreen()"),
  "MainActivity.onCreate() must call installSplashScreen()",
);

const mediaPlayerKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/blocks/PiMediaPlayer.kt"), "utf8");
check(
  "PiMediaPlayer.kt retains ExoPlayer via Compose 1.13 retain {} + RetainedEffect",
  mediaPlayerKt.includes("retain(file.absolutePath)") && mediaPlayerKt.includes("RetainedEffect(player)"),
  "PiMediaPlayer.kt must retain ExoPlayer across config/resize changes using retain {} + RetainedEffect",
);

const windowClassKt = readFileSync(
  join(repo, "core/designsystem/src/main/kotlin/app/pi/ui/theme/PiWindowClass.kt"),
  "utf8",
);
check(
  "PiWindowClass.kt lives in :core:designsystem and uses LocalWindowInfo.current.containerDpSize",
  windowClassKt.includes("LocalWindowInfo.current.containerDpSize"),
  "PiWindowClass.kt in :core:designsystem must source window size from LocalWindowInfo.current.containerDpSize",
);

function walkKt(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) walkKt(full, out);
    else if (entry.name.endsWith(".kt")) out.push(full);
  }
  return out;
}

const mainKtFiles = [
  ...walkKt(join(repo, "app/src/main/kotlin")),
  ...walkKt(join(repo, "core/common/src/main/kotlin")),
  ...walkKt(join(repo, "core/designsystem/src/main/kotlin")),
];
const legacyBackHits = [];
const legacyScreenDimHits = [];
const legacyTextFieldHits = [];
const legacyScrollDerivedHits = [];
for (const file of mainKtFiles) {
  const src = readFileSync(file, "utf8");
  const rel = file.slice(repo.length + 1);
  if (/(^|[^\w])BackHandler\s*\(/m.test(src)) legacyBackHits.push(rel);
  if (rel !== "core/designsystem/src/main/kotlin/app/pi/ui/theme/PiWindowClass.kt" &&
      /LocalConfiguration\.current\.screen(Width|Height)Dp/.test(src)) {
    legacyScreenDimHits.push(rel);
  }
  if (/(^|[^\w])BasicTextField\s*\(\s*value\s*=/m.test(src)) {
    legacyTextFieldHits.push(rel);
  }
  if (/derivedStateOf\s*\{\s*listState\.canScrollBackward\s*\}/.test(src)) {
    legacyScrollDerivedHits.push(rel);
  }
}
check(
  "Zero legacy BackHandler(...) calls (all migrated to PredictiveBackHandler)",
  legacyBackHits.length === 0,
  `Found legacy BackHandler in: ${legacyBackHits.join(", ")}`,
);
check(
  "Zero direct LocalConfiguration.current.screenWidthDp/HeightDp outside PiWindowClass",
  legacyScreenDimHits.length === 0,
  `Use piWindowWidthDp()/piWindowHeightDp() in: ${legacyScreenDimHits.join(", ")}`,
);
check(
  "Zero legacy BasicTextField(value = ...) calls (100% Compose 1.13 TextFieldState)",
  legacyTextFieldHits.length === 0,
  `Migrate to PiStateBasicTextField / BasicTextField(state = ...) in: ${legacyTextFieldHits.join(", ")}`,
);
check(
  "Zero derivedStateOf { listState.canScrollBackward } (100% Compose 1.13 computedStateOf)",
  legacyScrollDerivedHits.length === 0,
  `Migrate to computedStateOf in: ${legacyScrollDerivedHits.join(", ")}`,
);

const chatTopBarKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/screens/ChatTopBar.kt"), "utf8");
const projectRowsKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/screens/ProjectRows.kt"), "utf8");
const viewerKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/screens/WorkspaceViewer.kt"), "utf8");
const sessionsKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/screens/SessionsScreen.kt"), "utf8");
check(
  "Shared transitions (PiSharedKeys.projectTitle) wired across ChatTopBar & ProjectTopBarSwitcher",
  chatTopBarKt.includes("PiSharedKeys.projectTitle(") && projectRowsKt.includes("PiSharedKeys.projectTitle("),
  "ChatTopBar and ProjectTopBarSwitcher must share PiSharedKeys.projectTitle",
);
check(
  "Drawing-phase shimmer skeletons wired in WorkspaceViewer & SessionsScreen",
  viewerKt.includes("PiSkeletonBlock(") && sessionsKt.includes("PiSkeletonCard("),
  "WorkspaceViewer.LoadingBody and SessionsScreen loading state must render PiSkeleton shimmer placeholders",
);
check(
  "Accessibility heading() semantics wired in PiTopBar, ChatTopBar, ProjectTopBarSwitcher & ViewerTopBar",
  piRootKt.includes("heading()") &&
    chatTopBarKt.includes("heading()") &&
    projectRowsKt.includes("heading()") &&
    viewerKt.includes("heading()"),
  "Primary screen top bars must mark their titles with Modifier.semantics { heading() }",
);
for (const decomposed of [
  "app/src/main/kotlin/app/pi/bridge/HeadlessBrowserActions.kt",
  "app/src/main/kotlin/app/pi/bridge/studio/PiStudioMedia3Pipeline.kt",
  "app/src/main/kotlin/app/pi/ui/screens/WorkspaceCodePreview.kt",
  "app/src/main/kotlin/app/pi/ui/screens/ChatTranscriptItems.kt",
  "app/src/main/kotlin/app/pi/ui/session/PiSessionStatusCoordinator.kt",
]) {
  check(`Decomposed module present: ${decomposed}`, existsSync(join(repo, decomposed)), `Missing ${decomposed}`);
}

// 12: Dual-system (Ubuntu + Termux) background survival & zero-session-loss recovery invariants
const engineServiceKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/service/PiEngineService.kt"), "utf8");
check(
  "PiEngineService.kt BIND_IMPORTANT, WifiLock, WakeLock renewal & Android 15+ FGS timeout demotion",
  engineServiceKt.includes("BIND_IMPORTANT") &&
    engineServiceKt.includes("WifiManager.WifiLock") &&
    engineServiceKt.includes("WAKE_LOCK_RENEW_INTERVAL_MS") &&
    engineServiceKt.includes("shouldDemoteMediaTimeoutToSpecialUse") &&
    manifestXml.includes('android:stopWithTask="false"'),
  "PiEngineService must maintain BIND_IMPORTANT binding, WifiLock, rolling WakeLock renewal, stopWithTask=false, and MEDIA_PROCESSING->SPECIAL_USE timeout demotion",
);

const termManagerKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/terminal/PiTerminalManager.kt"), "utf8");
check(
  "PiTerminalManager.kt reports live terminal count to PiEngineService",
  termManagerKt.includes("PiEngineService.reportTerminalSessions("),
  "PiTerminalManager must keep PiEngineService foreground protection active while terminal sessions are running",
);

check(
  "PiEngineHost.kt applies V8 memory caps, Termux tree tracking & Root/Shizuku immunity to BOTH systems",
  hostKt.includes("NodeMemoryPolicy.nodeV8Flags(") &&
    hostKt.includes("termuxRootPid") &&
    hostKt.includes("BackgroundProtection.applyProcessImmunityAsync("),
  "PiEngineHost must apply NodeMemoryPolicy flags/env, Termux process-tree tracking, and BackgroundProtection.applyProcessImmunityAsync across Ubuntu and Termux",
);

check(
  "PiSessionEngineOps.kt pins session on crash recovery and defers while backgrounded",
  engineOpsKt.includes("EngineCrashRecovery.Decision.DeferUntilForeground") &&
    engineOpsKt.includes("pinnedResume =") &&
    engineOpsKt.includes("preserveTranscript = true") &&
    mainActKt.includes("onAppForegrounded()"),
  "PiSessionEngineOps must defer crash recovery while backgrounded and pin recovery to the exact same session with preserved transcript",
);

// 13: World-class Agent / Headless browser capabilities & Pi tool schema parity
const browserRouterKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/DeviceBridgeRouter.kt"), "utf8");
const browserSessionOpsKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/HeadlessBrowserSessionOps.kt"), "utf8");
const browserDownloadsPath = join(repo, "app/src/main/kotlin/app/pi/bridge/HeadlessBrowserDownloads.kt");
const browserAdvancedPath = join(repo, "app/src/main/kotlin/app/pi/bridge/HeadlessBrowserAdvancedOps.kt");
const piBridgeExtTs = readFileSync(join(repo, "app/src/main/assets/pi-extensions/pi-android-bridge/index.ts"), "utf8");
const hostBundleMjs = readFileSync(bundlePath, "utf8");

check(
  "HeadlessBrowser decomposed capability modules present",
  existsSync(browserDownloadsPath) && existsSync(browserAdvancedPath),
  "HeadlessBrowserDownloads.kt and HeadlessBrowserAdvancedOps.kt must exist",
);
check(
  "HeadlessBrowserSessionOps.kt wires download, upload, multi-window, SSL & document_start hooks",
  browserSessionOpsKt.includes("setDownloadListener") &&
    browserSessionOpsKt.includes("onShowFileChooser") &&
    browserSessionOpsKt.includes("onCreateWindow") &&
    browserSessionOpsKt.includes("onReceivedSslError") &&
    browserSessionOpsKt.includes("addDocumentStartJavaScript"),
  "HeadlessBrowserSessionOps must wire setDownloadListener, onShowFileChooser, onCreateWindow, onReceivedSslError, and addDocumentStartJavaScript",
);
check(
  "MainActivity.kt registers BrowserFileChooserBridge launcher",
  mainActKt.includes("BrowserFileChooserBridge.registerLauncher") &&
    mainActKt.includes("BrowserFileChooserBridge.unregisterLauncher()"),
  "MainActivity must register and unregister BrowserFileChooserBridge for manual <input type=file> uploads",
);

const requiredBrowserEndpoints = [
  "/app/browser/download",
  "/app/browser/downloads",
  "/app/browser/upload",
  "/app/browser/drag",
  "/app/browser/fill_form",
  "/app/browser/handle_dialog",
  "/app/browser/storage",
  "/app/browser/state",
  "/app/browser/route",
  "/app/browser/console",
  "/app/browser/offline",
];
for (const ep of requiredBrowserEndpoints) {
  check(
    `Browser endpoint ${ep} wired across Router, Extension & host.bundle.mjs`,
    browserRouterKt.includes(`"${ep}"`) && piBridgeExtTs.includes(`"${ep}"`) && hostBundleMjs.includes(ep),
    `Endpoint ${ep} must be present in DeviceBridgeRouter.kt, pi-android-bridge/index.ts, and rebuilt host.bundle.mjs`,
  );
}

// 14: Design System 3.0 unification invariants (single radius ladder, canonical badges/banners/hairlines, zero fragmented shells)
const piThemeKt = readFileSync(join(repo, "core/designsystem/src/main/kotlin/app/pi/ui/theme/PiTheme.kt"), "utf8");
const piBadgePath = join(repo, "core/designsystem/src/main/kotlin/app/pi/ui/components/PiBadge.kt");
check(
  "Design System 3.0 core tokens (PiRadius + PiBadge canonical primitives) present",
  piThemeKt.includes("object PiRadius") &&
    existsSync(piBadgePath) &&
    (() => {
      const badgeSrc = readFileSync(piBadgePath, "utf8");
      return (
        badgeSrc.includes("fun PiMetaLine(") &&
        badgeSrc.includes("fun PiStatusBadge(") &&
        badgeSrc.includes("fun PiHairline(") &&
        badgeSrc.includes("fun PiInlineBanner(")
      );
    })(),
  "PiTheme.kt must define PiRadius and PiBadge.kt must export PiMetaLine, PiStatusBadge, PiHairline, and PiInlineBanner",
);

for (const dsFile of [
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiCardGroup.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiControls.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiDialog.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiSheetChrome.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiChip.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiSegmentedControl.kt",
  "core/designsystem/src/main/kotlin/app/pi/ui/components/PiTextField.kt",
]) {
  const dsSrc = readFileSync(join(repo, dsFile), "utf8");
  check(
    `Design system primitive binds to PiRadius/PiShapes: ${dsFile}`,
    dsSrc.includes("PiRadius.") || dsSrc.includes("PiShapes."),
    `${dsFile} must derive its corner geometry from PiRadius or PiShapes`,
  );
}

const settingsStyleKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/settings/PiSettingsStyle.kt"), "utf8");
const modelsKitKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/models/ModelsKit.kt"), "utf8");
const runtimeEngineKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/settings/RuntimeEngineScreen.kt"), "utf8");
const settingsHomeKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/settings/SettingsHome.kt"), "utf8");
const browserOverlayKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/browser/AgentBrowserOverlay.kt"), "utf8");
const appearanceKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/ui/settings/AppearanceScreen.kt"), "utf8");

check(
  "PiSettingsStyle & ModelsKit delegate badges/meta/dividers to canonical PiStatusBadge/PiMetaLine/PiHairline",
  settingsStyleKt.includes("PiStatusBadge(") &&
    settingsStyleKt.includes("PiRadius.") &&
    modelsKitKt.includes("PiStatusBadge(") &&
    modelsKitKt.includes("PiMetaLine(") &&
    modelsKitKt.includes("PiHairline("),
  "PiSettingsStyle.kt and ModelsKit.kt must delegate to PiStatusBadge, PiMetaLine, PiHairline, and PiRadius",
);

check(
  "RuntimeEngineScreen uses segmented PiCardGroup + canonical PiPrimaryButton/PiInlineBanner (zero hand-rolled ActionButton)",
  runtimeEngineKt.includes("PiCardGroup(") &&
    runtimeEngineKt.includes("PiPrimaryButton(") &&
    runtimeEngineKt.includes("PiInlineBanner(") &&
    !runtimeEngineKt.includes("fun ActionButton("),
  "RuntimeEngineScreen.kt must use PiCardGroup, PiPrimaryButton, PiInlineBanner, and have no private ActionButton",
);

function walkKtFiles(dir, acc = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) walkKtFiles(full, acc);
    else if (entry.name.endsWith(".kt")) acc.push(full);
  }
  return acc;
}

const allowedRawHrFiles = new Set([
  "PiMarkdownComponents.kt",
  "PiHtmlRenderer.kt",
]);
const uiRoot = join(repo, "app/src/main/kotlin/app/pi/ui");
const offendingDividerFiles = walkKtFiles(uiRoot)
  .filter((f) => {
    const name = f.split("/").pop();
    if (allowedRawHrFiles.has(name)) return false;
    return readFileSync(f, "utf8").includes("HorizontalDivider(");
  })
  .map((f) => f.slice(repo.length + 1));

check(
  "Whole-UI-tree Design System 3.0 hairline compliance (zero raw HorizontalDivider in app/pi/ui screens & sheets)",
  offendingDividerFiles.length === 0,
  `Replace raw HorizontalDivider(...) with PiHairline() in: ${offendingDividerFiles.join(", ")}`,
);

// 15: Shizuku dual-engine self-healing (UserService + instant IShizukuService.newProcess failover) & official API parity
const shizukuUserServiceKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/DeviceShizukuUserService.kt"), "utf8");
const shizukuKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/DeviceShizuku.kt"), "utf8");
const shizukuPolicyKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/bridge/DeviceShizukuPolicy.kt"), "utf8");
const bgProtectionKt = readFileSync(join(repo, "app/src/main/kotlin/app/pi/service/BackgroundProtection.kt"), "utf8");
const proguardPro = readFileSync(join(repo, "app/proguard-rules.pro"), "utf8");

check(
  "DeviceShizukuUserService exposes only zero-arg constructor (no unused Context constructor path)",
  shizukuUserServiceKt.includes("constructor() : super()") &&
    !shizukuUserServiceKt.includes("constructor(context: Context)"),
  "DeviceShizukuUserService.kt must expose only zero-arg constructor()",
);
check(
  "DeviceShizuku implements dual-engine failover + official ShizukuBinderWrapper/SystemServiceHelper/SELinux/remotePermission",
  shizukuKt.includes("IShizukuService.Stub.asInterface") &&
    shizukuKt.includes("newProcess(") &&
    shizukuKt.includes("ShizukuBinderWrapper(") &&
    shizukuKt.includes("SystemServiceHelper.getSystemService(") &&
    shizukuKt.includes("Shizuku.getSELinuxContext()") &&
    shizukuKt.includes("Shizuku.checkRemotePermission(") &&
    shizukuPolicyKt.includes("class FallbackCoordinator"),
  "DeviceShizuku.kt must integrate dual-engine UserService + IShizukuService.newProcess failover and official Shizuku-API capabilities",
);
check(
  "BackgroundProtection surfaces real Shizuku failure diagnostics (no silent -1 swallowing)",
  bgProtectionKt.includes("DeviceShizukuPolicy.formatHardeningFailureDetail("),
  "BackgroundProtection.kt must propagate real Shizuku error reasons via DeviceShizukuPolicy.formatHardeningFailureDetail()",
);
check(
  "ProGuard keeps DeviceShizukuUserService <init>() and android.os.IInterface",
  proguardPro.includes("DeviceShizukuUserService") &&
    proguardPro.includes("public <init>();") &&
    proguardPro.includes("implements android.os.IInterface"),
  "app/proguard-rules.pro must preserve DeviceShizukuUserService.<init>() and android.os.IInterface",
);

for (const ep of [
  "/app/shizuku/settings",
  "/app/shizuku/appops",
  "/app/shizuku/permission",
  "/app/shizuku/services",
  "/app/shizuku/rebind",
]) {
  check(
    `Shizuku endpoint wired in Router, Extension & host.bundle.mjs: ${ep}`,
    browserRouterKt.includes(`"${ep}"`) &&
      piBridgeExtTs.includes(`"${ep}"`) &&
      hostBundleMjs.includes(ep),
    `Endpoint ${ep} must be present in DeviceBridgeRouter.kt, pi-android-bridge/index.ts, and rebuilt host.bundle.mjs`,
  );
}

if (failures.length > 0) {
  console.error("startup-perf check FAILED:");
  for (const f of failures) console.error("  - " + f);
  process.exit(1);
}
console.log("startup-perf: OK (all cold-startup, scroll-stability, background-survival, browser-parity, Shizuku dual-engine & Design System 3.0 invariants verified)");



