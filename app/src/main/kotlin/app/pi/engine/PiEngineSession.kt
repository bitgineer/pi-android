package app.pi.engine

import app.pi.concurrency.runSuspendCatching

import app.pi.concurrency.rethrowIfCancellation

import app.pi.host.HostCommands
import app.pi.host.HostAdvanced
import app.pi.host.ExtUiReducer
import app.pi.host.ExtUiState
import app.pi.host.HostAuth
import app.pi.host.HostEngineApi
import app.pi.host.HostException
import app.pi.host.HostRequest
import app.pi.host.HostSignal
import app.pi.host.OpenArgs
import app.pi.host.PiHostClient
import app.pi.protocol.JsonlFramer
import app.pi.protocol.MESSAGE_DELTA_THROTTLE_MS
import app.pi.protocol.PiEvent
import app.pi.protocol.PiEvents
import app.pi.protocol.PiImage
import app.pi.protocol.StreamingBehavior
import app.pi.protocol.TranscriptChange
import app.pi.protocol.TranscriptItem
import app.pi.protocol.TranscriptReducer
import app.pi.protocol.Utf8StreamDecoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.util.concurrent.RejectedExecutionException
import kotlinx.serialization.json.JsonPrimitive
import java.io.InputStream
import java.io.OutputStreamWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A conversation with one pi engine process.
 *
 * pi runs inside `sdk-host`, speaking LF-delimited JSONL over stdin/stdout. The
 * process is a child of the foreground service, not of an Activity, so a turn
 * keeps running when the user leaves the screen
 *.
 *
 * Five properties this class is responsible for:
 *
 *  1. **Framing.** stdout is decoded and split by [JsonlFramer], never by a line
 *     reader — pi's records may legally contain U+2028/U+2029.
 *  2. **Correlation.** every command carries an id; the matching `response`
 *     completes a [CompletableDeferred]. `success` inside the response is pi's
 *     verdict and is what callers must check.
 *  3. **Degradation.** an unrecognised event or a newer pi must never blank the
 *     transcript; it surfaces as [PiEvent.Unknown] and is published like any
 *     other event.
 *  4. **Publication.** every mutation of the reducer — the event path in [handle]
 *     and the calls this class makes on the caller's behalf ([prompt],
 *     [echoUserPrompt], [seedHistory]) — goes through [publish], which hands the
 *     UI the rows that actually changed ([TranscriptPublication]). Rebuilding the
 *     whole row list per event is what made a long streaming session progressively
 *     laggier.
 *  5. **Ownership.** the reducer and the published snapshot have one owner at a
 *     time, guarded by [transcriptLock]: the reader thread folds events under it
 *     ([handle]), the app's mutations do too ([prompt], [echoUserPrompt]), and
 *     [seedHistory] swaps in a reducer built off the frame thread. Nothing outside
 *     that lock touches the reducer's mutable row list — including the UI, which
 *     reads [TranscriptPublication.rows], a snapshot.
 *
 * This class knows nothing about Android or proot: it is handed already-built
 * argv/env, which is what makes it testable against a plain `node` process.
 */
class PiEngineSession(
    private val process: Process,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    initialTranscript: TranscriptReducer = TranscriptReducer(messageDeltaThrottleMs = MESSAGE_DELTA_THROTTLE_MS),
) {

    /**
     * The one lock that owns the reducer **and** the published snapshot.
     *
     * Why it exists: this class folds events into the reducer on the reader thread
     * ([handle], inside [readLoop]'s IO context) while the app calls [prompt],
     * [echoUserPrompt] and [seedHistory] from its own threads — the ViewModel's are
     * `Dispatchers.Main.immediate`. `TranscriptReducer` is a plain state machine
     * over an unsynchronized `MutableList` with no lock of its own, and neither
     * [publishedRows] nor [publish]'s read-modify-write of [revision] was atomic,
     * so two writers could interleave a reset with an append, or two publications
     * could read the same previous snapshot and emit overlapping indices.
     * Everything that touches the reducer or the publication now happens under this
     * monitor.
     *
     * A monitor rather than a coroutine mutex on purpose: [handle] is not a suspend
     * function and must not become one just to take a lock, and every critical
     * section here is short (one event fold plus one identity scan) with no
     * suspension point inside. [publish] is the longest — O(rows) — and it never
     * blocks on I/O.
     */
    private val transcriptLock = Any()

    /**
     * The reducer currently serving this session.
     *
     * Not a `val` any more: [seedHistory] builds a fresh reducer off the frame
     * thread and swaps it in under [transcriptLock], which keeps the expensive
     * projection (a `TranscriptItem` per block, day separators, `summarizeToolArgs`,
     * `parseUnifiedDiff`) out of the frame thread without making the reducer itself
     * concurrent. The new instance is built on one thread and seen by the reader
     * thread only after the swap, so no lock is needed *while* it is being built.
     *
     * `@Volatile` so another thread sees the swap. The reducer's own fields are
     * **not** volatile, so this reference suits reads that tolerate being one
     * publication behind; a read that must be consistent should use
     * [TranscriptPublication.rows] from [publication].
     */
    @Volatile
    private var reducer: TranscriptReducer = initialTranscript

    /**
     * Handed out per [seedHistory] call, in call order, and the highest value that
     * has already taken over (the latter guarded by [transcriptLock]).
     *
     * Making the projection asynchronous introduced an ordering hazard that the
     * synchronous seed did not have: two replays can now finish their projections
     * out of order (a 2000-entry session projects slower than an empty one), so a
     * replay issued *earlier* could take over *after* a later one and leave the
     * previous session's rows on screen while pi is already in the new session.
     * pi answers `get_entries` in request order, and [seedHistory] is called right
     * after its own response, so call order **is** response order: adopting only a
     * strictly newer attempt keeps the take-over monotone.
     */
    private val seedAttempts = AtomicLong(0)
    private var adoptedSeedAttempt = 0L

    /**
     * The reducer currently serving this session. **Reads only.**
     *
     * Mutating through this reference is exactly what [transcriptLock] exists to
     * stop: a direct `onEvent` / `onUserPrompt` / `seedFromHistory` call would race
     * the reader thread, and the change would never be published. The publishing
     * paths are [handle] (reader thread), [prompt], [echoUserPrompt] and
     * [seedHistory].
     */
    val transcript: TranscriptReducer get() = reducer

    /**
     * 宿主线协议客户端（docs/sdk-host/protocol.md）。命令 / 应答配对、epoch 过滤、seq 对账都在它里面；
     * 本类只负责：把字节送进去、把信号折成 transcript 与状态。
     */
    val client = PiHostClient(sendLine = ::writeLine)

    /** 具名命令 + `stateStore`（宿主持有的会话状态，界面状态的唯一来源）。 */
    val commands = HostCommands(client)

    /** 聊天界面用的 API：与旧 `PiEngineApi` 同名同类型，底下是宿主命令。 */
    val api = HostEngineApi(commands)

    /** 作用域模型、缓存预热、工具详情、扩展 flag、自定义供应商（models.json）等高级命令的类型化入口。 */
    val advanced = HostAdvanced(commands)

    /** 扩展 UI 的状态（状态行、小组件、header/footer、custom 表面、工作中提示……）；随进程，进程没了它也没了。 */
    private val extUiReducer = ExtUiReducer()
    private val _extUi = MutableStateFlow(ExtUiState())
    val extUi: StateFlow<ExtUiState> = _extUi.asStateFlow()

    /** 认证：供应商 / API Key / 登录（宿主 `auth.*`，背后是 SDK 的 `ModelRuntime`）。 */
    val auth = HostAuth(commands)

    /** 宿主的**全部**事件，原样不丢（`ui.*`、`auth.*`、`packages.progress`、`mcp.*`、`bus` …）。新界面订阅这条。 */
    private val _hostEvents = MutableSharedFlow<HostSignal.Event>(extraBufferCapacity = EVENT_BUFFER)
    val hostEvents: SharedFlow<HostSignal.Event> = _hostEvents.asSharedFlow()

    /** 宿主的提问（`ui.select` / `ui.confirm` / `ui.input` / `ui.editor` / `auth.prompt` 等）。 */
    private val _hostRequests = MutableSharedFlow<HostRequest>(extraBufferCapacity = 64)
    val hostRequests: SharedFlow<HostRequest> = _hostRequests.asSharedFlow()
    private val writer: BufferedWriter =
        BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))

    /**
     * The one thread that ever touches [writer] — because the alternative is the
     * frame thread touching a pipe.
     *
     * `send` is called from `PiSessionViewModel` on `Dispatchers.Main.immediate`
     * (`prompt`, `sendFollowUp`, `runPromptCommand`, `send`), and a pipe write is
     * **not** a bounded operation: it blocks once the kernel's ~64 KB buffer is full,
     * i.e. exactly while pi is not reading its stdin. pi does not read stdin until its
     * startup is over (that gap is the reason [startHost] exists at all), and it
     * also stops draining while it is busy parsing a huge record. So a large command —
     * an attachment travels inline as base64, several megabytes of it — written from
     * the frame thread is a main-thread block, and a phone's pi cold start is long
     * enough for that to be an ANR（那个长度与**入口**有关：App 现在跑的是官方 bundle
     * 入口，数字见 `PiEngineHost.kt` 里 `NODE_COMPILE_CACHE` 那段对入口差异的说明）。
     *
     * One thread preserves the ordering pi's protocol depends on (commands carry ids
     * and pi answers in order), and it moves *both* halves out of the caller:
     * frame serialization builds the whole JSON line, which for an attachment is the
     * multi-megabyte string itself.
     */
    private val writeQueue: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pi-stdin").apply { isDaemon = true }
    }

    /** Set once a write has failed; every later [send] answers false without trying. */
    private val writeBroken = AtomicBoolean(false)

    /**
     * Everything pi sends, in order, for screens that need more than the transcript.
     *
     * `extraBufferCapacity` with the default `onBufferOverflow` (SUSPEND) is only
     * half a contract, and the missing half used to be silent: [handle] runs on the
     * **reader thread** and cannot suspend, so it hands the event to `tryEmit`,
     * which never waits. Once a collector has let [EVENT_BUFFER] events pile up —
     * the app's only collector is a `viewModelScope` coroutine, i.e. the **main
     * thread**, which stops draining for as long as anything blocks it — `tryEmit`
     * starts returning `false` and the event does not exist for anyone. Every later
     * event is lost the same way, for as long as the collector stays behind.
     *
     * Not every event can be lost. `extension_ui_request` is the worst: pi *blocks
     * the extension* until the answer arrives, so a dropped one is a turn that never
     * finishes and reports nothing (`ui/extension/ExtensionUi.kt` documents the
     * blocking contract). `agent_settled`/`agent_end` drive the App's own
     * `refreshState`/stats and `compaction_start`/`compaction_end` decide whether a
     * message may be sent as a `prompt` or has to be a `follow_up`. Those travel
     * through [emitEvent]'s rescue path instead; everything else is a delta the
     * transcript's own reducer has already folded, so dropping it costs a repaint
     * and nothing else — and it is **counted** either way ([droppedEvents],
     * [lastRecordProblem], [onRecordProblem]).
     */
    private val _events = MutableSharedFlow<PiEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<PiEvent> = _events.asSharedFlow()

    /**
     * The overflow path for the event kinds that must not be dropped.
     *
     * Only [CRITICAL_EVENT_TYPES] reach it, and only after `tryEmit` has already
     * failed, so it is empty on every ordinary run. It is unbounded on purpose: its
     * producer is the reader thread, which must never block (a blocked reader is the
     * ~64 KB stdout pipe filling and the engine freezing mid-turn), and its contents
     * are user- and turn-paced — one blocking dialogue, one turn boundary, one
     * compaction — never a delta stream. The drain emits with the suspending `emit`,
     * so a collector that is merely slow does not lose them; order among the rescued
     * events is preserved, and their order relative to dropped deltas is not
     * (documented, not a bug: a rescued event is delivered as soon as the collector
     * drains, while deltas that were already dropped are gone).
     */
    private val rescue = Channel<PiEvent>(Channel.UNLIMITED)

    /** The one coroutine that drains [rescue]; cancelled by [close]. */
    private var rescueJob: Job? = null

    /**
     * Overflow / unsubscribed rescue channel for blocking host dialog requests
     * (`ui.select` / `ui.confirm` / `ui.input` / `ui.editor`), so a dialog arriving
     * before a ViewModel collector attaches — or while the buffer is momentarily full —
     * either delivers once a collector appears or auto-answers on timeout instead of
     * leaving the extension suspended forever.
     */
    private val rescueRequests = Channel<HostRequest>(Channel.UNLIMITED)
    private var rescueRequestJob: Job? = null

    /** Distinguishes intentional teardown (switch/restart/stop) from unexpected process exits. */
    enum class StopCause { None, Intentional, Unexpected }

    @Volatile
    var stopCause: StopCause = StopCause.None
        private set

    /** True when the App explicitly initiated shutdown/restart/switch for this session. */
    val wasIntentionalClose: Boolean
        get() = stopCause == StopCause.Intentional

    /** Completed when `startHost()` finishes `host.ready` + `session.open`, or fails/exits. */
    private val handshakeResult = CompletableDeferred<Result<Unit>>()

    /**
     * True once [close] has begun.
     *
     * Read by [readLoop]'s error path, which must not report the `IOException` that
     * destroying the process produces on every ordinary teardown as a read failure.
     */
    @Volatile
    private var closing = false

    private val droppedCount = AtomicLong(0)
    private val reducerFailureCount = AtomicLong(0)

    /** Events this session could not hand to [events] because it was full. */
    val droppedEvents: Long get() = droppedCount.get()

    /** Events whose fold into the transcript threw. See [handle]'s catch. */
    val reducerFailures: Long get() = reducerFailureCount.get()

    /**
     * The most recent dropped event or reducer failure, as one sentence, or null
     * while nothing has gone wrong.
     *
     * Kept as state rather than only as a log line because the reader is 设置 →
     * 运行时与诊断, which cannot listen to a log: the same shape as
     * [lastExitCode], and for the same reason (the diagnostic report is the only
     * surface that outlives the session).
     */
    @Volatile
    var lastRecordProblem: String? = null
        private set

    /**
     * Where a dropped event or a reducer failure is announced. Called on the
     * **reader thread**, and rate-limited by the caller of [reportProblem] for the
     * drop case (an overflow arrives as a burst, and one line per drop would bury
     * the first one — which is the one carrying the count).
     *
     * Null means "count it, do not log it": this class stays Android-free
     * (no `android.util.Log`), so the host wires the logger in.
     */
    @Volatile
    var onRecordProblem: ((String) -> Unit)? = null

    private val _state = MutableStateFlow(EngineState.Starting)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private var revisionSeq = 0

    private val _publication = MutableStateFlow(
        TranscriptPublication(
            revision = 0,
            change = TranscriptChange.None,
            rows = emptyList(),
            changedIndices = emptyList(),
            replaced = true,
            streaming = false,
        ),
    )

    /**
     * The last reducer effect, with the rows it changed. See [publish] for the
     * protocol a consumer has to follow.
     */
    val publication: StateFlow<TranscriptPublication> = _publication.asStateFlow()

    /**
     * The immutable snapshot handed out by the previous [publish].
     *
     * Kept because [changedIndices] is an identity diff against it: the reducer's
     * own `TranscriptChange` reports a single index even when an event rewrote
     * several rows (see [TranscriptPublication]).
     */
    private var publishedRows: List<TranscriptItem> = emptyList()

    /** Bounded **tail** ring buffer of engine stderr (keeps the latest [MAX_STDERR_CHARS]). */
    private val stderrBuf = StringBuilder()

    /** Thread-safe snapshot of the captured stderr tail. */
    fun stderrSnapshot(): String = synchronized(stderrBuf) { stderrBuf.toString() }

    /** Underlying process handle for O(1) launcher PID resolution in [PiEngineHost]. */
    internal val rawProcess: Process get() = process

    /**
     * What the process exited with, or null while it is running / was never reaped.
     *
     * ## Why it is kept rather than only used
     *
     * [waitJob] needs the number to decide `Stopped` vs `Failed`, and the pending
     * requests get it inside a sentence. Neither of those is readable afterwards:
     * the failing request is consumed by a caller that has already moved on, and
     * the ViewModel drops its reference to this session the moment it publishes
     * `Boot.Failed`. That left the diagnostic report saying the exit code was
     * "not recorded" — for the one failure the whole report exists to explain
     *.
     *
     * `@Volatile` because [waitJob] writes it on the host's IO scope while the UI
     * thread may read it from the state collector in the same moment the state
     * flips to `Failed`.
     */
    @Volatile
    var lastExitCode: Int? = null
        private set

    private var readerJob: Job? = null
    private var signalJob: Job? = null
    private var requestJob: Job? = null
    private var stderrJob: Job? = null
    private var waitJob: Job? = null
    private var startHostJob: Job? = null
    @Volatile private var messageDeltaFlushJob: Job? = null

    enum class EngineState { Starting, Ready, Busy, Stopped, Failed }

    /**
     * One reducer effect, published atomically with the revision it belongs to.
     *
     * ## Why this exists
     *
     * The reducer already computes `TranscriptChange.Appended(index)` /
     * `Updated(index)` so "the UI can update one row instead of recomposing the
     * list" (the `TranscriptChange` KDoc), but `PiEngineSession` used to throw that
     * index away and only bump a counter — so the only thing the app could do on
     * each of pi's streamed deltas was copy the whole list into a fresh `UiState`
     * and recompose the entire screen.
     *
     * ## Why [change] alone is not enough
     *
     * `TranscriptChange` reports **one** index per event and several reducer paths
     * deliberately report only the last row they touched:
     *
     *  - `TranscriptReducer.finishStreaming` flips every still-streaming row and
     *    returns the last one it touched, and the `PiEvent.MessageEnd`,
     *    `PiEvent.AgentEnd` and `PiEvent.AgentSettled` arms of
     *    `TranscriptReducer.onEvent` all reach it;
     *  - `TranscriptReducer.failTurn` rewrites every pending tool card and returns
     *    the last one;
     *  - a `tool_execution_end` that also appends a `ToolDiff` reports the appended
     *    index while the tool row changed too — the `TranscriptChange` KDoc says so
     *    ("one event reports one index"), and `TranscriptReducer.finalizeTool` plus
     *    `TranscriptReducer.appendToolDiff` are where it happens.
     *
     * A consumer that trusted `change` alone would leave a stopped turn's tool
     * cards showing "运行中" and drop the error row `TranscriptReducer.failTurn`
     * appends. So [changedIndices] is the engine's own identity diff of the rows
     * against the previous publication, and [replaced] says the list was rebuilt
     * wholesale instead (`seedHistory`: `TranscriptReducer.seedFromHistory` calls
     * `TranscriptReducer.reset()` and still answers `Appended`).
     *
     * ## Consumer protocol
     *
     *  - a consumer that has never seen a publication adopts [rows] as its list;
     *  - when [replaced], adopt [rows] and ignore [changedIndices];
     *  - otherwise re-read exactly [changedIndices]: rows below the consumer's own
     *    length are replacements, rows at or past it are appends, in ascending
     *    order (the reducer only ever appends at the tail, so an index is valid in
     *    both the reducer's list and a consumer that is behind it);
     *  - if a consumer's last seen revision is not `revision - 1`, it missed
     *    publications (a `StateFlow` conflates, and the engine also publishes from
     *    its own reader thread), and the only safe move is to adopt [rows] again;
     *  - **do not branch on [change]** to decide whether there is work. A `None`
     *    change can still carry [changedIndices] (F8's throttled chunk — see
     *    [publish]), so the incremental path has to be keyed on [changedIndices]
     *    being empty, not on the change kind.
     *
     * [change] is kept because it is the reducer's own word and it is cheap to read
     * for a caller that only wants to know the kind of movement — not because it
     * decides what a consumer has to do.
     */
    data class TranscriptPublication(
        /** Same number as [revision]. */
        val revision: Int,
        /**
         * The reducer's own verdict for the event or call that produced this; may
         * be [TranscriptChange.None] while [changedIndices] is not empty (F8).
         */
        val change: TranscriptChange,
        /** The whole row list as of this revision; immutable and safe to hand around. */
        val rows: List<TranscriptItem>,
        /** Ascending row indices whose element identity changed; empty when [replaced]. */
        val changedIndices: List<Int>,
        /** True when [rows] must be adopted wholesale; see the class KDoc. */
        val replaced: Boolean,
        /** `TranscriptReducer.streaming` as of this revision. */
        val streaming: Boolean,
    )


    fun start() {
        // 先订阅、后开读：`host.ready` 是第一条事件，信号流没有 replay（PiHostClient 文档）。
        signalJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.signals.collect(::onSignal) }
        requestJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.requests.collect(::onHostRequest) }
        readerJob = scope.launch { readLoop(process.inputStream) }
        // The overflow drain for the events that must not be lost. Started with the
        // session and cancelled by `close`, so a restart cannot leave the previous
        // engine's channel being drained by a coroutine nothing owns.
        rescueJob = scope.launch {
            for (event in rescue) {
                // Suspending on purpose: the collector being *slow* is exactly the
                // condition this path exists for, and waiting is what makes the event
                // survive it. With no collector at all `emit` returns immediately, so a
                // session nothing listens to buffers nothing.
                //
                // **Bounded**, because "delivered eventually" is not the same as "pi
                // unblocked": the collector can be wedged for good (an ANR-grade main
                // thread, a dead ViewModel), and an `extension_ui_request` waiting
                // behind it is a running turn that never finishes and never says why.
                // See [undeliverable].
                val delivered = withTimeoutOrNull(RESCUE_DELIVERY_TIMEOUT_MS) {
                    _events.emit(event)
                    true
                } ?: false
                if (!delivered) undeliverable(event)
            }
        }
        rescueRequestJob = scope.launch {
            for (request in rescueRequests) {
                val delivered = withTimeoutOrNull(RESCUE_DELIVERY_TIMEOUT_MS) {
                    _hostRequests.subscriptionCount.first { it > 0 }
                    _hostRequests.emit(request)
                    true
                } ?: false
                if (!delivered) undeliverableRequest(request)
            }
        }
        // stderr MUST be drained. pi and Node write warnings there; if nobody
        // reads the pipe, the ~64 KB kernel buffer fills and the engine blocks
        // forever mid-turn — a failure that looks like "the model hung".
        stderrJob = scope.launch(Dispatchers.IO) {
            runSuspendCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    synchronized(stderrBuf) {
                        stderrBuf.append(line).append('\n')
                        if (stderrBuf.length > MAX_STDERR_CHARS) {
                            // Retain the **tail** (most recent lines) so crash diagnostics after
                            // long uptime are never discarded by earlier warnings.
                            stderrBuf.delete(0, stderrBuf.length - MAX_STDERR_CHARS)
                        }
                    }
                }
            }
        }
        waitJob = scope.launch {
            val code = runSuspendCatching { process.waitFor() }.getOrDefault(-1)
            lastExitCode = code
            val reason = buildString {
                append("engine exited with code ").append(code)
                val tail = stderrTail()
                if (tail.isNotEmpty()) append("；stderr：").append(tail)
            }
            if (!closing && stopCause != StopCause.Intentional) {
                stopCause = StopCause.Unexpected
                handshakeResult.complete(Result.failure(IllegalStateException(reason)))
                _state.value = if (code == 0) EngineState.Stopped else EngineState.Failed
            } else {
                handshakeResult.complete(Result.failure(IllegalStateException("会话已主动关闭")))
            }
            readyHello.complete(null)
            client.close(reason)
        }
    }

    private fun stderrTail(): String = synchronized(stderrBuf) {
        val text = stderrBuf.toString().trim()
        when {
            text.isEmpty() -> ""
            text.length <= EXIT_STDERR_TAIL_CHARS -> text
            else -> "…" + text.takeLast(EXIT_STDERR_TAIL_CHARS)
        }
    }.replace('\n', ' ')

    /**
     * Wait for [startHost] to finish `host.ready` + `session.open` (or fail/exit).
     * Used by atomic dual-system switching and container runtime switching so preferences are
     * committed ONLY after the new engine truly comes online.
     */
    suspend fun awaitHandshake(timeoutMs: Long = HANDSHAKE_VERIFY_TIMEOUT_MS): Result<Unit> {
        return withTimeoutOrNull(timeoutMs) { handshakeResult.await() }
            ?: Result.failure(
                IllegalStateException(
                    buildString {
                        append("等待新引擎握手超时（${timeoutMs / 1000}s）")
                        val tail = stderrTail()
                        if (tail.isNotEmpty()) append("；stderr：").append(tail)
                    },
                ),
            )
    }

    fun startHost(open: OpenArgs, timeoutMs: Long = SERVING_PROBE_TIMEOUT_MS) {
        startHostJob?.cancel()
        startHostJob = scope.launch {
            val startedAt = System.nanoTime()
            try {
                // 优先直接消费 `host.ready` 内嵌握手载荷（0 额外 RTT）；若收到的是旧宿主无内嵌字段的
                // `host.ready`，再退回显式 `host.hello` 请求，保持向后兼容。
                val hello = if (readyHello.isCompleted) {
                    readyHello.await() ?: commands.hello(timeoutMs)
                } else {
                    val readyTimed = withTimeoutOrNull(timeoutMs) {
                        Pair(true, readyHello.await())
                    } ?: throw HostException(HostException.TIMEOUT, "等待宿主 host.ready 超时（${timeoutMs}ms）")
                    readyTimed.second ?: run {
                        val used = (System.nanoTime() - startedAt) / 1_000_000
                        commands.hello((timeoutMs - used).coerceAtLeast(30_000L))
                    }
                }
                if (hello.protocol != SUPPORTED_PROTOCOL) {
                    throw HostException("protocol", "宿主协议 v${hello.protocol}，App 只认 v$SUPPORTED_PROTOCOL（App 与 guest 里的宿主版本不一致）")
                }
                hostHello = hello
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                val remainingMs = (timeoutMs - elapsedMs).coerceAtLeast(30_000L)
                val openReply = commands.open(open, remainingMs)
                startupDiagnostics = (openReply.data as? JsonObject)?.get("diagnostics") as? JsonArray
                lastServingMs = (System.nanoTime() - startedAt) / 1_000_000
                if (!closing && _state.value == EngineState.Starting) _state.value = EngineState.Ready
                handshakeResult.complete(Result.success(Unit))
            } catch (e: HostException) {
                if (closing || stopCause == StopCause.Intentional) {
                    handshakeResult.complete(Result.failure(e))
                    return@launch
                }
                when (e.code) {
                    HostException.TIMEOUT -> handshakeResult.complete(Result.failure(e))
                    HostException.CLOSED -> handshakeResult.complete(Result.failure(e))
                    else -> {
                        lastOpenError = e.message
                        stopCause = StopCause.Unexpected
                        handshakeResult.complete(Result.failure(e))
                        _state.value = EngineState.Failed
                        reportProblem("宿主拒绝打开会话：${e.message}", rateLimited = false)
                    }
                }
            } catch (e: Throwable) {
                e.rethrowIfCancellation()
                handshakeResult.complete(Result.failure(e))
                if (!closing && stopCause != StopCause.Intentional) {
                    lastOpenError = e.message
                    stopCause = StopCause.Unexpected
                    _state.value = EngineState.Failed
                }
            }
        }
    }

    /**
     * `host.ready` 事件内嵌的握手载荷（或旧宿主发来不带握手字段的 `host.ready` / 进程退出时的 null）。
     * 使冷启动免去一次串行 `host.hello` 往返，收到 `host.ready` 立刻发 `session.open`。
     */
    private val readyHello = CompletableDeferred<app.pi.host.HostHello?>()

    /** 握手结果（命令表与能力表）；`startHost` 成功前为 null。界面按能力点亮入口，不判断引擎版本。 */
    @Volatile
    var hostHello: app.pi.host.HostHello? = null
        private set

    /** `session.open` 应答里附带的启动期诊断列表（防止早于订阅发出的 `runtime.diagnostics` 丢失）。 */
    @Volatile
    var startupDiagnostics: JsonArray? = null
        private set

    /** 宿主明确拒绝打开会话时的原话；否则 null。 */
    @Volatile
    var lastOpenError: String? = null
        private set

    private suspend fun readLoop(input: InputStream) {
        val framer = JsonlFramer()
        // Incremental, because a read boundary is arbitrary and pi's stdout is
        // usually UTF-8 CJK (three bytes per character): decoding each read on its own
        // replaces a character that straddles two reads with one `\uFFFD` per orphaned
        // byte, inside the JSON string, where nothing downstream can tell it from
        // text the model wrote. `Utf8StreamDecoder` carries the partial sequence; its
        // KDoc has the measured baseline and `Utf8StreamDecoderCheck` pins it.
        val decoder = Utf8StreamDecoder()
        val buffer = ByteArray(16 * 1024)
        var dropped = 0L
        withContext(Dispatchers.IO) {
            while (true) {
                val read = try {
                    input.read(buffer)
                } catch (error: Exception) {
                    error.rethrowIfCancellation()
                    // A closed stream is how [close] asks this loop to stop, and it is
                    // not a problem. Anything *else* here ends the process's only reader
                    // of pi's stdout: pi keeps writing until the ~64 KB pipe fills and
                    // then blocks in `write`, so the engine freezes mid-turn and every
                    // later `request` waits out its own timeout — the same "the app hangs
                    // and nothing ever comes back" state the reducer catch above exists
                    // for. Reported rather than swallowed as EOF.
                    //
                    // `closing` distinguishes the two: `close()` destroys the process,
                    // which makes this read throw on every normal teardown.
                    if (!closing) {
                        reportProblem(
                            "读取引擎输出失败，已停止读取：${error::class.java.simpleName}: ${error.message}",
                            rateLimited = false,
                        )
                    }
                    -1
                }
                if (read < 0) break
                val records = framer.feed(decoder.decode(buffer, read))
                if (framer.droppedRecords != dropped) {
                    dropped = framer.droppedRecords
                    onRecordDropped()
                }
                for (record in records) client.onLine(record)
            }
        }
        // A partial sequence at EOF is genuinely truncated input, so this is where it
        // becomes a replacement character — and the framer gets one last chance to
        // complete the record that was in flight.
        for (record in framer.feed(decoder.flush())) client.onLine(record)
        for (record in framer.flush()) client.onLine(record)
        if (framer.droppedRecords != dropped) onRecordDropped()
    }

    /**
     * A record larger than [JsonlFramer]'s cap was thrown away by the framer.
     *
     * **Why this is not silent.** The framer counts the loss (`droppedRecords`) but
     * nothing outside `:protocol`'s own unit test reads that number, so before this the
     * drop was invisible: the reader simply had one fewer record and every caller went
     * on waiting. For a *response* that is the worst possible failure mode, because the
     * wait is bounded only by the request's own timeout — 120 s by default
     * ([request]), and the replay path (`PiSessionViewModel.replayHistory` →
     * `get_entries`) has no shorter budget — so opening such a session looks exactly
     * like a hang and then silently does nothing.
     *
     * Every in-flight request is failed with the real reason instead. A dropped record
     * cannot be correlated to the request it belonged to (its id is inside the bytes
     * that were dropped), so the choice is between "answer everything that is waiting
     * with the truth" and "let something wait up to two minutes for an answer that has
     * already been destroyed". The reason names the transport, not the command, because
     * that is what actually happened.
     *
     * Reachable in practice: `get_entries` returns a whole session in **one** record,
     * and a session with a few inline images reaches tens of megabytes no matter how
     * few messages it has. "请重试" was the operative word in the old sentence and it
     * was false: the same request would produce the same record, so retrying could
     * only fail identically. See [recordTooLargeReason] for what replaced it.
     */
    private fun onRecordDropped() {
        client.failPending(recordTooLargeReason())
    }

    /**
     * What the user is told when a record was destroyed by the framer's cap.
     *
     * The three things a user-visible failure has to carry, in order:
     *
     *  1. **what happened** — one message from the engine was larger than the app can
     *     read. Naming the transport rather than the command is deliberate: the
     *     record that was dropped is gone, so the command it answered is not
     *     knowable here (`onRecordDropped`'s KDoc).
     *  2. **what the app did** — nothing was changed, nothing was sent, the session
     *     on disk is intact. It failed the *read*, not the conversation.
     *  3. **what the user can do** — and this is the part "请重试" got wrong. There
     *     is no retry that helps. What helps is a path that does not depend on that
     *     record: the transcript is rebuilt from the session **file**, which has no
     *     record cap, and the tree/entry overlay is the one remaining whole-session
     *     read. So the sentence names the file-backed action rather than a hopeful
     *     repeat.
     *
     * Kept as a function rather than a constant so the wording can be asserted by
     * the `engine` pure checks without the same string being copied into the test.
     */
    private fun recordTooLargeReason(): String =
        "这次读取没有完成：引擎把太多内容放在了一条消息里，超过了 App 能读取的上限。" +
            "会话本身没有问题，已经保存的内容都在。" +
            "重新打开这个会话会改为直接读会话文件，通常就能正常显示；" +
            "如果仍然失败，说明这条消息本身异常大，可以把会话文件导出后再处理。"

    /**
     * 宿主的一条事件。`agent` 事件的 data 就是 SDK 的 `AgentSessionEvent`，与旧 RPC 事件行同形，
     * 所以直接交给既有的解析器与 transcript reducer；其余事件原样走 [hostEvents]。
     * （epoch 过滤与 seq 跳号检测已在 [PiHostClient] 里做完。）
     */
    private fun onSignal(signal: HostSignal) {
        when (signal) {
            is HostSignal.Resync -> {
                reportProblem("事件流不连续（${signal.reason}），正在向宿主对账", rateLimited = true)
                scope.launch { runSuspendCatching { commands.snapshot() } }
            }
            is HostSignal.Event -> {
                when (signal.name) {
                    // Hot path: parse already-decoded JsonObject directly (zero re-serialization,
                    // zero double JSON parse) and do NOT flood `_hostEvents` (no collector consumes "agent").
                    "agent" -> {
                        val obj = signal.data as? JsonObject
                        if (obj != null) {
                            handleAgent(PiEvents.parse(obj))
                        } else {
                            signal.data?.let { handleAgent(PiEvents.parse(it.toString())) }
                        }
                    }
                    "host.ready" -> {
                        val embedded = (signal.data as? JsonObject)?.let(app.pi.host.HostHello::fromJsonOrNull)
                        readyHello.complete(embedded)
                        _hostEvents.tryEmit(signal)
                    }
                    "state" -> {
                        _hostEvents.tryEmit(signal)
                        commands.stateStore.offerEvent(signal.data)
                    }
                    else -> {
                        _hostEvents.tryEmit(signal)
                        extUiReducer.apply(signal.name, signal.data)?.let { _extUi.value = it }
                        if (signal.name == "ext.error") {
                            (signal.data as? JsonObject)?.let { d ->
                                handleAgent(
                                    PiEvent.ExtensionError(
                                        message = d.strOrNull("message") ?: d.strOrNull("error"),
                                        extensionPath = d.strOrNull("extensionPath"),
                                        event = d.strOrNull("event"),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Volatile
    private var compacting: Boolean = false

    private fun handleAgent(event: PiEvent) {
        when (event) {
            is PiEvent.AgentStart -> _state.value = EngineState.Busy
            is PiEvent.AgentSettled, is PiEvent.AgentEnd -> _state.value = EngineState.Ready
            is PiEvent.CompactionStart -> compacting = true
            is PiEvent.CompactionEnd -> compacting = false
            else -> Unit
        }
        try {
            synchronized(transcriptLock) { foldEvent(event) }
        } catch (error: Exception) {
            error.rethrowIfCancellation()
            val total = reducerFailureCount.incrementAndGet()
            reportProblem(
                "事件投影失败（第 $total 次）：${event.type} ${error::class.java.simpleName}: ${error.message}",
                rateLimited = false,
            )
        }
        emitEvent(event)
    }

    /** 宿主的提问直接走 [hostRequests]；阻塞型对话框在无订阅或缓冲满时进入 [rescueRequests] 兜底。 */
    private fun onHostRequest(request: HostRequest) {
        if (request.method in BLOCKING_DIALOG_METHODS) {
            if (_hostRequests.subscriptionCount.value > 0 && _hostRequests.tryEmit(request)) return
            val queued = rescueRequests.trySend(request).isSuccess
            if (!queued) undeliverableRequest(request)
        } else {
            _hostRequests.tryEmit(request)
        }
    }

    private fun undeliverable(event: PiEvent) {
        reportProblem(
            "事件流持续不可用（${RESCUE_DELIVERY_TIMEOUT_MS / 1000} 秒），已放弃投递 ${event.type}",
            rateLimited = false,
        )
    }

    private fun undeliverableRequest(request: HostRequest) {
        val answered = if (request.method == "ui.confirm") {
            respondUi(request.id, confirmed = false)
        } else {
            respondUi(request.id, cancelled = true)
        }
        reportProblem(
            "扩展对话框「${request.method}」${RESCUE_DELIVERY_TIMEOUT_MS / 1000} 秒内没能送到界面，" +
                if (answered) {
                    "已按 pi 的超时语义代为回复，避免扩展被永久堵住"
                } else {
                    "且回复也发不出去，扩展会一直等到 pi 自己的超时"
                },
            rateLimited = false,
        )
    }

    /**
     * Hand one event to [events], and make a failure to do so **visible**.
     *
     * The reader thread cannot suspend, so this is `tryEmit` — but a `tryEmit` whose
     * `false` used to be thrown away. See [_events] for what an overflow means and
     * why [CRITICAL_EVENT_TYPES] take the [rescue] path instead of being counted as a
     * drop.
     */
    private fun emitEvent(event: PiEvent) {
        if (_events.tryEmit(event)) return
        if (event.type in CRITICAL_EVENT_TYPES) {
            val queued = rescue.trySend(event).isSuccess
            reportProblem(
                if (queued) {
                    "事件流已满：${event.type} 改由兜底队列投递（会晚于相邻事件到达）"
                } else {
                    // Only reachable after `close()` closed the channel; the event is
                    // genuinely gone and saying so is the point.
                    "事件流已满且兜底队列已关闭，${event.type} 已丢弃"
                },
                rateLimited = false,
            )
            return
        }
        reportProblem(
            "事件流已满：${event.type} 已丢弃（累计 ${droppedCount.incrementAndGet()}）",
            rateLimited = true,
        )
    }

    /**
     * Record a reader-thread problem: always as state, and through [onRecordProblem]
     * when the host wired a logger.
     *
     * @param rateLimited true for the drop burst, where only the first line and every
     *        [DROP_LOG_EVERY]-th after it are announced. The state
     *        ([lastRecordProblem]) is written every time either way, so the report
     *        always shows the newest sentence.
     */
    private fun reportProblem(message: String, rateLimited: Boolean) {
        lastRecordProblem = message
        val hook = onRecordProblem ?: return
        if (rateLimited) {
            val at = droppedCount.get()
            if (at != 1L && at % DROP_LOG_EVERY != 0L) return
        }
        runSuspendCatching { hook(message) }
    }

    /**
     * Project one event into the reducer and publish it. The caller holds
     * [transcriptLock].
     *
     * The transcript is projected here, exactly once, for every event — including
     * `entry_appended`, whose payload really is on the wire (`agent-session.ts:2620`
     * emits `{type:"entry_appended", entry}`, which `modes/json-event.ts` passes
     * through and `TranscriptReducer.onEvent` projects in its
     * `PiEvent.EntryAppended` arm). A caller must NOT call `transcript.onEntry(entry)`
     * again: it would double the row. Reads of the reducer from outside this class
     * are fine; *writes* are not — every one has to go through [publish] (this
     * method, [prompt], [echoUserPrompt] and [seedHistory]), or the change index and
     * the row diff are never published (fidelity/rendering review F5).
     */
    private fun foldEvent(event: PiEvent) {
        val change: TranscriptChange = transcript.onEvent(event)
        // A `response` is pi answering a command; it never projects a row
        // (`TranscriptReducer.onEvent`'s `else -> None`), so it must not wake the
        // UI. Every other event does, even when the change is `None`, because the
        // reducer also moves `streaming` / `thinkingLevel` / `lastUsage`.
        //
        // The one exception is F8, and it is the engine half of that fix: a
        // `tool_execution_update` the reducer's 200 ms window swallowed has already
        // merged its chunk into the stored row (the `items[index] = current.copy(…)`
        // write in `TranscriptReducer.onToolUpdate`) and returns `None` from the
        // throttle on purpose; the contract is stated on `TranscriptChange` itself, in
        // its `[None]` paragraph. Nothing else moved in that call:
        // `TranscriptReducer.onToolUpdate` never touches `streaming` or `lastUsage`,
        // and its only other state is the reducer-private `suppressedToolUpdate`
        // marker, which `TranscriptReducer.finishStreaming` flushes into its own
        // return at the next turn boundary, or `TranscriptReducer.finalizeTool` clears
        // when the card finalises. Publishing it anyway would bump [revision], write a
        // [TranscriptPublication] and wake the UI for exactly the repaint the throttle
        // exists to prevent, so the throttle would buy nothing.
        //
        // The same `None` also covers an update for a tool call this reducer never
        // opened, or one with no `partialText` (the three early returns at the top of
        // `TranscriptReducer.onToolUpdate`): nothing was stored there either, so
        // skipping is just as correct.
        val throttledToolUpdate =
            event is PiEvent.ToolExecutionUpdate && change == TranscriptChange.None
        val throttledMessageDelta =
            event is PiEvent.MessageUpdate &&
                change == TranscriptChange.None &&
                transcript.hasPendingMessageDeltas()
        if (throttledMessageDelta) {
            scheduleMessageDeltaFlushLocked()
            return
        }
        if (!throttledToolUpdate && (change != TranscriptChange.None || event !is PiEvent.Response)) {
            if (!transcript.hasPendingMessageDeltas()) {
                messageDeltaFlushJob?.cancel()
                messageDeltaFlushJob = null
            }
            publish(change)
        }
    }

    /**
     * Schedule a single coalesced flush timer (~30 fps) for throttled assistant text /
     * thinking deltas so a streaming burst that pauses mid-window still reaches the UI
     * within [MESSAGE_DELTA_THROTTLE_MS]. Caller holds [transcriptLock].
     */
    private fun scheduleMessageDeltaFlushLocked() {
        if (closing) return
        val existing = messageDeltaFlushJob
        if (existing != null && existing.isActive) return
        messageDeltaFlushJob = scope.launch {
            delay(MESSAGE_DELTA_THROTTLE_MS)
            val self = coroutineContext[Job]
            synchronized(transcriptLock) {
                if (messageDeltaFlushJob !== self || closing) return@synchronized
                messageDeltaFlushJob = null
                val flushed = transcript.flushPendingMessageDeltas()
                if (flushed != TranscriptChange.None) {
                    publish(flushed)
                }
            }
        }
    }

    // ------------------------------------------------------------- publication

    /**
     * Publish one reducer effect: [change], the rows it produced, and the exact
     * rows that moved. The single writer of [revision] and [publication].
     *
     * Why the engine diffs rows itself instead of trusting `change`: see
     * [TranscriptPublication]. Every publication costs one identity scan of the row
     * list, and only one that really found a changed row pays for a reference copy
     * — so a publication that carries nothing new allocates nothing. The snapshot is
     * built under [transcriptLock] and handed out as an immutable list, so the UI
     * never reads the reducer's mutable row list across threads.
     *
     * **The caller must hold [transcriptLock].** This reads [publishedRows] and
     * [revision] and writes both, so two concurrent calls could publish two
     * revisions with the same number, or diff against a snapshot that no longer
     * belongs to the revision they report.
     *
     * Ordering is load-bearing: [publication] is written before [revision], so a
     * collector of either sees a revision that [publication] already describes.
     *
     * @param replaced the caller knows the whole list was rebuilt (`seedHistory`).
     */
    private fun publish(change: TranscriptChange, replaced: Boolean = false) {
        val current = transcript.transcript
        val previous = publishedRows
        // A shrink can only be `TranscriptReducer.reset()`,
        // and an empty `previous` is a consumer's first sight of the list: neither
        // can be described by row indices, so both are a wholesale handoff.
        val rolled = replaced || previous.isEmpty() || current.size < previous.size
        // `change == None` does **not** mean "no row moved", so it must not be used
        // to reuse the previous snapshot: F8's throttled `tool_execution_update`
        // returns `None` on purpose and leaves the row holding the text **as of the
        // last publication** — the reducer's `pendingToolOutput` accumulator owns
        // everything since (`TranscriptReducer`), and the engine never publishes a
        // throttled update, so no consumer ever sees that lag. The contract is on
        // `TranscriptChange` itself, in its `[None]` paragraph. A row reused on
        // a size check alone would be a stale row that nothing ever republishes. The
        // rows are therefore compared, not the change trusted.
        //
        // The scan runs against the reducer's live list rather than a copy, so the
        // unchanged case (the common one: a `message_update` that carried only
        // `usage`, `agent_start`, `thinking_level_changed`) allocates nothing.
        val changed = if (rolled) emptyList() else diffIndices(previous, current)
        // `changed` is empty exactly when the size is unchanged and every row is the
        // same object (`diffIndices` reports every row past the old end), so this is
        // the only case in which the previous snapshot is still the current truth.
        val rows = if (rolled || changed.isNotEmpty()) current.toList() else previous
        publishedRows = rows
        val next = ++revisionSeq
        _publication.value = TranscriptPublication(
            revision = next,
            change = change,
            rows = rows,
            changedIndices = changed,
            replaced = rolled,
            streaming = transcript.streaming,
        )
    }

    /**
     * Row indices whose element identity differs between the previous snapshot and
     * the reducer's [current] list, plus every row [current] added at the tail.
     *
     * `current` is passed live, not as a copy: this only compares by index, and
     * comparing first is what lets [publish] avoid a copy when nothing moved.
     *
     * `!==` rather than `!=`: reducer items are immutable data classes and every
     * mutation path builds a new instance (`items[i] = current.copy(...)`), so an
     * unchanged row is the *same object*, while `!=` would also compare a large
     * tool output string for equality.
     */
    private fun diffIndices(
        previous: List<TranscriptItem>,
        current: List<TranscriptItem>,
    ): List<Int> {
        val shared = minOf(previous.size, current.size)
        val changed = mutableListOf<Int>()
        for (i in 0 until shared) {
            if (previous[i] !== current[i]) changed += i
        }
        for (i in shared until current.size) changed += i
        return changed
    }

    // --------------------------------------------------------------- sending

    /**
     * 写一行到宿主的 stdin。**不阻塞调用方**：写与 flush 都在 [writeQueue] 上（界面线程一次写满管道
     * 就是一次 ANR，附件几 MB 时尤其）。写失败 → [writeBroken]，并让所有在等的命令立刻以 `closed` 失败，
     * 之后的 [writeLine] 直接抛 —— 与旧 `send` 的「入队即 true，失败看进程状态」是同一个取舍。
     */
    private fun writeLine(line: String) {
        if (writeBroken.get()) throw IOException("引擎 stdin 已断开")
        try {
            writeQueue.execute {
                runSuspendCatching {
                    writer.write(line)
                    writer.write("\n")
                    writer.flush()
                }.onFailure {
                    writeBroken.set(true)
                    client.close("写入引擎失败：${it.message}")
                }
            }
        } catch (_: RejectedExecutionException) {
            throw IOException("会话已关闭")
        }
    }

    /**
     * 回答宿主的对话框（`ui.respond`）。[confirmed] 用于 confirm 的是/否；[cancelled] 表示用户取消
     * （宿主按 pi 的语义给扩展 `undefined` / `false`）。发后不管；迟到的回答宿主答 `matched:false`，不是错误。
     *
     * @return false 表示没发出去（没有 id、或会话已关）。
     */
    fun respondUi(uiId: String, value: String? = null, confirmed: Boolean? = null, cancelled: Boolean = false): Boolean {
        if (uiId.isEmpty() || client.isClosed) return false
        val answer = when {
            confirmed != null -> JsonPrimitive(confirmed)
            value != null -> JsonPrimitive(value)
            else -> null
        }
        scope.launch { runSuspendCatching { client.respond(uiId, answer, cancelled) } }
        return true
    }

    /**
     * 发后不管的宿主命令（`session.steer` / `session.followUp` / 不回显的 `session.prompt` 等）。
     * 失败**不是**吞掉：变成一条 `PiEvent.Response(success=false)` 事件，界面沿用原来的 `lastError` 路径。
     * 需要结果的命令用 [api] / [commands]。
     */
    fun fire(cmd: String, args: JsonObject = JsonObject(emptyMap()), timeoutMs: Long? = null): Boolean {
        if (client.isClosed) return false
        val effectiveTimeoutMs = timeoutMs ?: if (cmd == "session.prompt" || cmd == "chat.send") 0L else null
        scope.launch {
            try {
                commands.call(cmd, args, timeoutMs = effectiveTimeoutMs)
            } catch (e: HostException) {
                if (e.code != HostException.CLOSED) {
                    val response = PiEvent.Response(
                        id = null,
                        command = cmd,
                        success = false,
                        error = e.message ?: e.code,
                        data = null,
                    )
                    // Retract any trailing optimistic PendingUserEcho so a rejected prompt never
                    // leaves a ghost user bubble behind or swallows the next confirmation.
                    synchronized(transcriptLock) {
                        val change = transcript.onEvent(response)
                        if (change != TranscriptChange.None) publish(change)
                    }
                    emitEvent(response)
                }
            }
        }
        return true
    }

    /**
     * Send a prompt, and mirror it into the local transcript before the wire call
     * **unless pi is going to queue it instead of delivering it**.
     *
     * The echo is local because pi's own TUI adds the user's row when
     * `message_start` arrives with `role === "user"`
     * (`modes/interactive/interactive-mode.js:2829-2832`), and the reducer here
     * appends nothing for a `user` message: it only clears the content-block maps
     * for `assistant` (the `PiEvent.MessageStart` arm of `TranscriptReducer.onEvent`).
     * Without the echo the bubble the
     * user just sent would not exist until the session was reopened and replayed
     *.
     *
     * ## Why [queued] suppresses the echo
     *
     * A message handed to pi mid-turn is not delivered when it is submitted:
     * `_queueSteer` / `_queueFollowUp` push it onto pi's own two queues
     * (`core/agent-session.js:1765-1790`) and it becomes a real user message only
     * where the agent loop drains those queues — steering after the turn's tool
     * calls (`packages/agent/src/agent-loop.js:111`, `:186`), a follow-up only once
     * the agent would otherwise stop (`:192-198`).
     *
     * Official pi draws a queued message **only** in its pending-messages area above
     * the editor (`modes/interactive/interactive-mode.js:3873-3889`, as `Steering:` /
     * `Follow-up:` lines) and adds the chat row at delivery time. Echoing here put a
     * queue entry into the transcript as a delivered bubble, and nothing ever took it
     * back out — a `clear_queue` (the 收回并编辑 path) left it behind, so re-sending
     * the same text drew it twice. Skipping the echo costs nothing: pi's own
     * `message_end` draws the row through the reducer's un-matched path
     * (`TranscriptReducer.onUserMessageEnd`), which is exactly the moment official
     * draws it.
     *
     * ## Why [streamingBehavior] is no longer nullable
     *
     * It is sent unconditionally, and that is safe in every state: pi reads it only
     * inside its `if (this.isStreaming)` branch (`core/agent-session.js:1635`) and
     * ignores it entirely on an idle agent, which then starts an ordinary turn
     * (`:1663`). Conditioning it on this app's own streaming flag is what made a send
     * in the `agent_end` → `agent_settled` gap go out with no behavior at all — the
     * app had already cleared its flag while pi had not started settling yet
     * (`agent-session.js:1053-1055` reads `_isAgentRunActive`, which only
     * `_emitAgentSettled` clears) — and pi answers a behavior-less mid-turn `prompt`
     * with `Agent is already processing. Specify streamingBehavior …` (`:1637`).
     */
    fun prompt(
        message: String,
        images: List<PiImage> = emptyList(),
        streamingBehavior: StreamingBehavior = StreamingBehavior.Steer,
        /**
         * The caller's belief that pi will queue this rather than start a turn.
         *
         * Only this app's own optimistic echo depends on it, so a stale value is
         * cheap in both directions: a stale `true` skips an echo that would have been
         * confirmed a moment later anyway, and a stale `false` leaves at worst a
         * queued message drawing its row when pi confirms delivery.
         */
        queued: Boolean = false,
    ) {
        if (!queued) echoUserPrompt(message, images)
        fire(
            "session.prompt",
            JsonObject(
                buildMap {
                    put("message", JsonPrimitive(message))
                    if (images.isNotEmpty()) put("images", HostCommands.imagesJson(images))
                    put("streamingBehavior", JsonPrimitive(streamingBehavior.wire))
                },
            ),
        )
    }

    /**
     * Mirror a message the user sent or queued into the transcript, and publish it.
     *
     * This is the publishing form of `TranscriptReducer.onUserPrompt`, and its one
     * caller is [prompt] — the optimistic row that makes the user's own message
     * visible the instant it is submitted, before pi confirms it (F1,
     * `docs/rendering-review.md`). Publishing matters: calling
     * `transcript.onUserPrompt` directly does create the row, but the change is
     * never published — no revision, no [publication] — so no consumer would see it
     * and a caller that wants the UI to show it would have to rebuild the list by
     * hand.
     *
     * It stayed a separate function after every mid-turn queue path moved onto
     * `prompt` + `streamingBehavior` (pi's own shape: `interactive-mode.js:2720`):
     * `PiSessionViewModel.send` / `sendFollowUp` used to send the bare `steer` /
     * `follow_up` commands, which carry no echo, and called this by hand. They no
     * longer do — a second echo on top of [prompt]'s would render the row twice and
     * leave a stale entry in the reducer's pending-echo queue
     * (`PendingUserEcho` in `protocol/.../Transcript.kt` declares it; the reducer
     * records one and consumes it by matching text) — so this is now [prompt]'s publisher and
     * nothing else's.
     *
     * [prompt] is the only caller, and since the queue fix it calls this only for a
     * submission that pi is about to *deliver* (`queued = false`). A message pi
     * queues gets no row until pi confirms it.
     */
    fun echoUserPrompt(text: String, images: List<PiImage> = emptyList()) {
        synchronized(transcriptLock) {
            publish(transcript.onUserPrompt(text, images))
        }
    }

    /**
     * Append an ephemeral `ctx.ui.notify` / runtime notice into the active chat stream,
     * matching official Pi 1.7.0 `interactive-mode.js` (`showExtensionNotify`).
     */
    fun appendExtensionNotice(text: String, tone: app.pi.protocol.Notice.Tone) {
        synchronized(transcriptLock) {
            val change = transcript.appendExtensionNotice(text, tone)
            if (change != app.pi.protocol.TranscriptChange.None) {
                publish(change)
            }
        }
    }

    /**
     * Rebuild the whole stream from pi's persisted entries (`get_entries`).
     *
     * `TranscriptReducer.seedFromHistory` resets the reducer first (`reset()`) and
     * then still answers `TranscriptChange.Appended(lastIndex)`, which describes one
     * appended row — so the publication is marked `replaced` and the caller must
     * adopt [TranscriptPublication.rows] wholesale instead of inserting at that
     * index.
     *
     * ## Why this is suspend, and why it builds a second reducer
     *
     * The projection is the expensive half of a replay: one row per content block,
     * plus day separators, `summarizeToolArgs` and `parseUnifiedDiff`. The frame
     * thread used to run it inside the caller's coroutine (`Main.immediate`), which
     * is what froze the UI when a long session was opened — the JSON parse was
     * already off the frame thread (the `PiEvents.parse` in [readLoop]), so moving
     * that was moving the cheap half.
     *
     * So the projection runs on [Dispatchers.Default] against a **fresh**
     * [TranscriptReducer], which needs no synchronization at all: it is built on one
     * thread and no other thread can see it until [adoptSeededTranscript] swaps it
     * in. The old design mutated the live reducer from the caller's thread while the
     * reader thread kept folding events into the same instance.
     *
     * ## The window this leaves
     *
     * Events pi sends between the `get_entries` response and the take-over are folded
     * into the *previous* reducer and are then dropped with it. The window is the
     * projection itself (41.84 ms for a 2000-entry session on a desktop JVM, not
     * measured on a phone) and the callers are session switches, forks, clones and
     * attach — points where pi is idle. Before this change the same window was not a
     * dropped update but a data race on the reducer's list, so this is strictly
     * better, not a regression; a lossless version would have to queue the events
     * that arrive during the projection and fold them in after the swap.
     */
    suspend fun seedHistory(entries: List<JsonObject>) {
        val attempt = seedAttempts.incrementAndGet()
        val seeded = withContext(Dispatchers.Default) {
            TranscriptReducer(messageDeltaThrottleMs = MESSAGE_DELTA_THROTTLE_MS).also { it.seedFromHistory(entries) }
        }
        adoptSeededTranscript(seeded, attempt)
    }

    /**
     * Take over [seeded] as this session's reducer, and publish the whole new row
     * list as a replacement.
     *
     * The swap and the publication are one critical section: a reader-thread event
     * folded between the two would otherwise be published against a snapshot that
     * belongs to the session we are replacing. Two consequences worth knowing:
     *
     *  - [TranscriptChange.None] is published on purpose — the reducer's own answer
     *    for the seed (`Appended(lastIndex)`) describes one row of a list that was
     *    rebuilt wholesale, so `replaced = true` is the honest description and a
     *    consumer must adopt [TranscriptPublication.rows]. Consumers already must
     *    not branch on the change kind;
     *  - the new reducer starts with `streaming = false` (`TranscriptReducer.reset`),
     *    exactly as the old in-place seed did, so a take-over during a live turn
     *    would report the turn as finished. No caller does that today: every
     *    [seedHistory] call follows `switch_session` / `new_session` / `fork` /
     *    `clone` or attach, where pi is idle.
     *
     * An [attempt] that is not newer than the last one adopted is dropped: see
     * [seedAttempts]. Nothing is published for it, so the newest session stays on
     * screen.
     */
    private fun adoptSeededTranscript(seeded: TranscriptReducer, attempt: Long) {
        synchronized(transcriptLock) {
            if (attempt <= adoptedSeedAttempt) return
            adoptedSeedAttempt = attempt
            messageDeltaFlushJob?.cancel()
            messageDeltaFlushJob = null
            reducer = seeded
            publish(TranscriptChange.None, replaced = true)
        }
    }

    /**
     * Losslessly prepend an older active-branch history page ahead of the current transcript
     * without clearing newly chatted messages or disturbing an active streaming turn.
     *
     * Guards against racing with a newer [seedHistory] session switch via [adoptedSeedAttempt].
     */
    suspend fun prependHistory(olderEntries: List<JsonObject>): Int {
        if (olderEntries.isEmpty()) return 0
        val baseAttempt = synchronized(transcriptLock) { adoptedSeedAttempt }
        val prepared = withContext(Dispatchers.Default) {
            TranscriptReducer(messageDeltaThrottleMs = 0L).also { it.seedFromHistory(olderEntries) }
        }
        return synchronized(transcriptLock) {
            if (adoptedSeedAttempt != baseAttempt) return@synchronized 0
            val added = reducer.prependPrepared(prepared)
            if (added > 0) {
                publish(TranscriptChange.None, replaced = true)
            }
            added
        }
    }

    /**
     * Take every queued message back out of pi **without** touching the turn in
     * flight: pi's `app.message.dequeue` (`alt+up`), wired to that keybinding at
     * `modes/interactive/interactive-mode.js:2463` and implemented by
     * `restoreQueuedMessagesToEditor()` (`:3891-3910`) — which is
     * `clearAllQueues()` + put the text back in the editor, and only aborts when the
     * caller passes `{ abort: true }` (`:3896-3898`, `:3906-3908`).
     *
     * Everything queued comes back at once, matching pi: `clear_queue` takes no
     * argument and its handler returns the whole `session.clearQueue()`
     * (`rpc-types.d.ts:34-36`, `rpc-mode.js:331-333`,
     * `core/agent-session.js:1915-1922`), and pi's pending-messages display is a
     * read-only list under a single "edit all queued messages" hint
     * (`interactive-mode.js:3873-3889`) — there is no per-message dequeue to
     * reproduce.
     *
     * The queue text is read from the **`clear_queue` response**, not from
     * `get_state`. `clear_queue` answers with the arrays it just removed
     * (`rpc-mode.js:331-333` returns `session.clearQueue()`, i.e.
     * `{steering, followUp}` — `core/agent-session.js:1915-1922`), while `get_state`
     * carries no queue arrays at all (`RpcSessionState`, `rpc-types.d.ts:148-161`,
     * has only `pendingMessageCount` at `:160`). Reading them off `get_state`
     * therefore always produced two empty lists: pi emptied its queue and the text
     * was never handed back, so pressing Stop silently destroyed whatever the user
     * had queued.
     */
    suspend fun drainQueue(): List<String> {
        val cleared = api.clearQueue()
        return cleared.steering + cleared.followUp
    }

    /**
     * pi's Escape: [drainQueue], then abort — and the queue contents come back to
     * the caller so the composer can restore them
     *.
     *
     * The abort is unconditional and comes **after** the drain, exactly as
     * `restoreQueuedMessagesToEditor({ abort: true })` orders it — the queue is
     * cleared at `interactive-mode.js:3892` and the abort follows at `:3906-3908`,
     * with pi's Escape handler as the caller (`:2416-2418`): a `clear_queue` that
     * failed must not leave a turn running that the user asked to stop.
     */
    suspend fun stopAndDrainQueue(): List<String> {
        val restored = drainQueue()
        api.abort()
        return restored
    }

    /**
     * Close pi **after** letting it finish the turn it is in.
     *
     * Why [close] alone is not enough: pi writes a session entry when a message
     * *ends* (`agent-session.ts:669-691` → `SessionManager.appendMessage`), and
     * `_persist` does not create the session file at all until the first assistant
     * message of the session has ended (`session-manager.ts:1029-1052`) — a session
     * whose reply never lands is not on disk, and a later turn's assistant message
     * only reaches the file at its own `message_end`. [close] shuts pi's stdin, and
     * pi treats a closed stdin as "exit now" (`rpc-mode.ts:805-807` calls
     * `shutdown()`, which unsubscribes and exits without waiting for the agent), so
     * a turn that is still streaming is missing from the conversation that is left
     * behind — the second half of "I left the app and the conversation was gone".
     *
     * The fix is pi's own command, not a delay: the `abort` handler awaits
     * `session.abort()`, which awaits `waitForIdle()` (`agent-session.ts:1640-1646`),
     * so its **response** arrives only after the turn has stopped — and an aborted
     * assistant message is persisted like any other `message_end`. `get_state`
     * decides whether that is needed at all, using pi's own flags rather than the
     * local `Busy` state, which flips to ready on `agent_end` while a compaction may
     * still be running (`PiEvent.AgentEnd` and `PiEvent.AgentSettled` both map to
     * `Ready`).
     *
     * Bounded on purpose: this runs while a screen is going away, so a pi that never
     * answers must not hold the teardown forever. Every failure path falls through
     * to [close] — a hard kill is worse than a clean stop, but it is not worse than
     * leaking the process.
     */
    suspend fun closeAfterSettling(timeoutMs: Long = SETTLE_TIMEOUT_MS) {
        stopCause = StopCause.Intentional
        if (alreadyExited()) {
            close()
            return
        }
        val cachedState = commands.stateStore.state.value
        val knownIdle = _state.value == EngineState.Ready &&
            !compacting &&
            cachedState != null &&
            !cachedState.isStreaming &&
            !cachedState.isCompacting
        if (!knownIdle) {
            runSuspendCatching {
                val snapshot = withTimeout(minOf(timeoutMs, 5_000L)) { commands.snapshot() }
                val streaming = (snapshot["isStreaming"] as? JsonPrimitive)?.content == "true"
                val isCompacting = (snapshot["isCompacting"] as? JsonPrimitive)?.content == "true"
                if (streaming || isCompacting) {
                    withTimeout(timeoutMs) { commands.call("session.abort", timeoutMs = timeoutMs) }
                }
            }
        }
        // Ask sdk-host to run `runtime.dispose()` & extension `session_shutdown` hooks cleanly
        // before hard-killing the process.
        runSuspendCatching {
            withTimeout(2_500L) { commands.shutdown(2_500L) }
        }
        runSuspendCatching {
            withContext(Dispatchers.IO) { process.waitFor(2, TimeUnit.SECONDS) }
        }
        close()
    }

    /** True once the process is gone: either the OS says so, or the state machine does. */
    private fun alreadyExited(): Boolean =
        !process.isAlive ||
            _state.value == EngineState.Stopped ||
            _state.value == EngineState.Failed

    fun close() {
        stopCause = StopCause.Intentional
        closing = true
        handshakeResult.complete(Result.failure(IllegalStateException("会话已主动关闭")))
        startHostJob?.cancel()
        messageDeltaFlushJob?.cancel()
        messageDeltaFlushJob = null
        val drainAndDestroy = {
            runSuspendCatching {
                writeQueue.execute { runSuspendCatching { writer.close() } }
                writeQueue.shutdown()
                writeQueue.awaitTermination(WRITER_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            runSuspendCatching { process.destroy() }
            runSuspendCatching { writeQueue.shutdownNow() }
        }
        // 绝不在主线程阻塞等待 1s 管道排空；若调用方在主线程则移交独立守护线程异步收尾。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Thread(Runnable { drainAndDestroy() }, "pi-session-close").apply {
                isDaemon = true
                start()
            }
        } else {
            drainAndDestroy()
        }
        readyHello.complete(null)
        client.close("会话已关闭")
        readerJob?.cancel()
        signalJob?.cancel()
        requestJob?.cancel()
        stderrJob?.cancel()
        waitJob?.cancel()
        // The rescue drain belongs to this session, not to the scope it was launched
        // in (the host's IO scope outlives every session). Closing the channel ends
        // the `for` loop, and the cancel covers the case where the drain is parked in
        // `emit` because a collector is behind.
        runSuspendCatching { rescue.close() }
        rescueJob?.cancel()
        runSuspendCatching { rescueRequests.close() }
        rescueRequestJob?.cancel()
        _state.value = EngineState.Stopped
    }

    companion object {
        /** Timeout for awaiting `host.ready` + `session.open` during atomic system/runtime switches. */
        const val HANDSHAKE_VERIFY_TIMEOUT_MS = 35_000L

        /** Keep diagnostics bounded; the settings screen shows the tail. */
        private const val MAX_STDERR_CHARS = 64 * 1024

        /**
         * How many events may be in flight for a collector that is behind, before
         * [emitEvent] starts losing them.
         *
         * 256 was already the value; it is named now because the number is a
         * behaviour boundary rather than a detail: it is how far the **main thread**
         * may fall behind the reader thread (a long frame, a dialog, a synchronous
         * call) before anything is dropped.
         */
        private const val EVENT_BUFFER = 256

        /**
         * The event kinds [emitEvent] refuses to drop, by wire type.
         *
         * Each one is a *decision* the App makes rather than a delta it paints:
         *
         *  - `extension_ui_request` — pi blocks the extension until the App answers
         *    (`ui/extension/ExtensionUi.kt`), so a dropped one is a turn that never
         *    ends and never says why;
         *  - `agent_settled` / `agent_end` — the turn boundary the ViewModel turns
         *    into `refreshState` and the stats refresh;
         *  - `compaction_start` / `compaction_end` — the flag that decides whether the
         *    next message may be sent as a `prompt` or has to be a `follow_up`;
         *    losing the end leaves the App believing a compaction is still running.
         *
         * Deliberately **not** here: `response` (its caller is the pending
         * `CompletableDeferred`, which `handle` completes directly, so the flow copy
         * is a convenience) and every delta (`message_update`,
         * `tool_execution_update`, …), which the transcript reducer has already folded
         * by the time this runs.
         */
        private val CRITICAL_EVENT_TYPES = setOf(
            "agent_settled",
            "agent_end",
            "compaction_start",
            "compaction_end",
        )

        /** One log line per this many dropped events, plus the first. */
        private const val DROP_LOG_EVERY = 100L

        /**
         * How long a rescued event may wait for the collector before it is abandoned
         * (and, for a blocking dialogue, answered — see [undeliverable]).
         *
         * Long enough that a merely busy phone (`StateFlow` delivery is on the frame
         * thread) never hits it, short enough that "pi is waiting for a dialogue the App
         * cannot show" is a bounded state rather than a hang. pi's own dialog timeouts,
         * when an extension sets one, are shorter and resolve the request first; this is
         * the App's own floor under that.
         */
        private const val RESCUE_DELIVERY_TIMEOUT_MS = 30_000L

        /**
         * The `extension_ui_request` methods that **block the extension** until they are
         * answered (`ExtensionDialogMethod`'s wire names, which the UI layer routes to a
         * dialog). The remaining methods (`notify`, `setStatus`, `setWidget`,
         * `set_editor_text`) are one-way and must not be answered here.
         */
        private val BLOCKING_DIALOG_METHODS = setOf("ui.select", "ui.confirm", "ui.input", "ui.editor")

        /**
         * How much of the captured stderr travels in the failure sentence a waiting
         * caller receives.
         *
         * Small on purpose: this text is rendered in a snackbar and on the failure
         * screen, and both are one line tall in practice. The full capture is what
         * the diagnostic report exports.
         */
        private const val EXIT_STDERR_TAIL_CHARS = 400

        /**
         * How long the most recent engine took to answer its first command, in
         * milliseconds, or null while none has.
         *
         * Process-wide rather than per-session because the reader is 设置 →
         * 运行时与诊断, which has no `PiEngineSession` to ask — the same shape as
         * `PiEngineService.isWakeLockHeld()`, which the runtime rows already read for
         * exactly this reason. Written only by [startHost], which is the boot path
         * every engine goes through (`PiEngineHost.bootLocked`).
         */
        @Volatile
        var lastServingMs: Long? = null
            private set

        /**
         * How long [startHost] waits for pi's first answer.
         *
         * Generous on purpose, and deliberately longer than [request]'s own default:
         * the probe is measuring a cold start under proot on a phone, which is the
         * slowest path in this app, and a timeout here is not an error — it only
         * leaves the UI saying 启动中 (see [startHost]).
         */
        private const val SERVING_PROBE_TIMEOUT_MS = 300_000L

        /**
         * How long [closeAfterSettling] waits for pi to answer `get_state` and the
         * follow-up `abort`.
         *
         * Far shorter than [request]'s own default and shorter than any LLM call on
         * purpose: pi's `abort` returns as soon as the turn stops, which is a local
         * state transition plus the write of the aborted message, so the only reason
         * to wait this long is a phone that is out of CPU under proot. Past that the
         * session is closed anyway; the alternative to a bounded wait is an app that
         * cannot be left.
         */
        private const val SETTLE_TIMEOUT_MS = 30_000L

        /** 本 App 讲的线协议版本（docs/sdk-host/protocol.md）。 */
        private const val SUPPORTED_PROTOCOL = 1

        /**
         * How long [close] waits for the writer thread to finish what it was given.
         *
         * Long enough for a few megabytes of attachment to reach a pi that is reading,
         * short enough that tearing a screen down is never perceptible. Reaching it
         * means a write is parked on a full pipe, and the `process.destroy()` that
         * follows is the thing that ends the wait.
         */
        private const val WRITER_DRAIN_TIMEOUT_MS = 1_000L

        private fun JsonObject.strOrNull(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /**
         * Start an engine described by a command line that already includes
         * proot. Kept as a factory so production code passes the proot argv and
         * tests can pass a bare `node`.
         */
        fun spawn(
            argv: List<String>,
            env: Map<String, String>,
            cwd: File,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ): PiEngineSession {
            val builder = ProcessBuilder(argv)
                .directory(cwd)
                .redirectErrorStream(false)
            builder.environment().putAll(env)
            val process = app.pi.runtime.PersistentProcessSpawner.start(builder)
            return PiEngineSession(process, scope).also { it.start() }
        }
    }
}
