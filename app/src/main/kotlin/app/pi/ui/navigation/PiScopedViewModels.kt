package app.pi.ui.navigation

import android.app.Application
import android.content.Context
import androidx.annotation.Keep
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pi.PiApplication
import app.pi.di.PiAppGraph
import app.pi.domain.AutocompleteRepository
import app.pi.domain.EngineRuntimeRepository
import app.pi.domain.ExtensionRenderRepository
import app.pi.domain.NavigationOverlayRepository
import app.pi.domain.SettingsRepository
import app.pi.domain.WorkspaceRepository
import app.pi.runtime.WorkspaceStore
import app.pi.ui.OverlaySlot
import app.pi.ui.OverlayView
import app.pi.ui.RuntimeSwitchState
import app.pi.ui.theme.PiResolvedTheme
import app.pi.ui.theme.PiThemeEntry
import app.pi.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@VisibleForTesting
internal var scopedViewModelTestContainer: PiAppGraph? = null

internal fun containerOf(app: Application): PiAppGraph =
    (app as? PiApplication)?.graph
        ?: scopedViewModelTestContainer
        ?: error(
            "PiScopedViewModels requires PiApplication (got ${app::class.java.name}). " +
                "Never instantiate a duplicate PiAppGraph/PiEngineHost silently.",
        )

/**
 * Route-scoped UI chrome state owned by [ChatRouteViewModel] for `PiRoute.Chat`.
 */
data class ChatRouteUiState(
    val wideSidebarOpen: Boolean = true,
)

/**
 * Route-scoped ViewModel bound to `PiRoute.Chat` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`.
 *
 * Owns chat-route chrome state (collapsible wide-screen session sidebar) and
 * coordinates chat-scoped overlays/autocomplete without leaking into the global
 * `PiSessionViewModel`.
 */
@Keep
class ChatRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = containerOf(app)
    val extensionRender: ExtensionRenderRepository get() = graph.extensionRender
    val navOverlay: NavigationOverlayRepository get() = graph.navigationOverlay
    val autocomplete: AutocompleteRepository get() = graph.autocomplete

    private val _uiState = MutableStateFlow(ChatRouteUiState())
    val uiState: StateFlow<ChatRouteUiState> = _uiState.asStateFlow()

    fun toggleWideSidebar() {
        _uiState.update { it.copy(wideSidebarOpen = !it.wideSidebarOpen) }
    }

    fun setWideSidebarOpen(open: Boolean) {
        _uiState.update { it.copy(wideSidebarOpen = open) }
    }

    fun openSessionsOverlay() {
        navOverlay.raiseOverlay(OverlaySlot.SessionList, OverlayView.List)
    }

    fun closeOverlay() {
        navOverlay.closeOverlay()
    }
}

/**
 * Route-scoped UI state owned by [WorkbenchRouteViewModel] for `PiRoute.Workbench`.
 */
data class WorkbenchRouteUiState(
    val filterQuery: String = "",
)

/**
 * Route-scoped ViewModel bound to `PiRoute.Workbench` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`. Cleared automatically when
 * Workbench is popped from the back stack.
 */
@Keep
class WorkbenchRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = containerOf(app)
    val workspaces: WorkspaceRepository get() = graph.workspaces
    val navOverlay: NavigationOverlayRepository get() = graph.navigationOverlay

    private val _uiState = MutableStateFlow(WorkbenchRouteUiState())
    val uiState: StateFlow<WorkbenchRouteUiState> = _uiState.asStateFlow()

    fun updateFilterQuery(query: String) {
        _uiState.update { it.copy(filterQuery = query) }
    }

    fun discardPendingNav() {
        navOverlay.discardPendingNav()
    }

    fun loadWorkspaces(): List<WorkspaceStore.Entry> = workspaces.list()
}

/**
 * Route-scoped UI state owned by [SettingsRouteViewModel] for `PiRoute.Settings`.
 */
data class SettingsRouteUiState(
    val updateSheetOpen: Boolean = false,
    val updateOutcome: AppUpdater.CheckOutcome? = AppUpdater.peekCached(),
    val restartPromptOpen: Boolean = false,
    val restartNote: String? = null,
    val filesEpoch: Int = 0,
    val writeEpoch: Int = 0,
)

/**
 * Route-scoped ViewModel bound to `PiRoute.Settings` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`.
 *
 * Subscribes only to settings, theme, update checks, and runtime-switch domain flows —
 * completely isolated from chat streaming recompositions and cleared automatically on pop.
 */
@Keep
class SettingsRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = containerOf(app)
    val settings: SettingsRepository get() = graph.settings
    val engineRuntime: EngineRuntimeRepository get() = graph.engineRuntime

    val theme: StateFlow<PiResolvedTheme> get() = settings.theme
    val themeEntries: StateFlow<List<PiThemeEntry>> get() = settings.themeEntries
    val storeVersion: StateFlow<Int> get() = settings.storeVersion
    val runtimeSwitch: StateFlow<RuntimeSwitchState> get() = engineRuntime.runtimeSwitch

    private val _uiState = MutableStateFlow(SettingsRouteUiState())
    val uiState: StateFlow<SettingsRouteUiState> = _uiState.asStateFlow()

    fun checkForUpdate(context: Context = getApplication(), force: Boolean = false) {
        viewModelScope.launch {
            AppUpdater.checkForUpdate(context.applicationContext, force = force)
                .onSuccess { outcome ->
                    _uiState.update { it.copy(updateOutcome = outcome) }
                }
        }
    }

    fun setUpdateSheetOpen(open: Boolean) {
        _uiState.update { it.copy(updateSheetOpen = open) }
    }

    fun setUpdateOutcome(outcome: AppUpdater.CheckOutcome?) {
        _uiState.update { it.copy(updateOutcome = outcome) }
    }

    fun setRestartPromptOpen(open: Boolean) {
        _uiState.update { it.copy(restartPromptOpen = open) }
    }

    fun setRestartNote(note: String?) {
        _uiState.update { it.copy(restartNote = note) }
    }

    fun bumpFilesEpoch() {
        _uiState.update { it.copy(filesEpoch = it.filesEpoch + 1) }
    }

    fun bumpWriteEpoch() {
        _uiState.update { it.copy(writeEpoch = it.writeEpoch + 1) }
    }
}
