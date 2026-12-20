package app.pi.ui.screens

import app.pi.ui.theme.PiMotion

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import app.pi.engine.PiEngineSession
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiEdgeScrim
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.extension.ExtensionHubShortcut
import app.pi.ui.extension.ExtensionWidgetsSheet
import app.pi.ui.extension.stripAnsiControls
import app.pi.ui.extension.widgetCaption
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import app.pi.settings.readBoolean
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlin.math.abs
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiType
import app.pi.protocol.AssistantText
import app.pi.protocol.DateSeparator
import app.pi.protocol.ErrorText
import app.pi.protocol.ModelChange
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.protocol.PiImage
import app.pi.protocol.UserMessage
import app.pi.ui.Boot
import app.pi.ui.NavRequest
import app.pi.ui.PiSessionViewModel
import app.pi.ui.blocks.ActivityGroupVirtualHeaderSlice
import app.pi.ui.blocks.ActivityGroupVirtualStepSlice
import app.pi.ui.blocks.AssistantVirtualChunkSlice
import app.pi.ui.blocks.BlockRenderer
import app.pi.ui.blocks.LocalTranscriptRowAnchor
import app.pi.ui.blocks.PiImageViewer
import app.pi.ui.blocks.ThinkingVirtualChunkSlice
import app.pi.ui.blocks.ThinkingVirtualHeaderSlice
import app.pi.ui.blocks.TranscriptRowAnchor
import app.pi.ui.chat.ComposerRoute
import app.pi.ui.chat.ChatAction
import app.pi.ui.chat.argumentContextOf
import app.pi.ui.chat.PiFileMentions
import app.pi.ui.chat.PiSlashCommand
import app.pi.ui.chat.TailFollow
import app.pi.ui.chat.activity.ActivityDisplayMode
import app.pi.ui.chat.activity.ActivityGroupBlock
import app.pi.ui.chat.activity.ChatRow
import app.pi.ui.chat.activity.IncrementalChatProjection
import app.pi.ui.chat.activity.IncrementalChatVirtualizer
import app.pi.ui.chat.activity.LazyChatItem
import app.pi.ui.chat.TailSnapshot
import app.pi.ui.chat.TailViewport
import app.pi.ui.chat.countRowsAfterTailKey
import app.pi.ui.chat.mergeRestoredQueue
import app.pi.ui.chat.routeComposerText
import app.pi.ui.chat.freshRowKeysAfter
import app.pi.ui.chat.shouldShowScrollToTop
import app.pi.ui.chat.CLIENT_BUILTINS
import app.pi.ui.chat.unsupportedReason
import app.pi.ui.render.LocalPiMarkdownImmediate
import app.pi.ui.render.LocalPiMarkdownParsed
import app.pi.ui.render.RowHeightCache
import app.pi.ui.render.gapFor
import app.pi.ui.render.hasPiMarkdownDocCached
import app.pi.ui.render.PI_MARKDOWN_PREWARM_MAX_CHARS
import app.pi.ui.render.PI_MARKDOWN_PREWARM_MIN_CHARS
import app.pi.ui.render.prewarmPiMarkdownDoc
import kotlinx.coroutines.ensureActive
import app.pi.ui.render.piMarkdownParseBudget
import app.pi.ui.render.rememberedRowHeight
import app.pi.ui.extension.ExtensionWidgetStack
import app.pi.ui.extension.ExtensionWidgetSurfaceSheet
import app.pi.ui.extension.PLACEMENT_BELOW
import app.pi.ui.extension.toExtensionPalette
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import app.pi.ui.components.rememberPiClipboard

/**
 * Conversation screen (`ChatScreen`).
 *
 * Mounts the transcript list, composer, queue/extension docks, and sheets.
 * PiRoot mounts `ExtensionUiHost` once above the active destination.
 */
@Composable
fun ChatScreen(
    contentPadding: PaddingValues,
    session: PiSessionViewModel,
    /**
     * 点顶栏那个会话名时打开会话列表覆盖层。
     *
     * 会话列表是「选择器」，它挂在**当前会话的名字**上：那个名字就是用户会说「我要换一个」
     * 时看的东西（`03-navigation-decision.md` 把列表从底栏挪到这里的原话）。入口做成一个
     * callback 而不是这里直接发导航请求，是因为覆盖层归 `PiRoot` 管，而这一屏不知道它。
     */
    onOpenSessions: () -> Unit,
    /**
     * 工作区（`PiDestination.Workbench`）。
     *
     * 底栏拆掉之后，工作区和设置的门只在会话页顶栏；从对话页过去要先开会话覆盖层再点
     * 一次，多一层。这一条把入口直接放进对话页的「⋯」菜单（用户裁决）。两条都由
     * `PiRoot` 给 —— 目的地归它管，这一屏不知道有哪些目的地。
     */
    onOpenWorkspace: () -> Unit,
    /** 设置（`PiDestination.Settings`），同上。 */
    onOpenSettings: () -> Unit,
) {
    val state by session.state.collectAsStateWithLifecycle()
    val bottomInset = contentPadding.calculateBottomPadding()

    // D31: the boot surface is for **work** and for **failure** only.
    //
    // `Boot.Working` is a real unpack (first install, or a new engine revision) —
    // minutes long, with steps and a progress bar, so it takes the screen.
    // `Boot.Failed` is not a wait at all, it is the error state with 重试 and the
    // diagnostics.
    //
    // `Boot.Idle` is the 1–2 s between "the app is up" and "pi answered the first
    // `get_state`", and it used to take the screen too — the 「运行时正在启动」 page the
    // user asked to delete. It no longer does: the chat page, its bottom bar and its
    // composer are drawn immediately. The one thing that had to be true for that to
    // be safe is that a message typed in that second is not lost; `send`,
    // `sendFollowUp` and `runPromptCommand` now park it in
    // `PiSessionViewModel.pendingPrompts` and replay it the moment a session
    // attaches, so the composer is usable before the engine exists.
    val boot = state.boot
    if (boot is Boot.ChooseSystem || boot is Boot.Working || boot is Boot.Failed) {
        BootScreen(
            boot = boot,
            onRetry = { session.boot() },
            // The explicit repair path (`ensureReady(rebuild = true)`), reachable from
            // this one button and nowhere else. A plain retry never deletes anything.
            onRebuild = { session.boot(rebuild = true) },
            onChooseSystem = { chosen -> session.chooseInitialSystem(chosen) },
            onFallbackSystem = { fallback -> session.fallbackToSystem(fallback) },
            modifier = Modifier.padding(
                top = contentPadding.calculateTopPadding(),
                bottom = bottomInset,
            ),
        )
        return
    }
    ChatBody(
        state = state,
        session = session,
        onOpenSessions = onOpenSessions,
        onOpenWorkspace = onOpenWorkspace,
        onOpenSettings = onOpenSettings,
    )
}



@Composable
internal fun ChatBody(
    state: PiSessionViewModel.UiState,
    session: PiSessionViewModel,
    onOpenSessions: () -> Unit,
    /** 见 [ChatScreen] 的 `onOpenWorkspace`：底栏拆掉之后对话页「⋯」里的两扇门。 */
    onOpenWorkspace: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    // 扩展渲染器的键：宿主让 App 重取渲染结果时 +1，三个 `remember(renderRev)` 靠它失效。
    // 拆文件之前这个值在 `ChatScreen` 里读；`ChatBody` 现在自己读，否则 2010 行附近那三个
    // `remember(renderRev)` 引用的就是不存在的东西（0.1.7.1 之后的编译红）。
    val renderRev by session.renderRev.collectAsStateWithLifecycle()
    // `draft` and `attachments` are the **ViewModel's** state, not this composable's:
    // `session.composerDraft` ([ComposerDraft]). Nothing about them reaches the Bundle.
    //
    // They were `rememberSaveable` here until that turned out to kill the app. The
    // staged images were saved as their base64 text (`AttachmentListSaver`, deleted
    // with that change), and one phone photo in the saved instance state is already
    // past Binder's ~1 MB transaction limit — so opening the picker for a *second*
    // image (`onSaveInstanceState` → Binder → `TransactionTooLargeException`) exited
    // the app. `ComposerDraft`'s KDoc has the whole chain.
    //
    // The behaviour D28/D30 asked for is kept, and kept better: leaving the chat
    // destination (工作区 / 设置) used to drop this composition entirely, and the
    // `SaveableStateHolder` in `PiRoot` was what gave the text and images back on the
    // way in. A ViewModel outlives the composition, so they are simply still there —
    // and a rotation is now safe as well.
    //
    // Deliberately **not** keyed on `sessionKey`, unlike `renderWindow` / `tail` /
    // `pausedRows` above: those describe an *opening of a session*, while a draft is
    // the user's unsent writing. This screen has never dropped the draft when the
    // session changed underneath it (the composable stays mounted for a switch), and
    // making it session-keyed would start silently deleting text on a switch.
    //
    // `state.workspace.revision` is the one exception the user ruled on (草稿就清空就行):
    // a workspace switch ends the session context the text was typed for — a new engine
    // process in a new directory — so a draft typed for the old workspace must not be
    // sendable to the new one. That rule now lives where the state lives
    // (`PiSessionViewModel.alignComposerToWorkspace`, called from
    // `publishWorkspaceState`), because a screen cannot clear state it does not own —
    // and it is `>` there for the reason it was `>` here: only a *switch* clears, a
    // revision that merely gets aligned (the startup reconcile) does not.
    var draft by session.composerDraft.text
    var attachments by session.composerDraft.attachments
    var stagedFiles by session.composerDraft.files
    var processingAttachments by remember { mutableIntStateOf(0) }
    var draftSelection by remember(state.workspace.revision) { mutableStateOf(TextRange(draft.length)) }
    var selectionRev by remember(state.workspace.revision) { mutableIntStateOf(0) }
    var historyIndex by remember(state.workspace.revision) { mutableIntStateOf(-1) }
    var promptHistoryOpen by remember { mutableStateOf(false) }

    fun setDraftWithCursor(text: String, cursor: Int = text.length) {
        val clamped = cursor.coerceIn(0, text.length)
        draft = text
        draftSelection = TextRange(clamped)
        selectionRev += 1
    }

    // 悬浮底部工作台与软键盘感知：
    // 软键盘升降由根 Column 的 imePadding() 同步承担（零 1 帧滞后）；键盘收起时聊天列表
    // 一路延展至屏幕最底端，输入框作为悬浮卡片叠在柔和渐隐羽化层之上，并始终通过
    // listBottomPad 保证末条消息完整停在输入框上方、零遮挡。
    val density = LocalDensity.current
    val navOnlyInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom).exclude(WindowInsets.ime)
    // Derive IME visibility as a boolean so 60/120Hz keyboard animation frames never recompose ChatScreen.
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(density) {
        computedStateOf { imeInsets.getBottom(density) > 0 }
    }
    val statusTopPx = WindowInsets.statusBars.getTop(density)
    val defaultTopChromePx = statusTopPx + with(density) { 52.dp.roundToPx() }
    var topChromeHeightPx by remember { mutableIntStateOf(defaultTopChromePx) }
    val topChromeHeightDp = with(density) { topChromeHeightPx.toDp() }
    val defaultDockHeightPx = with(density) { 128.dp.roundToPx() }
    var dockHeightPx by remember { mutableIntStateOf(defaultDockHeightPx) }
    val dockHeightDp = with(density) { dockHeightPx.toDp() }
    val listBottomPad = dockHeightDp + 12.dp
    val listBottomPadPx = dockHeightPx + with(density) { 12.dp.roundToPx() }
    var hiddenWidgetKeys by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val hiddenWidgetSet = remember(hiddenWidgetKeys) { hiddenWidgetKeys.toSet() }
    var widgetsInspectorOpen by remember { mutableStateOf(false) }
    // One-shot overlays: a menu or a sheet that survives a trip to 工作区 would
    // reappear on a screen the user has moved on from, so these stay plain
    // `remember` on purpose.
    var sheet by remember { mutableStateOf<ChatSheet?>(null) }
    // The image the user tapped, if any. It is a full-screen `Dialog`
    // (`PiImageViewer`) and therefore its own window: nothing here unmounts the
    // `LazyColumn`, so closing the viewer returns to the exact scroll position
    // without a single line of restoration logic.
    var viewedGallery by remember { mutableStateOf<ViewedGallery?>(null) }
    // The app-local display preferences, read from pi's settings documents. They
    // are preferences this screen actually obeys — before that they were rows
    // whose value nothing consulted (`PiSessionViewModel.UiPrefs`).
    val prefs = state.prefs
    // 模型 chip 的文字：先读 `get_state` 的 `meta.model`，再用 transcript 里最后一条
    // `model_change` 补洞。顶栏那颗 chip 挪到输入框工具行之后，这段读法原样搬到这里
    // —— 两个来源与之前完全一致，只是不再占顶栏宽度，而是喂给下面那颗 chip。
    //
    // `remember` 无条件调用、键带 `meta.model`：有 live 值时 lambda 立刻返回，不做
    // 反向扫描；没值时才走一次，且键在 transcript 上，行被原地改写时也不会读到旧值。
    val lastModelChange = remember(
        state.meta.model?.id,
        state.meta.model?.name,
        state.transcript,
    ) {
        if (state.meta.model?.id != null || state.meta.model?.name != null) {
            null
        } else {
            state.transcript.asReversed().firstNotNullOfOrNull { item ->
                (item as? ModelChange)?.modelId?.takeIf { it.isNotBlank() }
            }
        }
    }
    val modelLabel = state.meta.model?.id ?: state.meta.model?.name ?: lastModelChange
    // 悬浮输入框上方的渐隐要用的底色。在组合里读一次，交给 `drawBehind` 用 ——
    // `drawBehind` 的 lambda 不是 composable，不能在那里读 `MaterialTheme`。
    val pageBackground = MaterialTheme.colorScheme.background
    // 工具展开态：以 `app.tools.expandByDefault` 起步，同时与扩展 `ctx.ui.setToolsExpanded` 双向同步。
    var toolsExpanded by rememberSaveable(prefs.expandToolsByDefault) {
        mutableStateOf(prefs.expandToolsByDefault)
    }
    var lastSyncedToolsPref by remember { mutableStateOf(prefs.expandToolsByDefault) }
    val engineReadyForToolsSync = state.engine == app.pi.engine.PiEngineSession.EngineState.Ready ||
        state.engine == app.pi.engine.PiEngineSession.EngineState.Busy
    LaunchedEffect(state.ext.toolsExpanded) {
        state.ext.toolsExpanded?.let { toolsExpanded = it }
    }
    LaunchedEffect(engineReadyForToolsSync, prefs.expandToolsByDefault) {
        if (!engineReadyForToolsSync) return@LaunchedEffect
        val prefChanged = prefs.expandToolsByDefault != lastSyncedToolsPref
        lastSyncedToolsPref = prefs.expandToolsByDefault
        if (prefChanged || (state.ext.toolsExpanded == null && prefs.expandToolsByDefault)) {
            session.setToolsExpandedRemote(prefs.expandToolsByDefault)
        }
    }
    // 把输入框内容同步给宿主，确保扩展调用 `ctx.ui.getEditorText()` 读到真实文本。
    LaunchedEffect(draft) {
        session.syncEditorState(draft)
    }
    // 可交互工厂 widget（带 handleInput / handleMouse）点「交互」打开的底部表面。
    var interactingWidgetKey by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    // 列表离开顶部后轻微锐化悬浮顶栏双胶囊的发丝描边与层级（零高度变动、零视口抖动）。
    val topBarScrolled by remember(listState) {
        computedStateOf { listState.canScrollBackward }
    }
    val context = LocalContext.current

    // 发出去之后把键盘收起来。
    //
    // `LocalSoftwareKeyboardController.current` is nullable: on a device with no
    // software keyboard at all (a hardware-keyboard tablet, or a preview) there is
    // nothing to hide, and the `?.` says so rather than demanding one. The focus
    // clear is the half that makes the state consistent — with the field still
    // focused, the next recomposition that touches it can raise the keyboard again,
    // and the cursor would sit blinking in a field the user has left. Tapping the
    // composer re-focuses it and the keyboard comes back on its own, which is the
    // existing behaviour and is not changed here.
    //
    // Only the paths that actually handed something to pi call this: a notice
    // (`ComposerRoute.Unknown`, or a name pi has but this palette does not list)
    // leaves both the draft and the keys alone, because the user still owns the text
    // it is complaining about.
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    // When the user dismisses the software keyboard (Back / hide key), clear stale focus from the
    // composer BasicTextField so opening/closing any Popup or Dialog later never resurrects IME.
    var hadImeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeVisible) {
            hadImeVisible = true
        } else if (hadImeVisible) {
            hadImeVisible = false
            focus.clearFocus(force = true)
        }
    }
    val dismissKeys: () -> Unit = {
        keyboard?.hide()
        focus.clearFocus(force = true)
    }

    // pi's `tui.altScreen.previousPrompt` / `nextPrompt`
    // (`keybindings.md:112`): jump between the messages the *user* wrote. On a
    // phone there is no keybinding for it, so it lives in the overflow menu.

    // Attachments — one picker, two channels, chosen by what the user picked.
    //
    // pi has exactly **one** channel that carries bytes: `prompt`/`steer`/
    // `follow_up` take an `images` array (`rpc-types.ts:22-24`) whose wire shape is
    // inline base64 + MIME (`ImageContent`, `packages/ai/src/types.ts:367-371`,
    // `:456`; `docs/rpc.md:51-53`). There is no path and no size field, so an image
    // needs no guest file at all — `GuestImageBytes` resolves guest paths *into* the
    // app for markdown images, the opposite direction, and reusing it here would
    // invent a second channel. **Any other file has no byte channel at all**: pi's
    // `@file` is a CLI argument and RPC mode does not support it, so the phone's
    // equivalent of pi's terminal-side 「drop files to attach」 is to put the file
    // where the agent can read it — the session's own workspace — and hand it the
    // path in the prompt. That is what this picker does for everything that is not
    // an image.
    //
    // Picker: `ActivityResultContracts.GetContent()` (the SAF document picker) with
    // `*/*`. Chosen over the Android 13 Photo Picker because (a) it needs no storage
    // or media permission at all — the system grants a per-URI read to this app for
    // exactly the file the user picked, and (b) it is available on every API
    // level this app supports without a backport dependency, and covers file
    // providers as well as the gallery.

    // There is **no external-editor chip** any more. pi's `app.editor.external`
    // (ctrl+g, `keybindings.md:129` → `interactive-mode.ts:4246-4261` →
    // `modes/interactive/external-editor.ts:14-52`) writes the composer to a temp
    // file, spawns `$EDITOR` and reads it back **only on exit 0** — a command line
    // this platform does not have. The app mapped it onto an `ACTION_EDIT` handoff,
    // and on the user's phone nothing answers that intent, so the chip could only
    // ever say 「没有应用能编辑文本」. Deleted by decision **D19**: the chip, its
    // launcher, its `ACTION_EDIT` mapping and both notices are gone rather than left
    // as a button that reports its own uselessness.
    //
    // The pi setting key (`externalEditor`) is pi's own and is untouched: it
    // configures Ctrl+G inside pi's TUI, and it has no row in this app's settings
    // (`docs/settings-review.md` §9 removed the TUI-only keys).

    // Where a picked file is turned into an attachment. The picker callback itself
    // runs on the main thread, and both halves of the work — "load 6 MB and base64
    // it" for an image, "stream it into the workspace" for anything else — belong
    // off it.
    val pickerScope = rememberCoroutineScope()
    val clipboardManager = rememberPiClipboard()
    var attachmentSheetOpen by remember { mutableStateOf(false) }

    // 统一处理单选/多选/分享/剪贴板粘贴来的 URI：逐个在 IO 线程流式拷贝或按模型档位压缩，
    // 顺序累计本条消息的 base64 预算并遵守模型发布的 `inputLimits.images.maxPerMessage`。
    fun handlePickedUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        pickerScope.launch {
            processingAttachments += 1
            try {
                val resolver = context.contentResolver
                val workspaceDir = state.workspace.hostPath?.let { java.io.File(it) }
                val limits = AttachmentBudget.limitsFor(state.meta.model?.inputLimits)
                val maxPerMessage = state.meta.model?.inputLimits?.images?.maxPerMessage
                val autoResize = session.settingsStore.readBoolean("images.autoResize") ?: true

                fun stageCopiedFile(copied: WorkspaceCopy.Copied) {
                    val staged = app.pi.ui.StagedFile(
                        relativePath = copied.relativePath,
                        displayName = copied.displayName,
                        sizeBytes = copied.sizeBytes,
                        hostPath = copied.hostPath,
                    )
                    stagedFiles = stagedFiles + staged
                }

                fun reportCopyFailure(failure: WorkspaceCopy) {
                    when (failure) {
                        WorkspaceCopy.Unreadable -> session.notifyUser(
                            tr(
                                "读不到这个文件：来源没有把它打开（权限被拒或文件已被删除）。请重新选择，或先把文件存到手机上再选。",
                                "Cannot read this file: the source could not open it (permission denied or file deleted). Try picking it again or save it locally first.",
                            ),
                            warning = true,
                        )
                        is WorkspaceCopy.OutOfSpace -> session.notifyUser(workspaceOutOfSpaceText(failure), warning = true)
                        WorkspaceCopy.WriteFailed -> session.notifyUser(
                            tr(
                                "写不进工作区（目录不可写，或写入过程中空间用尽）。这个文件没有被复制，也没有加进这条消息。",
                                "Could not write to workspace (directory not writable or disk full). The file was not copied or added to this message.",
                            ),
                            warning = true,
                        )
                        is WorkspaceCopy.Copied -> Unit
                    }
                }

                suspend fun fallbackInline(
                    uri: android.net.Uri,
                    displayName: String?,
                    sourceUri: android.net.Uri?,
                    bytes: ByteArray?,
                    why: String,
                ) {
                    val fallback = withContext(Dispatchers.IO) {
                        when {
                            sourceUri != null -> copyIntoWorkspace(context, sourceUri, workspaceDir)
                            bytes != null -> copyBytesIntoWorkspace(context, bytes, displayName, workspaceDir)
                            else -> WorkspaceCopy.WriteFailed
                        }
                    }
                    when (fallback) {
                        is WorkspaceCopy.Copied -> {
                            stageCopiedFile(fallback)
                            session.notifyUser(inlineDowngradeText(fallback.relativePath, why))
                        }
                        else -> reportCopyFailure(fallback)
                    }
                }

                for (uri in uris) {
                    val displayName = withContext(Dispatchers.IO) { displayNameOf(context, uri) }
                    val imageMime = app.pi.ui.chat.inferImageMime(resolver.getType(uri), displayName)
                    if (imageMime == null) {
                        val result = withContext(Dispatchers.IO) { copyIntoWorkspace(context, uri, workspaceDir) }
                        when (result) {
                            is WorkspaceCopy.Copied -> stageCopiedFile(result)
                            else -> reportCopyFailure(result)
                        }
                        continue
                    }

                    // 遵守模型声明的单条消息图片上限（`inputLimits.images.maxPerMessage`）：超额不丢弃，自动降级为工作区文件附件。
                    if (maxPerMessage != null && attachments.size >= maxPerMessage) {
                        fallbackInline(
                            uri = uri,
                            displayName = displayName,
                            sourceUri = uri,
                            bytes = null,
                            why = tr(
                                "当前模型单条消息最多内联 $maxPerMessage 张图片",
                                "the current model allows at most $maxPerMessage inline images per message",
                            ),
                        )
                        continue
                    }

                    val bytes = withContext(Dispatchers.IO) {
                        runCatching {
                            resolver.openInputStream(uri)
                                ?.use { readBounded(it, AttachmentBudget.MAX_PICKED_IMAGE_BYTES) }
                        }.getOrNull()
                    }
                    when {
                        bytes == null || bytes.isEmpty() -> session.notifyUser(
                            tr(
                                "读取所选图片失败：无法打开这个文件（权限被拒或文件已被删除）。请重新选择，或换一张本地图片。",
                                "Failed to read selected image: unable to open file (permission denied or deleted). Please pick another image.",
                            ),
                            warning = true,
                        )
                        bytes.size > AttachmentBudget.MAX_PICKED_IMAGE_BYTES -> fallbackInline(
                            uri = uri,
                            displayName = displayName,
                            sourceUri = uri,
                            bytes = null,
                            why = tr(
                                "原图超过 ${mibLabel(AttachmentBudget.MAX_PICKED_IMAGE_BYTES)} MB，没有整张读进内存来压缩",
                                "original image exceeds ${mibLabel(AttachmentBudget.MAX_PICKED_IMAGE_BYTES)} MB and was not loaded into memory for resizing",
                            ),
                        )
                        else -> {
                            val image = withContext(Dispatchers.IO) {
                                compressAttachment(bytes, imageMime, limits, autoResize)
                            }
                            if (image == null) {
                                fallbackInline(
                                    uri = uri,
                                    displayName = displayName,
                                    sourceUri = null,
                                    bytes = bytes,
                                    why = if (autoResize) {
                                        tr(
                                            "按当前模型的上限（最长边 ${limits.maxWidth}×${limits.maxHeight}、" +
                                                "base64 ${mibLabel(limits.maxBase64Chars)} MB）压不出足够小的版本",
                                            "could not resize within the current model's limits (max ${limits.maxWidth}×${limits.maxHeight}, " +
                                                "base64 ${mibLabel(limits.maxBase64Chars)} MB)",
                                        )
                                    } else {
                                        tr(
                                            "自动缩放关着（images.autoResize: false），这张图也不是 pi 能直接内联的格式，转换不出来",
                                            "auto-resize is off (images.autoResize: false) and this format could not be converted for inline sending",
                                        )
                                    },
                                )
                            } else {
                                val staged = attachments.map { it.base64.length }
                                when (val verdict = AttachmentBudget.decide(staged, image.base64.length)) {
                                    AttachmentBudget.Verdict.Fits -> {
                                        attachments = attachments + image
                                    }
                                    is AttachmentBudget.Verdict.MessageFull -> fallbackInline(
                                        uri = uri,
                                        displayName = displayName,
                                        sourceUri = null,
                                        bytes = bytes,
                                        why = tr(
                                            "本条消息的内联额度不够（上限 ${mibLabel(verdict.limitBytes)} MB，" +
                                                "已用 ${mibLabel(verdict.usedBytes)} MB，这张" +
                                                (if (autoResize) "压缩后 " else "原图 ") +
                                                "${mibLabel(verdict.candidateBytes)} MB）",
                                            "not enough inline budget left in this message (limit ${mibLabel(verdict.limitBytes)} MB, " +
                                                "used ${mibLabel(verdict.usedBytes)} MB, this image " +
                                                (if (autoResize) "resized " else "original ") +
                                                "${mibLabel(verdict.candidateBytes)} MB)",
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } finally {
                processingAttachments = (processingAttachments - 1).coerceAtLeast(0)
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AttachmentBudget.MAX_PI_SIZED_IMAGES.coerceAtLeast(2)),
    ) { uris ->
        handlePickedUris(uris)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        handlePickedUris(uris)
    }

    val pendingShare by session.pendingShare.collectAsStateWithLifecycle()
    LaunchedEffect(pendingShare?.id) {
        val share = pendingShare ?: return@LaunchedEffect
        session.consumeIncomingShare(share.id)
        if (!share.text.isNullOrBlank()) {
            historyIndex = -1
            setDraftWithCursor(if (draft.isBlank()) share.text else "$draft\n${share.text}")
        }
        if (share.uris.isNotEmpty()) {
            handlePickedUris(share.uris)
        }
    }

    fun clipboardImageUri(): android.net.Uri? {
        val sysClipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            ?: return null
        val clip = sysClipboard.primaryClip ?: return null
        for (i in 0 until clip.itemCount) {
            val u = clip.getItemAt(i)?.uri ?: continue
            val type = context.contentResolver.getType(u).orEmpty()
            if (type.startsWith("image/")) return u
        }
        return null
    }


    // Transcript search. pi has the feature in its fullscreen viewport
    // (`keybindings.md` `tui.altScreen.search`) and the GUI needs it more: a long
    // transcript on a phone has no other navigation. Matches are block-level, and
    // the current one is both scrolled to and outlined with pi's own search
    // tokens (`searchMatchBg`/`searchMatchText`), so the highlight is the theme's,
    // not an invented colour.
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchCursor by rememberSaveable { mutableStateOf(0) }

    // When the match scan last ran, as a counter the `remember` below is keyed on.
    //
    // **Why the scan is not keyed on the transcript.** It used to be
    // (`remember(visibleItems, searchQuery, …)`), and `visibleItems` is a new list on
    // every publication — so while a turn streamed, the whole session was re-scanned and
    // every row's search text rebuilt once per token. Measured on a desktop JVM, one
    // pass over 800 rows (600 × 2 KB of prose plus 150 rows of 20 KB tool output) is
    // 110 ms; the old shape paid that per token, which is a frozen screen for as long as
    // the search bar is open.
    //
    // The query itself still scans at once: the `remember` below is keyed on it, so a
    // keystroke is answered in the frame it happens. What this counter adds is the
    // **streaming** half — a tick while rows keep arriving, and one final scan when the
    // transcript settles.
    var searchScan by remember { mutableIntStateOf(0) }
    val searchActive = searchQuery.isNotBlank()
    // Keyed on the two *edges* and never on the query's text: keying it on the query
    // would restart this effect per keystroke, and the leading scan the composition
    // already did would be paid a second time.
    LaunchedEffect(searchActive, state.streaming) {
        if (!searchActive) return@LaunchedEffect
        // A loop, not a `delay` per publication: a wait restarted by every token would
        // never fire while tokens arrive faster than the window, and the match count
        // would sit at `0 / 0` for the length of a long answer.
        while (state.streaming) {
            delay(SEARCH_RESCAN_MS)
            searchScan++
        }
        // The settled scan. It runs on both edges this effect is keyed on: when a turn
        // stops streaming (the ticks are cancelled mid-window, so rows that arrived since
        // the last one are not in the match list yet) and when the search first becomes
        // active. The second case is one redundant scan — the composition's own `remember`
        // has just run with the same query — and it is paid deliberately, because the
        // alternative is to track "was this instance streaming" and get the turn's last
        // window wrong in the case that matters.
        searchScan++
    }

    // 扩展的 `custom` 条目只在扩展注册了 `registerEntryRenderer` 时可见（pi：没渲染器就不添加任何子组件）。
    val entryRenderable by session.entryRenderable.collectAsStateWithLifecycle()
    val sessionKey = state.meta.sessionFile ?: state.meta.sessionId
    val chatProjection = remember(sessionKey) { IncrementalChatProjection() }
    val projected = chatProjection.update(
        transcript = state.transcript,
        showTimestamps = prefs.showTimestamps,
        hideThinking = prefs.hideThinkingBlock,
        toolDisplayMode = prefs.toolDisplayMode,
        entryRenderable = entryRenderable,
    )
    val pairedDiffByCallId = projected.pairedDiffs
    val visibleItems = projected.visibleItems
    val displayRows = projected.displayRows
    val rowKeys = projected.rowKeys
    val recentPrompts = projected.recentPrompts

    // LazyColumn 虚拟化切片：把展开的超长思考过程、流式/超长回复、展开的工具时间线拆成
    // ~750 字符级独立 LazyColumn 项，屏幕外内容自动回收，长思考 2+ 分钟也能稳定 120Hz 丝滑滚动。
    val chatVirtualizer = remember(sessionKey) { IncrementalChatVirtualizer() }
    val expandedThinkingOverrides = remember(sessionKey) { HashMap<String, Boolean>() }
    val expandedActivityOverrides = remember(sessionKey) { HashMap<String, Boolean>() }
    var expansionRev by remember(sessionKey) { mutableIntStateOf(0) }
    val thinkingDefaultExpanded = !prefs.thinkingCollapsedByDefault
    LaunchedEffect(thinkingDefaultExpanded) {
        if (expandedThinkingOverrides.isNotEmpty()) {
            expandedThinkingOverrides.clear()
            expansionRev++
        }
    }
    LaunchedEffect(toolsExpanded) {
        if (expandedActivityOverrides.isNotEmpty()) {
            expandedActivityOverrides.clear()
            expansionRev++
        }
    }
    @Suppress("UNUSED_VARIABLE")
    val observedExpansionRev = expansionRev
    val virtualized = chatVirtualizer.update(
        displayRows = displayRows,
        thinkingDefaultExpanded = thinkingDefaultExpanded,
        activityDefaultExpanded = toolsExpanded,
        expandedThinkingOverrides = expandedThinkingOverrides,
        expandedActivityOverrides = expandedActivityOverrides,
        hasMarkdownTransform = session.markdownTransformCache.hasActiveTransformer,
    )
    val lazyItems = virtualized.items
    // The ViewModel's coarse tool clock (`UiState.nowMs`): what every 「已运行 N 秒」 in the
    // transcript is measured against, ticking once a second **only** while a tool card is
    // pending (predicate: `UiState.hasPendingToolClock`). Read as a plain value beside the
    // other `state.*` reads: `state` is a value parameter, so nothing in this function
    // subscribes to it — the subscription is `ChatScreen`'s `collectAsState`, and this
    // function already recomposes whenever that value changes (it reads `transcript`,
    // `revision`, `streaming`). What the clock adds is one extra recomposition per second
    // while a command runs, and its absence of change at rest is why it costs nothing then:
    // the value is null and never moves.
    val nowMs = state.nowMs
    val searchMatches = remember { mutableStateOf(SearchHits.None) }
    // Published-scan counter: the reveal effect below is keyed on it rather than on the
    // result object, so it re-runs when a scan *lands* (not while one is running) and
    // never has to compare two multi-thousand-element lists.
    var searchMatchesSeq by remember { mutableIntStateOf(0) }
    LaunchedEffect(searchQuery, prefs.hideThinkingBlock, prefs.toolDisplayMode, searchScan) {
        val rows = displayRows
        val query = searchQuery
        val hideThinking = prefs.hideThinkingBlock
        val hits = if (query.isBlank()) {
            SearchHits.None
        } else {
            withContext(Dispatchers.Default) { scanChatRowSearchHits(rows, query, hideThinking) }
        }
        searchMatches.value = hits
        searchMatchesSeq++
    }
    LaunchedEffect(searchQuery) { searchCursor = 0 }

    fun userRowIndices(): List<Int> =
        displayRows.mapIndexedNotNull { index, row ->
            if (row is ChatRow.Single && row.item is UserMessage) index else null
        }

    val latestVisibleItems = rememberUpdatedState(visibleItems)
    val resolveAssistantTarget: (String) -> Pair<app.pi.protocol.TranscriptItem, String>? = remember {
        { key ->
            val found = latestVisibleItems.value.firstOrNull { it is AssistantText && it.key == key } as? AssistantText
            if (found != null) found to found.text else null
        }
    }
    val onForkFromMessage: (String) -> Unit = remember(session) {
        { key ->
            val items = latestVisibleItems.value
            val row = items.firstOrNull { it is UserMessage && it.key == key } as? UserMessage
            session.forkFromMessage(
                key = key,
                ordinal = userMessageOrdinal(items, key),
                text = row?.text.orEmpty(),
            )
        }
    }

    // ---------------------------------------------------------------- follow the tail
    val tail = rememberSaveable(sessionKey, saver = TailFollowSaver) { TailFollow() }
    var following by remember { mutableStateOf(tail.following) }
    // Anchor the unread counter to the *last visible display row key* the reader actually saw
    // at the bottom. Prepending older history pages at the top leaves this key at the tail,
    // yielding 0 unread instead of falsely inflating the down-arrow badge with prepended rows
    // or hidden/collapsed internal items.
    var lastSeenTailKey by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    // Bumped by the affordance and by a send: an explicit "go to the newest" must pin
    // even when no other key would have moved.
    var tailPoke by remember { mutableLongStateOf(0L) }
    val transcriptRows by rememberUpdatedState(state.transcript.size)
    val latestRowKeys by rememberUpdatedState(rowKeys)
    val unseenRows = if (following) 0 else countRowsAfterTailKey(rowKeys, lastSeenTailKey)

    LaunchedEffect(following, rowKeys.lastOrNull()) {
        if (following) {
            rowKeys.lastOrNull()?.let { lastSeenTailKey = it }
        }
    }

    fun pauseTail() {
        val wasFollowing = following
        tail.pause()
        following = false
        if (wasFollowing || lastSeenTailKey == null) {
            lastSeenTailKey = latestRowKeys.lastOrNull()
        }
    }

    fun reArmTail() {
        tail.reArm()
        following = true
        lastSeenTailKey = latestRowKeys.lastOrNull()
        tailPoke++
    }

    /** Stamp the last seen tail row when the user starts scrolling up from the bottom. */
    fun markSeenTail() {
        lastSeenTailKey = latestRowKeys.lastOrNull()
    }

    var scrolling by remember { mutableStateOf(false) }

    val atBottom by remember(listState) {
        computedStateOf { !listState.canScrollForward }
    }

    // 触底跟随核心信号：通过长生命周期 snapshotFlow + conflate() 连续观测真实布局与流式更新。
    val latestFollowingForTail by rememberUpdatedState(following)
    val latestRevision by rememberUpdatedState(state.revision)
    val latestDisplayCount by rememberUpdatedState(lazyItems.size)
    LaunchedEffect(listState, sessionKey) {
        snapshotFlow {
            val scrollingNow = listState.isScrollInProgress
            val atBottomNow = !listState.canScrollForward
            val followingNow = latestFollowingForTail
            // 读者在历史消息中自由滚动且未触底时，不订阅 layoutInfo / firstVisibleItemScrollOffset，
            // 彻底消除 60/120Hz 逐像素唤醒与列表布局对象分配；一旦回到最底端或点击回底即刻恢复。
            if (!followingNow && !atBottomNow) {
                TailObservation(
                    revision = latestRevision,
                    renderedCount = latestDisplayCount,
                    poke = tailPoke,
                    totalItems = -1,
                    firstVisibleIndex = -1,
                    firstVisibleOffsetPx = 0,
                    lastVisibleIndex = -1,
                    lastVisibleOffsetPx = 0,
                    lastVisibleSizePx = 0,
                    viewportEndOffsetPx = 0,
                    afterContentPaddingPx = 0,
                    isScrollInProgress = scrollingNow,
                    atBottom = false,
                )
            } else {
                val info = listState.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                // 仅在用户手指真正拖动（scrollingNow）时订阅首行坐标：
                // `requestScrollToItem` 会同步写入 `firstVisibleItemScrollOffset`（未等 layoutInfo 重测），
                // 若在非拖动期订阅该字段，会在同一帧内反复唤醒 snapshotFlow 造成主线程死循环 ANR！
                TailObservation(
                    revision = latestRevision,
                    renderedCount = latestDisplayCount,
                    poke = tailPoke,
                    totalItems = info.totalItemsCount,
                    firstVisibleIndex = if (scrollingNow) listState.firstVisibleItemIndex else -1,
                    firstVisibleOffsetPx = if (scrollingNow) listState.firstVisibleItemScrollOffset else 0,
                    lastVisibleIndex = last?.index ?: -1,
                    lastVisibleOffsetPx = last?.offset ?: 0,
                    lastVisibleSizePx = last?.size ?: 0,
                    viewportEndOffsetPx = info.viewportEndOffset,
                    afterContentPaddingPx = info.afterContentPadding,
                    isScrollInProgress = scrollingNow,
                    atBottom = atBottomNow,
                )
            }
        }.conflate().collect { obs ->
            val wasFollowing = following
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            val decision = tail.onSnapshot(
                TailSnapshot(
                    transcriptRows = transcriptRows,
                    poke = obs.poke,
                    contentRevision = obs.revision.toLong(),
                    viewport = TailViewport(
                        totalItems = info.totalItemsCount,
                        firstVisibleIndex = listState.firstVisibleItemIndex,
                        firstVisibleOffsetPx = listState.firstVisibleItemScrollOffset,
                        lastVisibleIndex = last?.index ?: -1,
                        lastVisibleOffsetPx = last?.offset ?: 0,
                        lastVisibleSizePx = last?.size ?: 0,
                        viewportEndOffsetPx = info.viewportEndOffset,
                        bottomContentPaddingPx = info.afterContentPadding.takeIf { it > 0 } ?: listBottomPadPx,
                        isScrollInProgress = listState.isScrollInProgress,
                        atBottom = !listState.canScrollForward,
                    ),
                ),
            )
            following = decision.following
            if (wasFollowing && !decision.following) markSeenTail()
            val pin = decision.pin
            if (pin != null && !listState.isScrollInProgress) {
                // 不再额外挂起 withFrameNanos：非拖动期未订阅 firstVisibleItemScrollOffset 且
                // TailFollow.PinGuardKey 会去重相同几何签名，直接贴底可消除 1–2 帧跟底滞后与底部溢出闪烁。
                listState.requestScrollToItem(pin.index, pin.offsetPx)
            }
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { inProgress ->
            scrolling = inProgress
            if (inProgress && following) markSeenTail()
        }
    }

    val firstVisibleIndex by remember(listState) {
        computedStateOf { listState.firstVisibleItemIndex }
    }
    val canScrollForward by remember(listState) {
        computedStateOf { listState.canScrollForward }
    }
    val earlierHistory = state.history

    // ------------------------------------------------- the reader's place, by row key
    var anchorKey by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    var anchorFallbackKey by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    var anchorOffset by rememberSaveable(sessionKey) { mutableIntStateOf(0) }
    // Plain non-snapshot holder updated without triggering per-pixel recomposition while scrolling;
    // persisted to rememberSaveable only when scrolling settles or when leaving the screen.
    val liveAnchor = remember(sessionKey) {
        LiveScrollAnchor(
            key = anchorKey,
            fallbackKey = anchorFallbackKey,
            offset = anchorOffset,
        )
    }
    val latestThinkingDefaultExpanded by rememberUpdatedState(thinkingDefaultExpanded)
    val latestToolsExpanded by rememberUpdatedState(toolsExpanded)
    val onToggleStandaloneThinking: (String) -> Unit = remember(sessionKey) {
        { key ->
            val current = expandedThinkingOverrides[key] ?: latestThinkingDefaultExpanded
            expandedThinkingOverrides[key] = !current
            tail.holdOnLocalLayoutToggle()
            RowHeightCache.shared.evict(key)
            expansionRev++
        }
    }
    val onToggleSpineThinking: (String) -> Unit = remember(sessionKey) {
        { key ->
            val current = expandedThinkingOverrides[key] ?: false
            expandedThinkingOverrides[key] = !current
            tail.holdOnLocalLayoutToggle()
            RowHeightCache.shared.evict(key)
            expansionRev++
        }
    }
    val onToggleActivity: (String) -> Unit = remember(sessionKey) {
        { key ->
            val current = expandedActivityOverrides[key] ?: latestToolsExpanded
            expandedActivityOverrides[key] = !current
            tail.holdOnLocalLayoutToggle()
            RowHeightCache.shared.evict(key)
            expansionRev++
        }
    }
    // 分支跳转（/tree navigate）或会话替换后，清空旧分支阅读锚点并重新触底到新分支末尾。
    LaunchedEffect(state.transcriptResetSeq) {
        if (state.transcriptResetSeq > 0L) {
            expandedThinkingOverrides.clear()
            expandedActivityOverrides.clear()
            chatVirtualizer.reset()
            expansionRev++
            liveAnchor.clear()
            anchorKey = null
            anchorFallbackKey = null
            anchorOffset = 0
            lastSeenTailKey = null
            reArmTail()
        }
    }
    fun reveal(row: Int) {
        val targetIndex = if (row == 0) {
            if (lazyItems.isNotEmpty()) 0 else -1
        } else {
            lazyItems.indexOfFirst { it.sourceRowIndex == row }
        }
        if (targetIndex in lazyItems.indices) {
            val k = lazyItems[targetIndex].key
            val fb = lazyItems.getOrNull(targetIndex + 1)?.key
            liveAnchor.set(k, fb, 0)
            anchorKey = k
            anchorFallbackKey = fb
            anchorOffset = 0
            listState.requestScrollToItem(targetIndex, 0)
        }
    }

    var pendingJumpToTrueTop by remember(sessionKey) { mutableStateOf(false) }
    var jumpSawLoading by remember(sessionKey) { mutableStateOf(false) }
    val anchorSettled = remember { mutableStateOf(false) }
    val anchorRows by rememberUpdatedState(lazyItems)
    LaunchedEffect(lazyItems.size, lazyItems.firstOrNull()?.key, pendingJumpToTrueTop) {
        if (pendingJumpToTrueTop) {
            if (lazyItems.isNotEmpty()) {
                reveal(0)
            }
            anchorSettled.value = true
            return@LaunchedEffect
        }
        if (listState.isScrollInProgress || following) {
            anchorSettled.value = true
            return@LaunchedEffect
        }
        val key = liveAnchor.key ?: anchorKey
        if (key != null) {
            val exactIndex = lazyItems.indexOfFirst { it.key == key }
            if (exactIndex >= 0) {
                if (exactIndex != listState.firstVisibleItemIndex) {
                    listState.requestScrollToItem(exactIndex, liveAnchor.offset)
                }
            } else {
                // If index 0 was a same-day DateSeparator merged during head prepend, anchor to
                // the adjacent message row so the viewport stays put instead of jumping to index 0.
                val fallback = liveAnchor.fallbackKey ?: anchorFallbackKey
                val fallbackIndex = if (fallback != null) lazyItems.indexOfFirst { it.key == fallback } else -1
                if (fallbackIndex >= 0 && fallbackIndex != listState.firstVisibleItemIndex) {
                    listState.requestScrollToItem(fallbackIndex, 0)
                    liveAnchor.set(fallback, lazyItems.getOrNull(fallbackIndex + 1)?.key, 0)
                    anchorKey = fallback
                    anchorOffset = 0
                }
            }
        }
        anchorSettled.value = true
    }
    val latestFollowingForAnchor by rememberUpdatedState(following)
    LaunchedEffect(listState, sessionKey) {
        var firstEmission = true
        snapshotFlow {
            val followingNow = latestFollowingForAnchor
            if (followingNow) {
                Triple(true, false, -1)
            } else {
                Triple(false, listState.isScrollInProgress, listState.firstVisibleItemIndex)
            }
        }.distinctUntilChanged().collect { (followingNow, inProgress, index) ->
            if (firstEmission) {
                firstEmission = false
                return@collect
            }
            if (followingNow || !anchorSettled.value || index < 0) return@collect
            val offset = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                listState.firstVisibleItemScrollOffset
            }
            val rows = anchorRows
            val key = rows.getOrNull(index)?.key
            if (key != null) {
                liveAnchor.key = key
                liveAnchor.fallbackKey = rows.getOrNull(index + 1)?.key
            }
            liveAnchor.offset = offset
            if (!inProgress) {
                if (liveAnchor.key != anchorKey) anchorKey = liveAnchor.key
                if (liveAnchor.fallbackKey != anchorFallbackKey) anchorFallbackKey = liveAnchor.fallbackKey
                if (liveAnchor.offset != anchorOffset) anchorOffset = liveAnchor.offset
            }
        }
    }
    androidx.compose.runtime.DisposableEffect(listState, sessionKey) {
        onDispose {
            if (!latestFollowingForAnchor && anchorSettled.value) {
                val idx = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    listState.firstVisibleItemIndex
                }
                val off = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    listState.firstVisibleItemScrollOffset
                }
                val rows = anchorRows
                val key = rows.getOrNull(idx)?.key ?: liveAnchor.key
                if (key != null) {
                    anchorKey = key
                    anchorFallbackKey = rows.getOrNull(idx + 1)?.key ?: liveAnchor.fallbackKey
                    anchorOffset = off
                }
            }
        }
    }

    // Track rows freshly prepended at the head of the transcript so their first layout
    // parses synchronously within budget rather than flashing zero-height above the viewport.
    var freshRowKeys by remember(sessionKey) { mutableStateOf<Set<String>>(emptySet()) }
    var lastHeadKey by remember(sessionKey) { mutableStateOf(lazyItems.firstOrNull()?.key) }
    LaunchedEffect(lazyItems.firstOrNull()?.key, lazyItems.size, state.streaming) {
        val currentHead = lazyItems.firstOrNull()?.key
        val previousHead = lastHeadKey
        lastHeadKey = currentHead
        if (currentHead == null || previousHead == null || currentHead == previousHead) return@LaunchedEffect
        val oldHeadPos = lazyItems.indexOfFirst { it.key == previousHead }
        if (oldHeadPos <= 0) return@LaunchedEffect
        val count = minOf(oldHeadPos, FRESH_ROW_KEYS_MAX)
        val keys = ArrayList<String>(count)
        for (i in 0 until count) {
            keys += lazyItems[i].key
        }
        if (keys.isNotEmpty()) {
            freshRowKeys = freshRowKeysAfter(freshRowKeys, keys, FRESH_ROW_KEYS_MAX)
        }
    }
    var restoring by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        restoring = false
    }

    LaunchedEffect(scrolling) {
        if (scrolling && pendingJumpToTrueTop) {
            pendingJumpToTrueTop = false
            jumpSawLoading = false
        }
    }
    LaunchedEffect(
        pendingJumpToTrueTop,
        earlierHistory?.loading,
        earlierHistory?.hasEarlier,
        earlierHistory?.stop,
        displayRows.firstOrNull()?.key,
    ) {
        if (!pendingJumpToTrueTop) return@LaunchedEffect
        val h = earlierHistory
        if (h?.loading == true) {
            jumpSawLoading = true
            return@LaunchedEffect
        }
        val finished = h == null || !h.hasEarlier || h.stop != null || jumpSawLoading
        if (finished) {
            if (displayRows.isNotEmpty()) {
                reveal(0)
            }
            pendingJumpToTrueTop = false
            jumpSawLoading = false
        }
    }

    // Silent near-top SDK auto-pagination: only fires on giant sessions (> 240 entries or > 6 MiB)
    // once scrolling settles near the head of the currently loaded branch.
    LaunchedEffect(firstVisibleIndex, scrolling, earlierHistory, pendingJumpToTrueTop) {
        if (!pendingJumpToTrueTop && !scrolling && firstVisibleIndex <= 4 && earlierHistory != null && earlierHistory.hasEarlier) {
            session.expandEarlierHistory()
        }
    }

    LaunchedEffect(searchMatchesSeq, searchCursor) {
        val matches = searchMatches.value.ordered
        val index = matches.getOrNull(searchCursor.coerceIn(0, (matches.size - 1).coerceAtLeast(0)))
        if (index != null) {
            pauseTail()
            reveal(index)
        }
    }

    // `set_editor_text`: an extension owns the composer content until the user
    // types again, so the fill is applied once and then consumed. Consuming is
    // load-bearing — this effect is keyed on the sequence, but leaving and
    // re-entering the destination re-runs it, and a stale fill would silently
    // overwrite whatever the user typed in the meantime.
    val retryKey = (state.transcript.lastOrNull() as? app.pi.protocol.ErrorText)?.key?.takeIf { !state.streaming }
    val messageActions = remember(session, state.streaming, retryKey) {
        app.pi.ui.chat.MessageActions(
            quote = session::quoteIntoComposer,
            continueFrom = session::continueFromMessage,
            label = session::labelMessage,
            hideFromContext = session::hideMessageFromContext,
            streaming = state.streaming,
            retryKey = retryKey,
            retry = session::retryLastPrompt,
        )
    }
    val themePalette = PiTheme.palette
    val activeTheme by session.theme.collectAsStateWithLifecycle()
    // 键是「引擎在不在」而不是引擎状态本身：Busy/Ready 每个回合都在切，推色板会让宿主重绘全部表面。
    val engineUp = state.engine == app.pi.engine.PiEngineSession.EngineState.Ready ||
        state.engine == app.pi.engine.PiEngineSession.EngineState.Busy
    LaunchedEffect(themePalette, activeTheme.name, engineUp) {
        if (engineUp) {
            session.pushExtensionPalette(themePalette.toExtensionPalette(), activeTheme.name)
        }
    }

    val fill = state.composerFill
    LaunchedEffect(fill?.seq) {
        if (fill != null) {
            if (!(fill.onlyIfEmpty && draft.isNotBlank())) {
                if (fill.append) {
                    val start = draftSelection.min.coerceIn(0, draft.length)
                    val end = draftSelection.max.coerceIn(start, draft.length)
                    val next = draft.substring(0, start) + fill.text + draft.substring(end)
                    setDraftWithCursor(next, start + fill.text.length)
                } else {
                    setDraftWithCursor(fill.text, fill.text.length)
                }
                historyIndex = -1
            }
            session.consumeComposerFill(fill.seq)
        }
    }

    // 上下文用量现已直接由 SDK Host 的 `state` 快照流实时推给 `PiSessionViewModel`（`stateStore`），
    // 不再需要旧 RPC 时代的 `delay(700)` 延迟补读 `get_session_stats`。

    // The `@` mention list. pi looks its candidates up on every keystroke of the
    // token, debounced by 20 ms (`packages/tui/src/components/editor.ts:251`); here
    // each lookup is a guest process (see `ui/chat/PiMentionSource.kt`), so the
    // debounce is deliberately longer. That delays the list, it does not change what
    // the list contains: the query that runs is the one whose result is still wanted,
    // because `session.requestMentions` drops every superseded answer.
    val caret = draftSelection.end.coerceIn(0, draft.length)
    val mentionPrefix = PiFileMentions.prefixOf(draft.substring(0, caret))
    // 命令名写完（出现空格）之后：给用法提示，扩展声明了补全的就去要候选。
    val argContext = remember(draft, state.commands) { argumentContextOf(draft, state.commands) }
    LaunchedEffect(argContext?.command?.name, argContext?.prefix) {
        val ctx = argContext
        if (ctx == null || !ctx.command.completes) {
            session.dismissArgCompletions()
        } else {
            delay(ARG_COMPLETION_DEBOUNCE_MS)
            session.requestArgCompletions(ctx.command.name, ctx.prefix)
        }
    }
    LaunchedEffect(mentionPrefix) {
        if (mentionPrefix == null) {
            session.dismissMentions()
        } else {
            delay(MENTION_DEBOUNCE_MS)
            session.requestMentions(mentionPrefix)
        }
    }
    // 扩展通过 `ctx.ui.addAutocompleteProvider` 注册的自动补全：在 `/` 命令、`@` 提及未占屏时按真实光标防抖查询。
    val extAutocompleteEligible = state.ext.autocompleteCount > 0 &&
        draft.isNotEmpty() &&
        paletteQueryOf(draft) == null &&
        argContext == null &&
        mentionPrefix == null
    LaunchedEffect(draft, caret, extAutocompleteEligible) {
        if (!extAutocompleteEligible) {
            session.dismissExtensionAutocomplete()
        } else {
            delay(ARG_COMPLETION_DEBOUNCE_MS)
            session.requestExtensionAutocomplete(draft, caret)
        }
    }

    // The follow itself is the single `LaunchedEffect(listState)` above; nothing
    // below this line decides anything about it, except the two jumps and the FAB
    // that *pause* and *re-arm* it explicitly.

    // `/import <path.jsonl>` (`interactive-mode.ts:6107-6119`). pi's TUI asks for a
    // path in its editor; a phone has no path to type, so the palette row opens the
    // document picker instead, and the ViewModel copies the picked file into pi's
    // session directory and switches to it. Unconditional, as Compose requires of
    // `rememberLauncherForActivityResult`, and declared before `pick` uses it.
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // A null uri is the user backing out of the picker, not a failure.
        if (uri != null) session.importSession(uri)
    }

    // Where the export row's two delivery calls run. Both touch the filesystem
    // (read the artifact; MediaStore/binder for the sink), so neither belongs on the
    // frame thread; the scope only decides *that* they run, not which thread.
    val exportScope = rememberCoroutineScope()

    // A command the palette offers: pi's own dispatch rule (`agent-session.ts`
    // `prompt` → extension command → skill → template) for anything pi owns, and
    // the app's native implementation for pi's built-ins, which pi's TUI also
    // implements client-side (`interactive-mode.ts` `setupEditorSubmitHandler`).
    fun perform(action: ChatAction, command: PiSlashCommand? = null, args: String = "") {
        when (action) {
            ChatAction.Prompt -> command?.let { session.runPromptCommand(it, args) }
            ChatAction.PickFork -> {
                session.refreshForkMessages()
                sheet = ChatSheet.Fork
            }
            ChatAction.CloneSession -> session.cloneSession()
            // `/export <path>`: pi picks the writer from the extension
            // (`interactive-mode.ts:6062-6066`), and so does the ViewModel.
            ChatAction.ExportSession -> session.exportSession(args.takeIf { it.isNotBlank() })
            ChatAction.ShareSession -> session.shareSession(args.takeIf { it.isNotBlank() }) { exported ->
                exportScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        app.pi.ui.chat.SessionExportDelivery.share(context, exported)
                    }
                    session.notifyUser(result.sentence, warning = result.warning)
                }
            }
            ChatAction.CopyLastAssistant -> copyLastAssistant(session, context)
            // `/name <名字>` renames outright, exactly as pi does
            // (`interactive-mode.ts:6193-6207`); the dialog is for the bare `/name`,
            // where there is nothing to apply yet. The argument was silently dropped
            // here — twice, in fact, because the first fix was lost in a later
            // rewrite of this function — so it is worth saying out loud: this arm
            // reads `args`.
            ChatAction.RenameSession -> if (args.isNotBlank()) {
                session.renameSession(args)
            } else {
                sheet = ChatSheet.Rename
            }
            ChatAction.Compact -> session.compact(args.takeIf { it.isNotBlank() })
            // `/import`: pi takes a path argument, a phone takes a picked document.
            // Any argument is ignored — there is no path to type — and the picker's
            // cancel is the "cancelled" answer rather than an error.
            // pi's `/import <path.jsonl>` takes a path (`interactive-mode.ts:6108`).
            // This app's import cannot honour one: `prepareImport`
            // (`PiSessionViewModel.kt`) reads a picked **document** through
            // `contentResolver.openInputStream`, and a typed path names a file in the
            // *guest*, which the app's own reader has no entry point for. So the
            // picker opens — and the argument is **said to be ignored** rather than
            // dropped in silence, which is the one option that is never acceptable.
            // `/import [path]`：带路径参数时直传官方 `session.import`（支持相对当前工作区或绝对路径）；无参数则开系统文件选择器。
            ChatAction.ImportSession -> {
                if (args.isNotBlank()) {
                    session.importSessionPath(args.trim())
                } else {
                    importPicker.launch("*/*")
                }
            }
            // 以下都是 pi 的内建命令在手机上的做法：打开对应的界面，或直接执行。每一项都和
            // 「⋯」菜单 / 顶栏里的同名入口走同一个函数，不另起一套。
            ChatAction.OpenSettings -> {
                when (command?.name) {
                    "scoped-models" -> session.requestNav(NavRequest.SettingsFocus("hub:scoped-models"))
                    "login" -> session.requestNav(
                        NavRequest.SettingsFocus(
                            if (args.isNotBlank()) "hub:models:${args.trim()}" else "hub:models",
                        ),
                    )
                    else -> {
                        command?.let { CLIENT_BUILTINS[it.name]?.note }?.let { session.notifyUser(it) }
                        onOpenSettings()
                    }
                }
            }
            ChatAction.OpenTerminal -> session.requestNav(NavRequest.Terminal)
            // `/model <引用>`：精确匹配直接切，否则开选择器并预填（interactive-mode.js handleModelCommand）。
            ChatAction.PickModel -> if (args.isNotBlank()) {
                session.refreshModels()
                session.runModelCommand(args.trim()) { sheet = ChatSheet.Model }
            } else {
                session.seedModelPicker("")
                session.refreshModels()
                sheet = ChatSheet.Model
            }
            ChatAction.CycleModel -> session.cycleModel()
            // `/thinking <level>`：对齐官方 interactive-mode.ts，带参数直接切等级，无参数开选择器。
            ChatAction.PickThinking -> {
                val wanted = args.trim().lowercase()
                if (wanted.isNotEmpty()) {
                    val levels = state.meta.thinkingLevels
                    val matched = levels.firstOrNull { it.equals(wanted, ignoreCase = true) }
                    if (matched != null) {
                        session.setThinkingLevel(matched)
                    } else if (levels.isEmpty()) {
                        session.setThinkingLevel(wanted)
                    } else {
                        session.notifyUser(
                            tr(
                                "无效思考等级「$args」，当前模型支持：${levels.joinToString(", ")}",
                                "Invalid thinking level \"$args\". Available: ${levels.joinToString(", ")}",
                            ),
                            warning = true,
                        )
                    }
                } else {
                    if (state.meta.thinkingLevels.isEmpty()) session.refreshThinkingLevels()
                    sheet = ChatSheet.Thinking
                }
            }
            ChatAction.OpenTree -> session.requestNav(NavRequest.SessionTree)
            ChatAction.SessionStats -> {
                session.refreshStats()
                sheet = ChatSheet.Stats
            }
            ChatAction.NewSession -> session.newSession()
            ChatAction.OpenSessions -> onOpenSessions()
            ChatAction.ReloadResources -> session.reloadResources()
            ChatAction.BugReport -> session.generateBugReport(args.takeIf { it.isNotBlank() }) { text ->
                clipboardManager.copy(text)
                session.notifyUser(
                    tr(
                        "问题报告已复制（${text.length} 字），可以直接粘贴发给 pi 开发者。",
                        "Bug report copied (${text.length} chars). You can paste it directly to share with pi developers.",
                    ),
                )
            }
            ChatAction.ContextUsage -> {
                session.refreshStats()
                sheet = ChatSheet.Context
            }
            ChatAction.ToolsSheet -> sheet = ChatSheet.Tools
            ChatAction.ViewSystemPrompt -> sheet = ChatSheet.SystemPrompt
            ChatAction.ShowChangelog -> sheet = ChatSheet.Changelog
            ChatAction.ShowTrust -> session.openProjectTrustPrompt()
            ChatAction.Logout -> if (args.isNotBlank()) {
                session.logoutProvider(args.trim())
            } else {
                sheet = ChatSheet.Logout
            }
            ChatAction.Unsupported ->
                session.notifyUser(unsupportedReason(command?.name.orEmpty()), warning = true)
        }
    }

    /** 命令面板点了一行 / 手敲了 `/name args`。 */
    fun pick(command: PiSlashCommand, args: String) = perform(command.action, command, args)

    val jumpPrompt: (Boolean) -> Unit = { forward ->
        val firstFull = listState.firstVisibleItemIndex
        val currentDisplayRow = lazyItems.getOrNull(firstFull)?.sourceRowIndex ?: 0
        val target = if (forward) {
            userRowIndices().firstOrNull { it > currentDisplayRow }
        } else {
            userRowIndices().lastOrNull { it < currentDisplayRow }
        }
        target?.let { row ->
            pauseTail()
            reveal(row)
        }
    }
    val visibleHeader = state.ext.header?.takeIf { app.pi.ui.extension.HIDE_KEY_HEADER !in hiddenWidgetSet }
    val emptyTranscript = displayRows.none { row ->
        row !is ChatRow.Single || row.item !is DateSeparator
    }

    // 单手右滑快开会话抽屉：起始于左半屏 24dp..48% 宽（严格避开系统边缘返回手势），
    // 仅在 Main 通道未被横向代码块/表格或纵向列表消费时触发，零状态分配、零重组开销。
    val openSessionsLatest by rememberUpdatedState(onOpenSessions)
    val chatSwipeHaptic = LocalHapticFeedback.current
    val swipeEdgeGuardPx = with(density) { 24.dp.toPx() }
    val swipeTriggerPx = with(density) { 64.dp.toPx() }

    // 全高无界聊天画布：从屏幕最顶端（状态栏下方）一路铺到最底端（手势条区域），
    // 上下双侧采用零模糊 120Hz 丝滑渐变遮罩 + 悬浮陶瓷精工胶囊/输入框，零离屏录屏开销。
    Box(
        Modifier
            .fillMaxSize()
            .imePadding()
            .clipToBounds()
            .pointerInput(swipeEdgeGuardPx, swipeTriggerPx) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Main)
                    val startX = down.position.x
                    val maxStartX = size.width * 0.48f
                    if (startX < swipeEdgeGuardPx || startX > maxStartX) return@awaitEachGesture
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.changes.size > 1) return@awaitEachGesture
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: return@awaitEachGesture
                        if (!change.pressed || change.isConsumed) return@awaitEachGesture
                        val dx = change.position.x - down.position.x
                        val dy = change.position.y - down.position.y
                        if (dx < -slop) return@awaitEachGesture
                        if (abs(dy) > slop && abs(dy) > dx * 0.9f) return@awaitEachGesture
                        if (dx >= swipeTriggerPx && dx > abs(dy) * 1.6f) {
                            change.consume()
                            focus.clearFocus(force = true)
                            keyboard?.hide()
                            chatSwipeHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            openSessionsLatest()
                            return@awaitEachGesture
                        }
                    }
                }
            },
    ) {
            var listViewportHeightPx by remember { mutableIntStateOf(0) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(pageBackground)
            ) {
            if (emptyTranscript) {
                ChatEmptyWelcome(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = topChromeHeightDp, bottom = dockHeightDp),
                )
            } else {
            val sharedToolRenderer = remember(renderRev, session) {
                app.pi.ui.extension.ToolRenderer { item, expanded -> session.toolRenderer.render(item, expanded) }
            }
            val sharedEntryRenderer = remember(renderRev, session) {
                app.pi.ui.extension.EntryRenderer { item, expanded -> session.entryRenderer.render(item, expanded) }
            }
            val sharedMessageRenderer = remember(renderRev, session) {
                app.pi.ui.extension.MessageRenderer { item, expanded -> session.messageRenderer.render(item, expanded) }
            }
            val sharedThinkingLabel = remember(state.ext.thinkingLabel) {
                state.ext.thinkingLabel?.let { app.pi.ui.extension.chromeText(it).trim() }?.takeIf { it.isNotEmpty() }
            }
            val onBranchClick: (app.pi.protocol.BranchSummary) -> Unit = remember(session) {
                { session.requestNav(NavRequest.SessionTree) }
            }
            val onImageClick: (List<PiImage>, Int) -> Unit = remember {
                { images, index ->
                    if (images.isNotEmpty()) {
                        viewedGallery = ViewedGallery.Static(images, index.coerceIn(0, images.lastIndex))
                    }
                }
            }
            val singleImageClick: (PiImage) -> Unit = remember(onImageClick) {
                { img -> onImageClick(listOf(img), 0) }
            }
            val latestLazyItems by rememberUpdatedState(lazyItems)
            LaunchedEffect(listState) {
                // Observe only `firstVisibleItemIndex` (changes strictly on item-boundary crossings,
                // NOT every pixel frame like `layoutInfo`), and read `lastVisible` without snapshot
                // subscription so scrolling pays zero 60/120 Hz flow wakeup overhead.
                snapshotFlow { listState.firstVisibleItemIndex }
                    .distinctUntilChanged()
                    .collectLatest { firstIdx ->
                        val items = latestLazyItems
                        if (items.isEmpty()) return@collectLatest
                        val lastIdx = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                        } ?: firstIdx
                        val texts = buildList(4) {
                            fun maybeAdd(idx: Int) {
                                if (size >= 4 || idx !in items.indices) return
                                val t = when (val item = items[idx]) {
                                    is LazyChatItem.Row -> {
                                        when (val single = (item.row as? ChatRow.Single)?.item) {
                                            is AssistantText -> if (!single.streaming) single.text else null
                                            is UserMessage -> single.text
                                            else -> null
                                        }
                                    }

                                    is LazyChatItem.ThinkingChunk -> if (!item.isLiveTail) item.text else null
                                    is LazyChatItem.AssistantChunk -> if (!item.isLiveTail) item.text else null
                                    else -> null
                                }
                                if (
                                    !t.isNullOrEmpty() &&
                                    t.length in PI_MARKDOWN_PREWARM_MIN_CHARS..PI_MARKDOWN_PREWARM_MAX_CHARS &&
                                    !hasPiMarkdownDocCached(t)
                                ) {
                                    add(t)
                                }
                            }
                            for (offset in 1..4) {
                                maybeAdd(firstIdx - offset)
                                maybeAdd(lastIdx + offset)
                                if (size >= 4) break
                            }
                        }
                        if (texts.isNotEmpty()) {
                            withContext(Dispatchers.Default) {
                                for (t in texts) {
                                    coroutineContext.ensureActive()
                                    prewarmPiMarkdownDoc(t)
                                }
                            }
                        }
                    }
            }
            val listTopInWindowRef = remember { floatArrayOf(0f) }
            val latestFollowing by rememberUpdatedState(following)
            val latestTopChromePx by rememberUpdatedState(topChromeHeightPx.toFloat())
            val viewportTopCompensator = remember(listState) {
                var lastBaseIndex = -1
                var lastBaseOffset = -1
                var lastBatchNanos = 0L
                var pendingDeltaPx = 0
                { blockBottomInWindowPx: Float, deltaHeightPx: Int ->
                    // 仅当发生高度变化的异步块完全位于可视正文区顶缘（悬浮顶栏下方）之上，
                    // 且当前处于非触底、非拖动、首行已向上滚出一截（firstVisibleItemScrollOffset > 0）时，
                    // 同向累积平移偏移量（同一布局帧内多个富块同时定稿时累加，避免后一次覆盖前一次），
                    // 锁定正在阅读的下半部分（如表格）像素位置不跳屏。
                    val visibleTopPx = listTopInWindowRef[0] + latestTopChromePx + 4f
                    if (
                        deltaHeightPx != 0 &&
                        blockBottomInWindowPx <= visibleTopPx &&
                        !latestFollowing &&
                        !listState.isScrollInProgress
                    ) {
                        val (baseIndex, baseOffset) = androidx.compose.runtime.snapshots.Snapshot
                            .withoutReadObservation {
                                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                            }
                        if (baseOffset > 0) {
                            val nowNanos = System.nanoTime()
                            val sameBatch = baseIndex == lastBaseIndex &&
                                baseOffset == lastBaseOffset &&
                                (nowNanos - lastBatchNanos) < 16_000_000L
                            if (sameBatch) {
                                pendingDeltaPx += deltaHeightPx
                            } else {
                                lastBaseIndex = baseIndex
                                lastBaseOffset = baseOffset
                                pendingDeltaPx = deltaHeightPx
                            }
                            lastBatchNanos = nowNanos
                            val targetOffset = (baseOffset + pendingDeltaPx).coerceAtLeast(0)
                            if (targetOffset != baseOffset) {
                                listState.requestScrollToItem(baseIndex, targetOffset)
                            }
                        }
                    }
                }
            }
            val typographyProfile = prefs.typographyProfile
            val searchHitsNow = searchMatches.value
            val currentMatchSourceRow = if (searchHitsNow.ordered.isNotEmpty()) {
                searchHitsNow.ordered.getOrNull(searchCursor) ?: -1
            } else {
                -1
            }
            CompositionLocalProvider(
                app.pi.ui.extension.LocalToolRenderer provides sharedToolRenderer,
                app.pi.ui.extension.LocalOverriddenNativeTools provides state.overriddenNativeTools,
                app.pi.ui.extension.LocalEntryRenderer provides sharedEntryRenderer,
                app.pi.ui.extension.LocalMarkdownTransform provides session.markdownTransform,
                app.pi.ui.extension.LocalMessageRenderer provides sharedMessageRenderer,
                app.pi.ui.chat.LocalMessageActions provides messageActions,
                app.pi.ui.blocks.LocalThinkingLabel provides sharedThinkingLabel,
                app.pi.ui.render.LocalViewportTopCompensator provides viewportTopCompensator,
            ) {
            LazyColumn(
                state = listState,
                cacheWindow = remember {
                    androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(
                        aheadFraction = 0.6f,
                        behindFraction = 0.25f,
                    )
                },
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { listViewportHeightPx = it.height }
                    .onGloballyPositioned { coords ->
                        listTopInWindowRef[0] = coords.positionInWindow().y
                    },
                contentPadding = PaddingValues(
                    start = PiSpacing.pageHorizontal,
                    end = PiSpacing.pageHorizontal,
                    top = topChromeHeightDp + 8.dp,
                    bottom = listBottomPad,
                ),
                verticalArrangement = Arrangement.Top,
            ) {
                itemsIndexed(
                    lazyItems,
                    key = { _, item -> item.key },
                    contentType = { _, item ->
                        when (item) {
                            is LazyChatItem.Row -> when (val row = item.row) {
                                is ChatRow.Single -> row.item::class
                                is ChatRow.ActivityGroup -> ChatRow.ActivityGroup::class
                            }

                            is LazyChatItem.ThinkingHeader -> if (item.inActivityGroup != null) "v_think_hdr_spine" else "v_think_hdr"
                            is LazyChatItem.ThinkingChunk -> if (item.inActivityGroup != null) "v_think_chunk_spine" else "v_think_chunk"
                            is LazyChatItem.AssistantChunk -> "v_asst_chunk"
                            is LazyChatItem.ActivityHeader -> "v_act_hdr"
                            is LazyChatItem.ActivityStep -> item.child::class
                        }
                    },
                ) { index, lazyItem ->
                    val topPad = lazyItem.topGap?.let { typographyProfile.gapFor(it) } ?: 0.dp
                    val isMatch = searchHitsNow.present.contains(lazyItem.sourceRowIndex)
                    val isCurrentMatch = isMatch && currentMatchSourceRow == lazyItem.sourceRowIndex
                    val highlightModifier = when {
                        isCurrentMatch -> Modifier
                            .border(1.5.dp, PiTheme.palette.borderAccent, PiShapes.card)
                            .background(PiTheme.palette.searchMatchBg, PiShapes.card)

                        isMatch -> Modifier.background(PiTheme.palette.searchMatchBg, PiShapes.card)
                        else -> Modifier
                    }
                    val sliceModifier = (if (topPad > 0.dp) Modifier.padding(top = topPad) else Modifier)
                        .then(highlightModifier)

                    when (lazyItem) {
                        is LazyChatItem.ThinkingChunk -> {
                            // 零锚点/零高度缓存/零 displayRows 捕获：已定稿 chunk 100% Compose Skipping。
                            ThinkingVirtualChunkSlice(
                                slice = lazyItem,
                                modifier = sliceModifier,
                            )
                        }

                        is LazyChatItem.AssistantChunk -> {
                            AssistantVirtualChunkSlice(
                                slice = lazyItem,
                                resolveAssistantTarget = resolveAssistantTarget,
                                onImageClick = singleImageClick,
                                modifier = sliceModifier,
                            )
                        }

                        is LazyChatItem.ThinkingHeader -> {
                            ThinkingVirtualHeaderSlice(
                                slice = lazyItem,
                                onToggle = if (lazyItem.inActivityGroup != null) {
                                    onToggleSpineThinking
                                } else {
                                    onToggleStandaloneThinking
                                },
                                modifier = sliceModifier,
                            )
                        }

                        is LazyChatItem.ActivityHeader -> {
                            ActivityGroupVirtualHeaderSlice(
                                slice = lazyItem,
                                onToggle = onToggleActivity,
                                modifier = sliceModifier,
                            )
                        }

                        is LazyChatItem.ActivityStep -> {
                            val rowAnchor = remember(listState, index, lazyItem.key) {
                                TranscriptRowAnchor(
                                    listState = listState,
                                    index = index,
                                    isFollowing = { latestFollowing },
                                    onLocalLayoutToggle = { tail.holdOnLocalLayoutToggle() },
                                    onEvictHeight = { RowHeightCache.shared.evict(lazyItem.key) },
                                )
                            }
                            CompositionLocalProvider(LocalTranscriptRowAnchor provides rowAnchor) {
                                ActivityGroupVirtualStepSlice(
                                    slice = lazyItem,
                                    hideThinking = prefs.hideThinkingBlock,
                                    showBilledCost = prefs.showCompactionCostNotices,
                                    showTimestamps = prefs.showTimestamps,
                                    onBranchClick = onBranchClick,
                                    onForkFromMessage = onForkFromMessage,
                                    onImageClick = onImageClick,
                                    onToggleThinking = onToggleSpineThinking,
                                    nowMs = if (lazyItem.child is ToolCall && lazyItem.child.status == ToolStatus.Pending) {
                                        nowMs
                                    } else {
                                        null
                                    },
                                    pairedDiff = (lazyItem.child as? ToolCall)?.let { pairedDiffByCallId[it.toolCallId] },
                                    modifier = sliceModifier,
                                )
                            }
                        }

                        is LazyChatItem.Row -> {
                            val row = lazyItem.row
                            val singleItem = (row as? ChatRow.Single)?.item
                            val streamingRow = (singleItem as? AssistantText)?.streaming == true ||
                                (singleItem as? ThinkingBlock)?.streaming == true ||
                                (row as? ChatRow.ActivityGroup)?.summary?.isRunning == true
                            val itemText = when (singleItem) {
                                is AssistantText -> singleItem.text
                                is UserMessage -> singleItem.text
                                is ThinkingBlock -> singleItem.text
                                else -> null
                            }
                            val hasMarkdownContent = !streamingRow &&
                                (singleItem is AssistantText || singleItem is UserMessage) &&
                                !itemText.isNullOrBlank()
                            val enteringFromAbove = androidx.compose.runtime.snapshots.Snapshot
                                .withoutReadObservation { index <= listState.firstVisibleItemIndex }
                            val itemCharCount = itemText?.length ?: 0
                            val docCached = !itemText.isNullOrEmpty() && hasPiMarkdownDocCached(itemText)
                            val allowSyncFromAbove = enteringFromAbove &&
                                !docCached &&
                                itemCharCount <= 16_384 &&
                                piMarkdownParseBudget.allow(System.nanoTime())
                            val immediateMarkdown = !streamingRow && (
                                allowSyncFromAbove || (
                                    RowHeightCache.shared.of(row.key) == null &&
                                        (row.key in freshRowKeys || restoring) &&
                                        piMarkdownParseBudget.allow(System.nanoTime())
                                    )
                                )
                            val syncReadyOnFrame0 = !hasMarkdownContent ||
                                docCached ||
                                immediateMarkdown ||
                                itemCharCount <= app.pi.ui.render.PI_MARKDOWN_SYNC_SETTLED_LIMIT
                            val markdownParsed = remember(row.key) { mutableStateOf(syncReadyOnFrame0) }
                            val onMarkdownParsed: () -> Unit = remember(markdownParsed) { { markdownParsed.value = true } }
                            val rowModifier = sliceModifier.rememberedRowHeight(
                                rowKey = row.key,
                                contentReady = markdownParsed.value,
                                hasMarkdown = hasMarkdownContent,
                            )
                            val rowAnchor = remember(listState, index, row.key) {
                                TranscriptRowAnchor(
                                    listState = listState,
                                    index = index,
                                    isFollowing = { latestFollowing },
                                    onLocalLayoutToggle = { tail.holdOnLocalLayoutToggle() },
                                    onEvictHeight = { RowHeightCache.shared.evict(row.key) },
                                )
                            }
                            CompositionLocalProvider(
                                LocalTranscriptRowAnchor provides rowAnchor,
                                LocalPiMarkdownImmediate provides immediateMarkdown,
                                LocalPiMarkdownParsed provides if (markdownParsed.value) null else onMarkdownParsed,
                            ) {
                                when (row) {
                                    is ChatRow.Single -> BlockRenderer(
                                        item = row.item,
                                        modifier = rowModifier,
                                        hideThinking = prefs.hideThinkingBlock,
                                        thinkingDefaultExpanded = thinkingDefaultExpanded,
                                        toolsDefaultExpanded = toolsExpanded,
                                        showBilledCost = prefs.showCompactionCostNotices,
                                        showTimestamps = prefs.showTimestamps,
                                        onBranchClick = onBranchClick,
                                        onForkFromMessage = onForkFromMessage,
                                        onImageClick = onImageClick,
                                        nowMs = if (row.item is ToolCall && row.item.status == ToolStatus.Pending) nowMs else null,
                                        pairedDiff = (row.item as? ToolCall)?.let { pairedDiffByCallId[it.toolCallId] },
                                        onToggleThinking = onToggleStandaloneThinking,
                                    )

                                    is ChatRow.ActivityGroup -> {
                                        val toggleGroup = remember(row.key, onToggleActivity) {
                                            { onToggleActivity(row.key) }
                                        }
                                        ActivityGroupBlock(
                                            group = row,
                                            pairedDiffByCallId = pairedDiffByCallId,
                                            modifier = rowModifier,
                                            hideThinking = prefs.hideThinkingBlock,
                                            defaultExpanded = toolsExpanded,
                                            showBilledCost = prefs.showCompactionCostNotices,
                                            showTimestamps = prefs.showTimestamps,
                                            onBranchClick = onBranchClick,
                                            onForkFromMessage = onForkFromMessage,
                                            onImageClick = onImageClick,
                                            nowMs = if (row.summary.hasPendingTool) nowMs else null,
                                            onToggleOverride = toggleGroup,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }

            }

            // Subtle top status capsule: shown ONLY while fetching an older active-branch page on
            // giant sessions (> 120 entries / > 6 MiB) or when a fetch failed and can be retried.
            // Floating outside LazyColumn so item indices and key anchoring are never disturbed.
            androidx.compose.animation.AnimatedVisibility(
                visible = earlierHistory?.showsTopStatus == true,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(150)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topChromeHeightDp + 8.dp, start = PiSpacing.pageHorizontal, end = PiSpacing.pageHorizontal),
            ) {
                HistoryLoadStatusPill(
                    loading = earlierHistory?.loading == true,
                    errorReason = earlierHistory?.stop?.reason,
                    onRetry = { session.expandEarlierHistory() },
                )
            }

            // 「回到顶部」：按真实距顶距离 + 迟滞判断，彻底摆脱旧版 `visibleItemsInfo.size` 随流式末行
            // 变高而抖动、或单条超长回复永远不出现按钮的问题；且完全不订阅 layoutInfo，零逐帧开销。
            var showUp by remember(listState, sessionKey) { mutableStateOf(false) }
            val fallbackViewportPx = with(density) { 700.dp.roundToPx() }
            val latestViewportHeightPx by rememberUpdatedState(listViewportHeightPx)
            LaunchedEffect(listState, sessionKey) {
                snapshotFlow {
                    val canBack = listState.canScrollBackward
                    val first = listState.firstVisibleItemIndex
                    val offsetBucket = if (first <= 2) listState.firstVisibleItemScrollOffset shr 6 else 0
                    Triple(canBack, first, offsetBucket)
                }.distinctUntilChanged().collect { (canBack, first, offsetBucket) ->
                    showUp = shouldShowScrollToTop(
                        currentlyShown = showUp,
                        canScrollBackward = canBack,
                        firstVisibleIndex = first,
                        firstVisibleOffsetPx = offsetBucket shl 6,
                        viewportHeightPx = latestViewportHeightPx.takeIf { it > 0 } ?: fallbackViewportPx,
                    )
                }
            }

            // 底部零模糊 120Hz 丝滑渐变遮罩：
            // 柔和渐隐严格落在输入框正上方 14dp 呼吸带内，输入框整个区域保持 100% 纯实底色，
            // 从几何上彻底消除流式触底生长瞬间文字或卡片边缘刷出 resting 底线/输入框背后的视觉溢出。
            val edgeFeather = 14.dp
            val bottomScrimHeight = dockHeightDp + edgeFeather
            val bottomSolidFraction = (edgeFeather / bottomScrimHeight).coerceIn(0.08f, 0.45f)
            PiEdgeScrim(
                isTop = false,
                color = pageBackground,
                solidAtFraction = bottomSolidFraction,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(bottomScrimHeight),
            )

            val showDown = !following && (canScrollForward || unseenRows > 0)
            var scrollButtonsDimmed by remember { mutableStateOf(false) }
            LaunchedEffect(scrolling, unseenRows, showUp, showDown) {
                if (scrolling || unseenRows > 0 || (!showUp && !showDown)) {
                    scrollButtonsDimmed = false
                } else {
                    kotlinx.coroutines.delay(2200)
                    scrollButtonsDimmed = true
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = showUp || showDown,
                enter = fadeIn() + scaleIn(initialScale = 0.85f),
                exit = fadeOut() + scaleOut(targetScale = 0.85f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 4.dp, bottom = dockHeightDp + 4.dp),
            ) {
                Column(
                    modifier = Modifier.padding(6.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showUp) {
                        ScrollArrowButton(
                            icon = PiIcons.ChevronUp,
                            label = tr("回到顶部", "Scroll to top"),
                            dimmed = scrollButtonsDimmed,
                            onClick = {
                                pauseTail()
                                if (earlierHistory != null && earlierHistory.hasEarlier) {
                                    jumpSawLoading = false
                                    pendingJumpToTrueTop = true
                                    reveal(0)
                                    session.loadAllEarlierHistory()
                                } else {
                                    jumpSawLoading = false
                                    pendingJumpToTrueTop = false
                                    reveal(0)
                                }
                            },
                        )
                    }
                    if (showDown) {
                        ScrollArrowButton(
                            icon = PiIcons.ChevronDown,
                            label = tr("回到最新", "Jump to latest"),
                            unreadCount = unseenRows,
                            dimmed = scrollButtonsDimmed,
                            onClick = {
                                reArmTail()
                                if (lazyItems.isNotEmpty()) {
                                    listState.requestScrollToItem(
                                        lazyItems.lastIndex,
                                        app.pi.ui.chat.PIN_TO_END_PX,
                                    )
                                }
                            },
                        )
                    }
                }
            }
            }

            // 顶部零模糊 120Hz 丝滑渐变遮罩：与底部镜像呼应，状态栏与悬浮胶囊背后平滑过渡。
            val statusTopDp = with(density) { statusTopPx.toDp() }
            val topFeather = 22.dp
            val topScrimHeight = (topChromeHeightDp + topFeather).coerceAtLeast(statusTopDp + 44.dp)
            PiEdgeScrim(
                isTop = true,
                color = pageBackground,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(topScrimHeight),
            )

            // 悬浮顶部双胶囊 + 可选查找浮条 + 扩展 header（高度实时回写给列表顶部留白，首条消息永远零遮挡）
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .onSizeChanged { size ->
                        if (size.height > 0 && size.height != topChromeHeightPx) {
                            topChromeHeightPx = size.height
                        }
                    },
            ) {
                val latestPerform = rememberUpdatedState<(ChatAction) -> Unit> { perform(it) }
                val stableOnOpenTerminal = remember(session) { { session.requestNav(NavRequest.Terminal) } }
                val stableOnToggleSearch = remember {
                    { clearOnClose: Boolean ->
                        searchOpen = !searchOpen
                        if (clearOnClose && !searchOpen) searchQuery = ""
                    }
                }
                val stableOnToggleTools = remember(session) {
                    {
                        val next = !toolsExpanded
                        toolsExpanded = next
                        RowHeightCache.shared.clear()
                        session.setToolsExpandedRemote(next)
                    }
                }
                val stableOnSelectToolDisplayMode = remember(session) {
                    { mode: String ->
                        RowHeightCache.shared.clear()
                        session.settingsStore.write(
                            ActivityDisplayMode.SETTING_KEY,
                            kotlinx.serialization.json.JsonPrimitive(mode),
                        )
                        session.onSettingWritten(ActivityDisplayMode.SETTING_KEY)
                    }
                }
                val stableOnTopBarAction = remember { { action: ChatAction -> latestPerform.value(action) } }
                val latestJumpPrompt = rememberUpdatedState(jumpPrompt)
                val stableOnJumpQuestion = remember { { forward: Boolean -> latestJumpPrompt.value(forward) } }
                ChatTopBar(
                    engineLabel = session.engineLabel(state),
                    sessionTitle = state.meta.sessionName?.takeIf { it.isNotBlank() },
                    workspaceName = state.workspace.displayName.takeIf { it.isNotBlank() },
                    extensionTitle = state.ext.title,
                    searchOpen = searchOpen,
                    scrolled = topBarScrolled,
                    toolsExpanded = toolsExpanded,
                    toolDisplayMode = prefs.toolDisplayMode,
                    terminalRunningCount = app.pi.ui.terminal.PiTerminalManager.runningCount,
                    onOpenSessions = onOpenSessions,
                    onOpenWorkspace = onOpenWorkspace,
                    onOpenTerminal = stableOnOpenTerminal,
                    onToggleSearch = stableOnToggleSearch,
                    onJumpQuestion = stableOnJumpQuestion,
                    onToggleTools = stableOnToggleTools,
                    onSelectToolDisplayMode = stableOnSelectToolDisplayMode,
                    onAction = stableOnTopBarAction,
                )

                androidx.compose.animation.AnimatedVisibility(
                    visible = searchOpen,
                    enter = androidx.compose.animation.expandVertically(PiMotion.quick()) + fadeIn(tween(150)),
                    exit = androidx.compose.animation.shrinkVertically(PiMotion.quick()) + fadeOut(tween(120)),
                ) {
                    SearchBar(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        matchCount = searchMatches.value.ordered.size,
                        cursor = searchCursor,
                        hasPrompts = recentPrompts.isNotEmpty(),
                        onPrevious = {
                            if (searchQuery.isBlank()) {
                                jumpPrompt(false)
                            } else {
                                val count = searchMatches.value.ordered.size
                                if (count > 0) {
                                    searchCursor = (searchCursor - 1 + count) % count
                                }
                            }
                        },
                        onNext = {
                            if (searchQuery.isBlank()) {
                                jumpPrompt(true)
                            } else {
                                val count = searchMatches.value.ordered.size
                                if (count > 0) {
                                    searchCursor = (searchCursor + 1) % count
                                }
                            }
                        },
                        onClose = {
                            searchOpen = false
                            searchQuery = ""
                        },
                    )
                }

                // 官方 headerContainer（`ctx.ui.setHeader`）：悬于顶栏胶囊下方，软键盘弹出时平滑让位。
                androidx.compose.animation.AnimatedVisibility(
                    visible = !imeVisible && visibleHeader != null,
                    enter = androidx.compose.animation.expandVertically(PiMotion.quick()) + fadeIn(tween(130)),
                    exit = androidx.compose.animation.shrinkVertically(PiMotion.quick()) + fadeOut(tween(110)),
                ) {
                    visibleHeader?.let { hdr ->
                        ExtensionWidgetStack(
                            widgets = listOf(hdr),
                            onInteract = { panel -> interactingWidgetKey = panel.key },
                            onHide = {
                                if (app.pi.ui.extension.HIDE_KEY_HEADER !in hiddenWidgetKeys) {
                                    hiddenWidgetKeys = hiddenWidgetKeys + app.pi.ui.extension.HIDE_KEY_HEADER
                                }
                            },
                            maxStackHeight = 180.dp,
                        )
                    }
                }
            }

            // 瞬时自动补全浮层（`/` 命令、`@` 文件、参数、扩展补全）：悬浮在底部工作台正上方，不挤动列表滚动位置
            ChatTransientPalettes(
                state = state,
                session = session,
                draft = draft,
                cursorOffset = caret,
                onDraft = {
                    historyIndex = -1
                    setDraftWithCursor(it)
                },
                onDraftWithCursor = { text, cursor ->
                    historyIndex = -1
                    setDraftWithCursor(text, cursor)
                },
                mentionPrefix = mentionPrefix,
                onPickCommand = { command, args ->
                    dismissKeys()
                    pick(command, args)
                },
                argContext = argContext,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = dockHeightDp + 4.dp),
            )

            // 悬浮底部工作台：透明底叠在柔和羽化层之上；高度同步反馈给 listBottomPad，末条消息永远零遮挡。
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { size ->
                        if (size.height > 0 && size.height != dockHeightPx) {
                            dockHeightPx = size.height
                        }
                    }
                    .windowInsetsPadding(navOnlyInsets),
            ) {
                val hubShortcuts = remember(state.extensionShortcuts) {
                    state.extensionShortcuts.mapNotNull { sc ->
                        val key = sc.shortcut.trim()
                        if (key.isEmpty()) return@mapNotNull null
                        ExtensionHubShortcut(
                            key = key,
                            label = key,
                            description = sc.description?.takeIf { it.isNotBlank() },
                        )
                    }
                }
                val firstInteractivePanel = remember(state.ext.widgets, state.ext.header, state.ext.footer) {
                    (state.ext.widgets + listOfNotNull(state.ext.header, state.ext.footer))
                        .firstOrNull { it.interactive && it.surfaceId != null }
                }
                val showFooterStatuses = state.ext.footer == null &&
                    state.ext.statuses.isNotEmpty() &&
                    app.pi.ui.extension.HIDE_KEY_STATUSES !in hiddenWidgetSet
                val extDefaultLabel = tr("扩展", "Ext")
                val keysDefaultLabel = tr("快捷", "Keys")
                val extensionChip = remember(
                    state.ext.statuses,
                    state.ext.widgets,
                    state.ext.header,
                    state.ext.footer,
                    state.ext.editorTakeover,
                    showFooterStatuses,
                    hiddenWidgetSet,
                    hubShortcuts,
                    firstInteractivePanel,
                    extDefaultLabel,
                    keysDefaultLabel,
                ) {
                    val statusCount = state.ext.statuses.size
                    val panelCount = state.ext.widgets.size +
                        (if (state.ext.header != null) 1 else 0) +
                        (if (state.ext.footer != null) 1 else 0)
                    val totalCount = statusCount + panelCount + (if (state.ext.editorTakeover) 1 else 0)
                    when {
                        totalCount > 0 -> {
                            val firstStatus = state.ext.statuses.firstOrNull()?.let { st ->
                                stripAnsiControls(st.text).trim().ifEmpty { widgetCaption(st.key) ?: st.key }
                            }
                            val hiddenPanel = (state.ext.widgets + listOfNotNull(state.ext.header, state.ext.footer))
                                .firstOrNull { panel ->
                                    panel.key in hiddenWidgetSet ||
                                        (panel === state.ext.header && app.pi.ui.extension.HIDE_KEY_HEADER in hiddenWidgetSet) ||
                                        (panel === state.ext.footer && app.pi.ui.extension.HIDE_KEY_FOOTER in hiddenWidgetSet)
                                }?.let { panel -> widgetCaption(panel.key) ?: panel.key }
                            val label = when {
                                // 底部状态条已直接在屏幕展示全部状态时，芯片保持简洁不重复抄字；
                                // 一旦状态条被隐藏或被自定义 footer 接管，芯片立刻接力显示状态摘要，零信息遗漏。
                                !showFooterStatuses && firstStatus != null -> firstStatus.take(18)
                                hiddenPanel != null -> hiddenPanel.take(18)
                                else -> extDefaultLabel
                            }
                            ComposerExtensionChipState(
                                label = label,
                                count = totalCount,
                                hasInteractive = firstInteractivePanel != null,
                            )
                        }
                        hubShortcuts.isNotEmpty() -> ComposerExtensionChipState(
                            label = keysDefaultLabel,
                            count = hubShortcuts.size,
                            hasInteractive = false,
                        )
                        else -> null
                    }
                }

                ChatDockStatusAndWidgets(
                    state = state,
                    session = session,
                    draft = draft,
                    onDraft = {
                        historyIndex = -1
                        setDraftWithCursor(it)
                    },
                    attachments = attachments,
                    onAttachments = { attachments = it },
                    stagedFiles = stagedFiles,
                    onRemoveStagedFile = { idx ->
                        val removed = stagedFiles.getOrNull(idx)
                        stagedFiles = stagedFiles.filterIndexed { i, _ -> i != idx }
                        removed?.hostPath?.let { path ->
                            pickerScope.launch(Dispatchers.IO) { runCatching { java.io.File(path).delete() } }
                        }
                    },
                    processingAttachmentsCount = processingAttachments,
                    showNonVisionWarning = state.meta.model?.let { !it.acceptsImages } == true,
                    imeVisible = imeVisible,
                    hiddenWidgetKeys = hiddenWidgetSet,
                    onHideWidget = { key ->
                        if (key !in hiddenWidgetKeys) hiddenWidgetKeys = hiddenWidgetKeys + key
                    },
                    onInteractWidget = { panel -> interactingWidgetKey = panel.key },
                    onPreviewAttachment = { idx ->
                        if (attachments.isNotEmpty()) {
                            viewedGallery = ViewedGallery.Staged(idx.coerceIn(0, attachments.lastIndex))
                        }
                    },
                    onClearAllAttachments = {
                        val toDelete = stagedFiles.mapNotNull { it.hostPath }
                        attachments = emptyList()
                        stagedFiles = emptyList()
                        if (viewedGallery is ViewedGallery.Staged) viewedGallery = null
                        if (toDelete.isNotEmpty()) {
                            pickerScope.launch(Dispatchers.IO) {
                                toDelete.forEach { path -> runCatching { java.io.File(path).delete() } }
                            }
                        }
                    },
                    onOpenQueuePolicy = { perform(ChatAction.ToolsSheet) },
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PiSpacing.composerPageMargin)
                        .padding(top = 2.dp, bottom = PiSpacing.composerBottomGap),
                ) {
                    val activeCommands = remember(state.commands, state.commandsLoaded) {
                        if (state.commandsLoaded || state.commands.isNotEmpty()) state.commands
                        else app.pi.ui.chat.builtinRows(emptyList())
                    }
                    val hasAnyStaged = attachments.isNotEmpty() || stagedFiles.isNotEmpty()
                    val latestDraftRef = rememberUpdatedState(draft)
                    val latestDraftSelRef = rememberUpdatedState(draftSelection)
                    val latestMentionPrefixRef = rememberUpdatedState(mentionPrefix)
                    val latestAttachmentsRef = rememberUpdatedState(attachments)
                    val latestStagedFilesRef = rememberUpdatedState(stagedFiles)
                    val latestActiveCommandsRef = rememberUpdatedState(activeCommands)
                    val latestRecentPromptsRef = rememberUpdatedState(recentPrompts)
                    val latestThinkingLevelsEmptyRef = rememberUpdatedState(state.meta.thinkingLevels.isEmpty())
                    val latestPerformComposer = rememberUpdatedState<(ChatAction) -> Unit> { perform(it) }
                    val latestPickCommand = rememberUpdatedState<(PiSlashCommand, String) -> Unit> { cmd, args -> pick(cmd, args) }
                    val latestReArmTail = rememberUpdatedState<() -> Unit> { reArmTail() }
                    val latestDismissKeys = rememberUpdatedState<() -> Unit> { dismissKeys() }
                    val latestFirstInteractiveKey = rememberUpdatedState(firstInteractivePanel?.key)

                    val stableOnPickAttachment = remember { { attachmentSheetOpen = true } }
                    val stableOnOpenContext = remember { { latestPerformComposer.value(ChatAction.ContextUsage) } }
                    val stableOnOpenModel = remember { { latestPerformComposer.value(ChatAction.PickModel) } }
                    val stableOnCycleModel = remember { { latestPerformComposer.value(ChatAction.CycleModel) } }
                    val stableOnDraftChange = remember {
                        { next: String ->
                            historyIndex = -1
                            draft = next
                        }
                    }
                    val stableOnSelectionChange = remember { { sel: TextRange -> draftSelection = sel } }
                    val stableOnCycleThinking = remember(session) { { session.cycleThinkingLevel() } }
                    val stableOnPickThinking = remember(session) {
                        {
                            if (latestThinkingLevelsEmptyRef.value) session.refreshThinkingLevels()
                            sheet = ChatSheet.Thinking
                        }
                    }
                    val stableOnOpenPalette = remember {
                        {
                            val d = latestDraftRef.value
                            historyIndex = -1
                            setDraftWithCursor(
                                when (d.trim()) {
                                    "" -> "/"
                                    "/" -> ""
                                    else -> if (d.trimStart().startsWith("/")) d else "/$d"
                                },
                            )
                        }
                    }
                    val stableOnOpenBash = remember {
                        {
                            val d = latestDraftRef.value
                            historyIndex = -1
                            setDraftWithCursor(
                                when (d.trim()) {
                                    "" -> "!"
                                    "!" -> "!!"
                                    "!!" -> ""
                                    else -> if (d.trimStart().startsWith("!")) d else "!$d"
                                },
                            )
                        }
                    }
                    val stableOnOpenBashExcluded = remember {
                        {
                            val d = latestDraftRef.value
                            historyIndex = -1
                            setDraftWithCursor(
                                when (d.trim()) {
                                    "" -> "!!"
                                    "!!" -> ""
                                    else -> if (d.trimStart().startsWith("!!")) d else "!!${d.trimStart().removePrefix("!")}"
                                },
                            )
                        }
                    }
                    val stableOnOpenMention = remember {
                        {
                            if (latestMentionPrefixRef.value == null) {
                                val d = latestDraftRef.value
                                val sel = latestDraftSelRef.value
                                val start = sel.min.coerceIn(0, d.length)
                                val end = sel.max.coerceIn(start, d.length)
                                val next = d.substring(0, start) + "@" + d.substring(end)
                                historyIndex = -1
                                setDraftWithCursor(next, start + 1)
                            }
                        }
                    }
                    val stableOnSteer = remember(session) {
                        {
                            val textToSend = app.pi.ui.chat.composePromptWithFiles(
                                latestDraftRef.value,
                                latestStagedFilesRef.value.map { it.relativePath },
                            )
                            session.send(textToSend, latestAttachmentsRef.value)
                            historyIndex = -1
                            setDraftWithCursor("")
                            attachments = emptyList()
                            stagedFiles = emptyList()
                            latestReArmTail.value()
                            latestDismissKeys.value()
                        }
                    }
                    val stableOnSend = remember(session) {
                        {
                            val d = latestDraftRef.value
                            val curAttachments = latestAttachmentsRef.value
                            val curStaged = latestStagedFilesRef.value
                            val stagedNonEmpty = curAttachments.isNotEmpty() || curStaged.isNotEmpty()
                            when (val route = routeComposerText(d, latestActiveCommandsRef.value)) {
                                ComposerRoute.Empty -> if (stagedNonEmpty) {
                                    val textToSend = app.pi.ui.chat.composePromptWithFiles(
                                        "",
                                        curStaged.map { it.relativePath },
                                    )
                                    session.send(textToSend, curAttachments)
                                    attachments = emptyList()
                                    stagedFiles = emptyList()
                                    latestReArmTail.value()
                                    latestDismissKeys.value()
                                }
                                is ComposerRoute.Message -> {
                                    val textToSend = app.pi.ui.chat.composePromptWithFiles(
                                        route.text,
                                        curStaged.map { it.relativePath },
                                    )
                                    session.send(textToSend, curAttachments)
                                    historyIndex = -1
                                    setDraftWithCursor("")
                                    attachments = emptyList()
                                    stagedFiles = emptyList()
                                    latestReArmTail.value()
                                    latestDismissKeys.value()
                                }
                                is ComposerRoute.Bash -> {
                                    session.runBash(route.command, route.excludeFromContext)
                                    historyIndex = -1
                                    setDraftWithCursor("")
                                    latestDismissKeys.value()
                                }
                                is ComposerRoute.Command -> {
                                    historyIndex = -1
                                    setDraftWithCursor("")
                                    latestDismissKeys.value()
                                    latestPickCommand.value(route.command, route.args)
                                }
                                is ComposerRoute.Unknown -> session.notifyUnknownCommand(route.name)
                            }
                        }
                    }
                    val stableOnClear = remember(pickerScope) {
                        {
                            val removedFiles = latestStagedFilesRef.value
                            historyIndex = -1
                            setDraftWithCursor("")
                            attachments = emptyList()
                            stagedFiles = emptyList()
                            if (removedFiles.isNotEmpty()) {
                                pickerScope.launch(Dispatchers.IO) {
                                    removedFiles.forEach { f ->
                                        f.hostPath?.let { path -> runCatching { java.io.File(path).delete() } }
                                    }
                                }
                            }
                        }
                    }
                    val stableOnFollowUp = remember(session) {
                        {
                            val textToSend = app.pi.ui.chat.composePromptWithFiles(
                                latestDraftRef.value,
                                latestStagedFilesRef.value.map { it.relativePath },
                            )
                            session.sendFollowUp(textToSend, latestAttachmentsRef.value)
                            historyIndex = -1
                            setDraftWithCursor("")
                            attachments = emptyList()
                            stagedFiles = emptyList()
                            latestReArmTail.value()
                            latestDismissKeys.value()
                        }
                    }
                    val stableOnStop = remember(session) {
                        {
                            session.stop { restored ->
                                historyIndex = -1
                                setDraftWithCursor(mergeRestoredQueue(restored, latestDraftRef.value))
                            }
                        }
                    }
                    val stableOnOpenExtensions = remember { { widgetsInspectorOpen = true } }
                    val stableOnQuickInteractExtension = remember(firstInteractivePanel != null) {
                        if (firstInteractivePanel != null) {
                            {
                                val key = latestFirstInteractiveKey.value
                                if (key != null) interactingWidgetKey = key
                            }
                        } else {
                            null
                        }
                    }
                    val hasTerminalInput = state.ext.terminalInputCount > 0
                    val stableOnTerminalInputKey = remember(session, hasTerminalInput) {
                        if (hasTerminalInput) session::sendTerminalInput else null
                    }
                    val stableOnTerminalInputText = remember(session, hasTerminalInput) {
                        if (hasTerminalInput) {
                            { data: String, onResult: (Boolean, String) -> Unit ->
                                session.dispatchTerminalInput(data, onResult)
                            }
                        } else {
                            null
                        }
                    }
                    val hasPromptHistory = recentPrompts.isNotEmpty()
                    val stableOnRecallLastPrompt = remember {
                        {
                            val first = latestRecentPromptsRef.value.firstOrNull()
                            if (first != null) {
                                historyIndex = 0
                                setDraftWithCursor(first)
                            }
                        }
                    }
                    val stableOnOpenPromptHistory = remember { { promptHistoryOpen = true } }
                    val stableOnHistoryUp = remember(hasPromptHistory) {
                        if (hasPromptHistory) {
                            {
                                val prompts = latestRecentPromptsRef.value
                                if (prompts.isNotEmpty()) {
                                    val nextIdx = (historyIndex + 1).coerceAtMost(prompts.lastIndex)
                                    historyIndex = nextIdx
                                    setDraftWithCursor(prompts[nextIdx])
                                }
                            }
                        } else {
                            null
                        }
                    }
                    val stableOnHistoryDown = remember(historyIndex >= 0) {
                        if (historyIndex >= 0) {
                            {
                                val nextIdx = historyIndex - 1
                                if (nextIdx < 0) {
                                    historyIndex = -1
                                    setDraftWithCursor("")
                                } else {
                                    val prompts = latestRecentPromptsRef.value
                                    if (nextIdx in prompts.indices) {
                                        historyIndex = nextIdx
                                        setDraftWithCursor(prompts[nextIdx])
                                    }
                                }
                            }
                        } else {
                            null
                        }
                    }
                    Composer(
                        draft = draft,
                        onPickAttachment = stableOnPickAttachment,
                        contextUsage = state.stats?.contextUsage,
                        onOpenContext = stableOnOpenContext,
                        modelLabel = modelLabel,
                        onOpenModel = stableOnOpenModel,
                        onCycleModel = stableOnCycleModel,
                        onDraftChange = stableOnDraftChange,
                        selection = draftSelection,
                        selectionRevision = selectionRev,
                        onSelectionChange = stableOnSelectionChange,
                        thinkingLevel = state.meta.thinkingLevel,
                        thinkingSupported = state.meta.supportsThinking,
                        streaming = state.streaming,
                        canFollowUp = state.streaming && (draft.isNotBlank() || hasAnyStaged),
                        canSteer = state.streaming && (draft.isNotBlank() || hasAnyStaged),
                        onCycleThinking = stableOnCycleThinking,
                        onPickThinking = stableOnPickThinking,
                        onOpenPalette = stableOnOpenPalette,
                        onOpenBash = stableOnOpenBash,
                        onOpenBashExcluded = stableOnOpenBashExcluded,
                        onOpenMention = stableOnOpenMention,
                        onSteer = stableOnSteer,
                        onSend = stableOnSend,
                        canClear = draft.isNotBlank() || hasAnyStaged,
                        onClear = stableOnClear,
                        onFollowUp = stableOnFollowUp,
                        onStop = stableOnStop,
                        extensionChip = extensionChip,
                        onOpenExtensions = stableOnOpenExtensions,
                        onQuickInteractExtension = stableOnQuickInteractExtension,
                        onTerminalInputKey = stableOnTerminalInputKey,
                        onTerminalInputText = stableOnTerminalInputText,
                        hasPromptHistory = hasPromptHistory,
                        historyActive = historyIndex >= 0,
                        onRecallLastPrompt = stableOnRecallLastPrompt,
                        onOpenPromptHistory = stableOnOpenPromptHistory,
                        onHistoryUp = stableOnHistoryUp,
                        onHistoryDown = stableOnHistoryDown,
                    )
                }

                // 官方 widgetContainerBelow（placement == "belowEditor"）：默认直接显示，支持一键收纳，软键盘弹起时平滑让位。
                val belowWidgets = remember(state.ext.widgets, hiddenWidgetSet) {
                    state.ext.widgets.filter { it.placement == PLACEMENT_BELOW && it.key !in hiddenWidgetSet }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = !imeVisible && belowWidgets.isNotEmpty(),
                    enter = androidx.compose.animation.expandVertically(PiMotion.quick()) + fadeIn(tween(130)),
                    exit = androidx.compose.animation.shrinkVertically(PiMotion.quick()) + fadeOut(tween(110)),
                ) {
                    ExtensionWidgetStack(
                        widgets = belowWidgets,
                        onInteract = { panel -> interactingWidgetKey = panel.key },
                        onHide = { panel ->
                            if (panel.key !in hiddenWidgetKeys) hiddenWidgetKeys = hiddenWidgetKeys + panel.key
                        },
                        maxStackHeight = 180.dp,
                    )
                }

                // 官方 footerContainer（`ctx.ui.setFooter`）：默认直接显示在输入框最底部，支持一键收进扩展芯片，软键盘弹出时让位。
                val visibleFooter = state.ext.footer?.takeIf { app.pi.ui.extension.HIDE_KEY_FOOTER !in hiddenWidgetSet }
                androidx.compose.animation.AnimatedVisibility(
                    visible = !imeVisible && visibleFooter != null,
                    enter = androidx.compose.animation.expandVertically(PiMotion.quick()) + fadeIn(tween(130)),
                    exit = androidx.compose.animation.shrinkVertically(PiMotion.quick()) + fadeOut(tween(110)),
                ) {
                    visibleFooter?.let { ftr ->
                        ExtensionWidgetStack(
                            widgets = listOf(ftr),
                            onInteract = { panel -> interactingWidgetKey = panel.key },
                            onHide = {
                                if (app.pi.ui.extension.HIDE_KEY_FOOTER !in hiddenWidgetKeys) {
                                    hiddenWidgetKeys = hiddenWidgetKeys + app.pi.ui.extension.HIDE_KEY_FOOTER
                                }
                            },
                            maxStackHeight = 160.dp,
                        )
                    }
                }

                // 官方 footer 状态条（`ctx.ui.setStatus`）：无自定义 setFooter 接管时默认显示在输入框最底部，支持一键收起。
                androidx.compose.animation.AnimatedVisibility(
                    visible = !imeVisible && showFooterStatuses,
                    enter = androidx.compose.animation.expandVertically(PiMotion.quick()) + fadeIn(tween(130)),
                    exit = androidx.compose.animation.shrinkVertically(PiMotion.quick()) + fadeOut(tween(110)),
                ) {
                    app.pi.ui.extension.ExtensionFooterStatusStrip(
                        statuses = state.ext.statuses,
                        onHide = {
                            if (app.pi.ui.extension.HIDE_KEY_STATUSES !in hiddenWidgetKeys) {
                                hiddenWidgetKeys = hiddenWidgetKeys + app.pi.ui.extension.HIDE_KEY_STATUSES
                            }
                        },
                        onOpenHub = { widgetsInspectorOpen = true },
                    )
                }
            }
    }

    ChatSheetHost(sheet = sheet, onSheet = { sheet = it }, state = state, session = session)

    if (attachmentSheetOpen) {
        val clipImg = clipboardImageUri()
        AttachmentPickerSheet(
            hasClipboardImage = clipImg != null,
            stagedCount = attachments.size,
            maxPerMessage = state.meta.model?.inputLimits?.images?.maxPerMessage,
            onPickPhotos = {
                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            },
            onPickFiles = {
                filePicker.launch(arrayOf("*/*"))
            },
            onPasteClipboardImage = {
                val uri = clipboardImageUri()
                if (uri != null) {
                    handlePickedUris(listOf(uri))
                } else {
                    session.notifyUser(tr("剪贴板里当前没有可读取的图片。", "No readable image found in clipboard."), warning = true)
                }
            },
            onInsertMention = {
                if (mentionPrefix == null) {
                    val start = draftSelection.min.coerceIn(0, draft.length)
                    val end = draftSelection.max.coerceIn(start, draft.length)
                    val next = draft.substring(0, start) + "@" + draft.substring(end)
                    historyIndex = -1
                    setDraftWithCursor(next, start + 1)
                }
            },
            onDismiss = { attachmentSheetOpen = false },
        )
    }

    if (promptHistoryOpen && recentPrompts.isNotEmpty()) {
        PromptHistorySheet(
            prompts = recentPrompts,
            onPick = { picked ->
                historyIndex = recentPrompts.indexOf(picked)
                setDraftWithCursor(picked)
                promptHistoryOpen = false
            },
            onDismiss = { promptHistoryOpen = false },
        )
    }

    if (widgetsInspectorOpen) {
        val hubShortcuts = remember(state.extensionShortcuts) {
            state.extensionShortcuts.mapNotNull { sc ->
                val key = sc.shortcut.trim()
                if (key.isEmpty()) return@mapNotNull null
                ExtensionHubShortcut(
                    key = key,
                    label = key,
                    description = sc.description?.takeIf { it.isNotBlank() },
                )
            }
        }
        ExtensionWidgetsSheet(
            header = state.ext.header,
            footer = state.ext.footer,
            statuses = state.ext.statuses,
            widgets = state.ext.widgets,
            editorTakeover = state.ext.editorTakeover,
            onOpenCustomEditor = {
                widgetsInspectorOpen = false
                session.openCustomEditor()
            },
            onInteract = { panel -> interactingWidgetKey = panel.key },
            onDismiss = { widgetsInspectorOpen = false },
            shortcuts = hubShortcuts,
            hiddenWidgetKeys = hiddenWidgetSet,
            onToggleHideWidget = { key ->
                hiddenWidgetKeys = if (key in hiddenWidgetKeys) {
                    hiddenWidgetKeys.filterNot { it == key }
                } else {
                    hiddenWidgetKeys + key
                }
            },
            onTriggerShortcut = session::triggerExtensionShortcut,
        )
    }

    interactingWidgetKey?.let { activeKey ->
        val activePanel = (listOfNotNull(state.ext.header, state.ext.footer) + state.ext.widgets)
            .firstOrNull { it.key == activeKey && it.surfaceId != null }
        if (activePanel == null) {
            interactingWidgetKey = null
        } else {
            ExtensionWidgetSurfaceSheet(
                panel = activePanel,
                onInput = session::sendSurfaceInput,
                onMouse = session::sendSurfaceMouse,
                onResize = session::resizeSurface,
                onResetResize = session::resetSurfaceSize,
                onDismiss = { interactingWidgetKey = null },
            )
        }
    }

    // Hosted here, at the top of the screen's own tree, for the same reason the
    // sheets are: the tap can come from any block, and the surface that opens must
    // not live inside the row it came from — a `LazyColumn` disposes a scrolled-away
    // item, and a viewer whose state died with its row would vanish under the
    // dialog. `PiImageViewer` is a `Dialog` (a separate window), so this placement
    // does not overlay the list; it only decides who owns "which image is open".
    viewedGallery?.let { gallery ->
        when (gallery) {
            is ViewedGallery.Static -> {
                if (gallery.images.isNotEmpty()) {
                    PiImageViewer(
                        images = gallery.images,
                        initialIndex = gallery.initialIndex.coerceIn(0, gallery.images.lastIndex),
                        onDismiss = { viewedGallery = null },
                        onMessage = { session.notifyUser(it) },
                    )
                } else {
                    viewedGallery = null
                }
            }
            is ViewedGallery.Staged -> {
                if (attachments.isNotEmpty()) {
                    PiImageViewer(
                        images = attachments,
                        initialIndex = gallery.initialIndex.coerceIn(0, attachments.lastIndex),
                        onDismiss = { viewedGallery = null },
                        onMessage = { session.notifyUser(it) },
                        onRemoveAt = { removeIdx ->
                            val next = attachments.filterIndexed { i, _ -> i != removeIdx }
                            attachments = next
                            if (next.isEmpty()) viewedGallery = null
                        },
                    )
                } else {
                    viewedGallery = null
                }
            }
        }
    }
}

private sealed interface ViewedGallery {
    data class Static(val images: List<PiImage>, val initialIndex: Int = 0) : ViewedGallery
    data class Staged(val initialIndex: Int = 0) : ViewedGallery
}

@Composable
private fun PromptHistorySheet(
    prompts: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    PiSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PiSpacing.pageHorizontal)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = tr("历史消息", "Prompt History"),
                    modifier = Modifier.weight(1f),
                    style = PiType.title,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("最近 ${prompts.size} 条", "Last ${prompts.size}"),
                    style = PiTheme.text.meta,
                    color = palette.muted,
                )
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(prompts, key = { idx, text -> "$idx:$text" }, contentType = { _, _ -> "history_prompt" }) { _, text ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .piInteractiveSurface(
                                depth = PiDepth.Flat,
                                shape = PiShapes.card,
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                borderColor = palette.borderMuted.copy(alpha = 0.5f),
                                borderWidth = PiSpacing.hairlineThin,
                                onClickLabel = tr("填入输入框", "Fill composer"),
                                haptic = PiHaptic.Tick,
                            
                            ) { onPick(text) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = text,
                            style = PiTheme.text.prose,
                            color = palette.text,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private class LiveScrollAnchor(
    var key: String? = null,
    var fallbackKey: String? = null,
    var offset: Int = 0,
) {
    fun set(key: String?, fallbackKey: String?, offset: Int) {
        this.key = key
        this.fallbackKey = fallbackKey
        this.offset = offset
    }

    fun clear() {
        key = null
        fallbackKey = null
        offset = 0
    }
}

