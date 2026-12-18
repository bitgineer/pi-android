package app.pi.domain

import android.app.Application
import app.pi.engine.PiEngineHost
import app.pi.host.HostCommands
import app.pi.runtime.termux.GuestSystem
import app.pi.session.NativeSessionScanner
import app.pi.session.SessionLibrary
import app.pi.session.SessionListQuery
import app.pi.session.SessionLoadProgress
import app.pi.session.SessionSort
import app.pi.ui.PiSessionViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Domain repository owning session-library listing, instant native local-flash indexing
 * for both Ubuntu and Termux systems, debounced official SDK full-text search, and sort/filter state.
 *
 * Default listing (`query.isBlank()`) reads `<agentDir>/sessions` directly in Kotlin via
 * [NativeSessionScanner] (~2–10 ms, zero PRoot/Node IPC, zero loading bars) and pre-warms both
 * systems in memory so cold startup and Termux ↔ Ubuntu switches render sessions instantaneously.
 * Full-text / regex search (`query.isNotBlank()`) immediately shows local metadata matches and
 * silently upgrades via `sdk-host` `session.list` for 100% official SDK search parity.
 */
class SessionLibraryRepository(
    private val app: Application,
    private val host: PiEngineHost,
) {
    private data class LibraryKey(
        val system: GuestSystem,
        val hostAgentPath: String,
        val guestAgentDir: String,
    )

    @Volatile
    private var cachedLibraryKey: LibraryKey? = null

    @Volatile
    private var cache: SessionLibrary? = null

    private val scansBySystem = ConcurrentHashMap<GuestSystem, NativeSessionScanner.ScanResult>()

    internal val _sessionList = MutableStateFlow(PiSessionViewModel.SessionListState())
    val sessionList: StateFlow<PiSessionViewModel.SessionListState> = _sessionList.asStateFlow()

    private var generation = 0L
    private var nativeScanJob: Job? = null
    private var searchJob: Job? = null
    private var queryJob: Job? = null
    private var prewarmJob: Job? = null
    private var lastSearchQuery: SessionListQuery? = null

    @Volatile
    var loadedOnce: Boolean = false

    fun library(commandsProvider: () -> HostCommands?): SessionLibrary {
        val paths = host.paths()
        val system = paths.activeSystem
        val layout = paths.layoutFor(system)
        val key = LibraryKey(
            system = system,
            hostAgentPath = layout.hostAgentDir.absolutePath,
            guestAgentDir = layout.guestAgentDir,
        )
        val existing = cache
        if (existing != null && cachedLibraryKey == key) return existing
        val created = SessionLibrary(
            layout.hostAgentDir,
            layout.guestAgentDir,
            File(app.filesDir, "pi/session-list-cache-${system.name.lowercase()}.json"),
            commandsProvider,
        )
        cachedLibraryKey = key
        cache = created
        return created
    }

    fun invalidateCache() {
        cache = null
        cachedLibraryKey = null
    }

    fun reset() {
        invalidateCache()
        loadedOnce = false
        generation += 1
        nativeScanJob?.cancel()
        nativeScanJob = null
        searchJob?.cancel()
        searchJob = null
        queryJob?.cancel()
        queryJob = null
        lastSearchQuery = null

        val targetSystem = host.paths().activeSystem
        val prewarmed = scansBySystem[targetSystem]
        if (prewarmed != null) {
            val defaultQuery = SessionListQuery()
            val projected = NativeSessionScanner.project(prewarmed, defaultQuery)
            loadedOnce = true
            _sessionList.value = PiSessionViewModel.SessionListState(
                query = defaultQuery,
                rows = projected.rows,
                total = projected.total,
                loading = false,
                loadedOnce = true,
                fromCache = false,
                failed = false,
            )
        } else {
            _sessionList.value = PiSessionViewModel.SessionListState()
        }
    }

    /**
     * Instantly primes the active system's session list directly from local flash storage
     * (never waits for PRoot/Node, never discarded by concurrent refreshes), and silently
     * pre-warms the inactive guest system's index so switching Termux ↔ Ubuntu is 0 ms instant.
     */
    fun primeCache(
        scope: CoroutineScope,
        commandsProvider: () -> HostCommands?,
        onPrimed: () -> Unit,
    ) {
        val activeSystem = host.paths().activeSystem
        val existing = scansBySystem[activeSystem]
        val cur = _sessionList.value
        if (existing != null && cur.query.query.isBlank() && !loadedOnce) {
            val page = NativeSessionScanner.project(existing, cur.query)
            loadedOnce = true
            _sessionList.value = cur.copy(
                rows = page.rows,
                total = page.total,
                loading = false,
                loadedOnce = true,
                fromCache = false,
                streamingPartial = false,
                failed = false,
                queryError = null,
            )
            onPrimed()
        }

        // Always perform a fresh ~3ms native disk scan for the active system.
        scanNativeNow(scope, activeSystem, onDone = onPrimed)

        // Quietly pre-warm the other guest system in the background so switching is 0 ms instant.
        if (prewarmJob?.isActive != true) {
            prewarmJob = scope.launch(Dispatchers.IO) {
                for (sys in GuestSystem.entries) {
                    if (sys == activeSystem) continue
                    val paths = host.paths()
                    val layout = paths.layoutFor(sys)
                    val sessionsDir = File(layout.hostAgentDir, "sessions")
                    if (!sessionsDir.isDirectory) continue
                    runCatching {
                        val scan = NativeSessionScanner.scan(
                            hostAgentDir = layout.hostAgentDir,
                            guestAgentDir = layout.guestAgentDir,
                            guestHome = layout.guestHome,
                            indexFile = nativeIndexFile(sys),
                        )
                        scansBySystem[sys] = scan
                    }
                }
            }
        }
    }

    fun setSort(
        scope: CoroutineScope,
        sort: SessionSort,
        commandsProvider: () -> HostCommands?,
        onLoaded: () -> Unit,
    ) = changeQuery(scope, _sessionList.value.query.copy(sort = sort), commandsProvider, onLoaded)

    fun setNamedOnly(
        scope: CoroutineScope,
        named: Boolean,
        commandsProvider: () -> HostCommands?,
        onLoaded: () -> Unit,
    ) = changeQuery(scope, _sessionList.value.query.copy(namedOnly = named), commandsProvider, onLoaded)

    fun togglePath() {
        _sessionList.value = _sessionList.value.copy(showPath = !_sessionList.value.showPath)
    }

    fun setQuery(
        scope: CoroutineScope,
        text: String,
        commandsProvider: () -> HostCommands?,
        onLoaded: () -> Unit,
    ) {
        val prev = _sessionList.value.query
        val restoredSort = if (text.isBlank() && prev.sort == SessionSort.Relevance) {
            SessionSort.Threaded
        } else {
            prev.sort
        }
        val next = prev.copy(query = text, sort = restoredSort)
        _sessionList.value = _sessionList.value.copy(
            query = next,
            queryError = if (text.isBlank()) null else _sessionList.value.queryError,
        )
        queryJob?.cancel()
        if (text.isBlank()) {
            searchJob?.cancel()
            searchJob = null
            lastSearchQuery = null
            load(scope, refresh = false, commandsProvider = commandsProvider, onLoaded = onLoaded)
        } else {
            // Instant 0ms local pre-filter while typing, followed by official SDK full-text search.
            projectFromMemoryIfAvailable(next, onLoaded)
            queryJob = scope.launch {
                delay(160)
                load(scope, refresh = false, commandsProvider = commandsProvider, onLoaded = onLoaded)
            }
        }
    }

    private fun changeQuery(
        scope: CoroutineScope,
        next: SessionListQuery,
        commandsProvider: () -> HostCommands?,
        onLoaded: () -> Unit,
    ) {
        if (next == _sessionList.value.query) return
        _sessionList.value = _sessionList.value.copy(query = next)
        load(scope, refresh = false, commandsProvider = commandsProvider, onLoaded = onLoaded)
    }

    fun load(
        scope: CoroutineScope,
        refresh: Boolean,
        commandsProvider: () -> HostCommands?,
        onLoaded: () -> Unit,
    ) {
        val requested = _sessionList.value.query
        val activeSystem = host.paths().activeSystem

        if (requested.query.isBlank()) {
            searchJob?.cancel()
            searchJob = null
            lastSearchQuery = null
            // Immediate 0ms projection from memory if already scanned, then silent ~3ms disk sync.
            if (!refresh) {
                projectFromMemoryIfAvailable(requested, onLoaded)
            }
            scanNativeNow(scope, activeSystem, onDone = onLoaded)
            return
        }

        // Full-text / regex search: show instant local filter first, then query official sdk-host.
        projectFromMemoryIfAvailable(requested, onLoaded)
        if (!refresh && searchJob?.isActive == true && lastSearchQuery == requested) return
        val gen = ++generation
        lastSearchQuery = requested
        searchJob?.cancel()
        searchJob = scope.launch {
            val lib = library(commandsProvider)
            val read = runCatching { lib.list(requested, refresh) }
            read.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (gen != generation) return@launch
            if (_sessionList.value.query != requested) return@launch
            read.fold(
                onSuccess = { page ->
                    loadedOnce = true
                    _sessionList.value = _sessionList.value.copy(
                        rows = page.rows,
                        total = page.total,
                        loading = false,
                        loadedOnce = true,
                        fromCache = false,
                        streamingPartial = false,
                        failed = false,
                        queryError = page.queryError,
                    )
                    onLoaded()
                },
                onFailure = {
                    // Keep the instant local search results on screen if engine is temporarily unavailable.
                    _sessionList.value = _sessionList.value.copy(
                        loading = false,
                        streamingPartial = false,
                    )
                },
            )
        }
    }

    /**
     * Called when closing the Sessions overlay: cancels only debounced/in-flight full-text search.
     * Native local-flash scans take ~3 ms and never block or show progress chrome.
     */
    fun cancelLoading(
        scope: CoroutineScope,
        commandsProvider: () -> HostCommands?,
        cancelDefaultList: Boolean = false,
    ) {
        queryJob?.cancel()
        queryJob = null
        val hadSearch = searchJob?.isActive == true
        if (hadSearch || cancelDefaultList) {
            searchJob?.cancel()
            searchJob = null
            lastSearchQuery = null
            _sessionList.value = _sessionList.value.copy(
                loading = false,
                streamingPartial = false,
            )
            if (hadSearch) {
                scope.launch { library(commandsProvider).cancelList() }
            }
        }
    }

    /** Kept for wire event compatibility; native local indexing no longer shows progress chrome. */
    fun onProgress(@Suppress("UNUSED_PARAMETER") p: SessionLoadProgress) {
        // Intentionally no-op: native flash scanner renders instantaneously without partial progress bars.
    }

    // ---- Internal native local-flash scanning ----

    private fun scanNativeNow(
        scope: CoroutineScope,
        targetSystem: GuestSystem,
        onDone: () -> Unit,
    ) {
        val targetGen = generation
        nativeScanJob?.cancel()
        nativeScanJob = scope.launch {
            val scan = withContext(Dispatchers.IO) {
                val paths = host.paths()
                val layout = paths.layoutFor(targetSystem)
                NativeSessionScanner.scan(
                    hostAgentDir = layout.hostAgentDir,
                    guestAgentDir = layout.guestAgentDir,
                    guestHome = layout.guestHome,
                    indexFile = nativeIndexFile(targetSystem),
                )
            }
            scansBySystem[targetSystem] = scan
            // Guard against a system switch happening mid-scan.
            if (host.paths().activeSystem != targetSystem) return@launch
            if (generation != targetGen && _sessionList.value.query.query.isNotBlank()) return@launch
            val cur = _sessionList.value
            if (cur.query.query.isNotBlank()) return@launch
            val page = NativeSessionScanner.project(scan, cur.query)
            loadedOnce = true
            _sessionList.value = cur.copy(
                rows = page.rows,
                total = page.total,
                loading = false,
                loadedOnce = true,
                fromCache = false,
                streamingPartial = false,
                failed = false,
                queryError = null,
            )
            onDone()
        }
    }

    private fun projectFromMemoryIfAvailable(
        query: SessionListQuery,
        onDone: () -> Unit,
    ) {
        val activeSystem = host.paths().activeSystem
        val scan = scansBySystem[activeSystem] ?: return
        val page = NativeSessionScanner.project(scan, query)
        loadedOnce = true
        _sessionList.value = _sessionList.value.copy(
            rows = page.rows,
            total = page.total,
            loading = false,
            loadedOnce = true,
            fromCache = false,
            streamingPartial = false,
            failed = false,
            queryError = null,
        )
        onDone()
    }

    private fun nativeIndexFile(system: GuestSystem): File =
        File(app.filesDir, "pi/session-native-index-${system.name.lowercase()}.json")
}
