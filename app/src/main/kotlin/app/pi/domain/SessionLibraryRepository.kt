package app.pi.domain

import android.app.Application
import app.pi.engine.PiEngineHost
import app.pi.host.HostCommands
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

/**
 * Domain repository owning session-library listing, disk cache priming,
 * debounced full-text query, sort/filter state, and streaming progress updates.
 */
class SessionLibraryRepository(
    private val app: Application,
    private val host: PiEngineHost,
) {
    @Volatile
    private var cache: SessionLibrary? = null

    internal val _sessionList = MutableStateFlow(PiSessionViewModel.SessionListState())
    val sessionList: StateFlow<PiSessionViewModel.SessionListState> = _sessionList.asStateFlow()

    private var generation = 0L
    private var loadJob: Job? = null
    private var queryJob: Job? = null
    private var primed = false

    var loadedOnce: Boolean = false

    fun library(commandsProvider: () -> HostCommands?): SessionLibrary =
        cache ?: SessionLibrary(
            host.paths().agentDir,
            host.guestAgentDir,
            File(
                app.filesDir,
                "pi/session-list-cache-${host.paths().activeSystem.name.lowercase()}.json",
            ),
            commandsProvider,
        ).also { cache = it }

    fun invalidateCache() {
        cache = null
    }

    fun reset() {
        primed = false
        loadedOnce = false
        generation += 1
        loadJob?.cancel()
        loadJob = null
        queryJob?.cancel()
        queryJob = null
        _sessionList.value = PiSessionViewModel.SessionListState()
    }

    fun primeCache(
        scope: CoroutineScope,
        commandsProvider: () -> HostCommands?,
        onPrimed: () -> Unit,
    ) {
        if (primed) return
        primed = true
        scope.launch {
            val cached = withContext(Dispatchers.IO) {
                library(commandsProvider).readCache(_sessionList.value.query)
            } ?: return@launch
            if (!loadedOnce && !_sessionList.value.streamingPartial) {
                _sessionList.value = _sessionList.value.copy(
                    rows = cached.rows,
                    total = cached.total,
                    fromCache = true,
                )
                onPrimed()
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
            load(scope, refresh = false, commandsProvider = commandsProvider, onLoaded = onLoaded)
        } else {
            queryJob = scope.launch {
                delay(180)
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
        val gen = ++generation
        val requested = _sessionList.value.query
        loadJob?.cancel()
        _sessionList.value = _sessionList.value.copy(loading = true, loaded = 0, loadTotal = 0)
        loadJob = scope.launch {
            val lib = library(commandsProvider)
            val read = runCatching { lib.list(requested, refresh) }
            read.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (gen != generation) return@launch
            read.fold(
                onSuccess = { page ->
                    loadedOnce = true
                    _sessionList.value = _sessionList.value.copy(
                        rows = page.rows,
                        total = page.total,
                        loading = false,
                        fromCache = false,
                        streamingPartial = false,
                        failed = false,
                        queryError = page.queryError,
                    )
                    onLoaded()
                    withContext(Dispatchers.IO) { lib.writeCache(requested, page.raw, page.total) }
                },
                onFailure = {
                    _sessionList.value = _sessionList.value.copy(
                        loading = false,
                        streamingPartial = false,
                        failed = true,
                    )
                },
            )
        }
    }

    fun cancelLoading(
        scope: CoroutineScope,
        commandsProvider: () -> HostCommands?,
    ) {
        val active = loadJob?.isActive == true
        queryJob?.cancel()
        queryJob = null
        if (!active) return
        generation += 1
        loadJob?.cancel()
        loadJob = null
        _sessionList.value = _sessionList.value.copy(
            loading = false,
            streamingPartial = false,
        )
        scope.launch { library(commandsProvider).cancelList() }
    }

    fun onProgress(p: SessionLoadProgress) {
        val cur = _sessionList.value
        if (!cur.loading || p.scope != cur.query.scope) return
        val adoptPartial = p.rows != null && (cur.rows.isEmpty() || cur.streamingPartial)
        _sessionList.value = cur.copy(
            loaded = p.loaded,
            loadTotal = p.total,
            rows = if (adoptPartial) p.rows!! else cur.rows,
            fromCache = if (adoptPartial) false else cur.fromCache,
            streamingPartial = if (adoptPartial) true else cur.streamingPartial,
        )
    }
}
