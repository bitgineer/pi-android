package app.pi.ui.navigation

import android.app.Application
import androidx.annotation.Keep
import androidx.lifecycle.AndroidViewModel
import app.pi.PiApplication
import app.pi.di.PiAppContainer
import app.pi.domain.AutocompleteRepository
import app.pi.domain.EngineRuntimeRepository
import app.pi.domain.ExtensionRenderRepository
import app.pi.domain.NavigationOverlayRepository
import app.pi.domain.SettingsRepository
import app.pi.domain.WorkspaceRepository
import app.pi.ui.RuntimeSwitchState
import app.pi.ui.theme.PiResolvedTheme
import app.pi.ui.theme.PiThemeEntry
import kotlinx.coroutines.flow.StateFlow

import androidx.annotation.VisibleForTesting

@VisibleForTesting
internal var scopedViewModelTestContainer: PiAppContainer? = null

internal fun containerOf(app: Application): PiAppContainer =
    (app as? PiApplication)?.container
        ?: scopedViewModelTestContainer
        ?: error(
            "PiScopedViewModels requires PiApplication (got ${app::class.java.name}). " +
                "Never instantiate a duplicate PiAppContainer/PiEngineHost silently.",
        )

/**
 * Route-scoped ViewModel bound to `PiRoute.Chat` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`.
 */
@Keep
class ChatRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val container = containerOf(app)
    val extensionRender: ExtensionRenderRepository get() = container.extensionRender
    val navOverlay: NavigationOverlayRepository get() = container.navigationOverlay
    val autocomplete: AutocompleteRepository get() = container.autocomplete
}

/**
 * Route-scoped ViewModel bound to `PiRoute.Workbench` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`. Cleared automatically when
 * Workbench is popped from the back stack.
 */
@Keep
class WorkbenchRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val container = containerOf(app)
    val workspaces: WorkspaceRepository get() = container.workspaces
    val navOverlay: NavigationOverlayRepository get() = container.navigationOverlay
}

/**
 * Route-scoped ViewModel bound to `PiRoute.Settings` via Navigation 3
 * `rememberViewModelStoreNavEntryDecorator()`. Subscribes only to settings,
 * theme, and runtime-switch domain flows — completely isolated from chat
 * streaming recompositions and cleared automatically on pop.
 */
@Keep
class SettingsRouteViewModel(app: Application) : AndroidViewModel(app) {
    private val container = containerOf(app)
    val settings: SettingsRepository get() = container.settings
    val engineRuntime: EngineRuntimeRepository get() = container.engineRuntime

    val theme: StateFlow<PiResolvedTheme> get() = settings.theme
    val themeEntries: StateFlow<List<PiThemeEntry>> get() = settings.themeEntries
    val storeVersion: StateFlow<Int> get() = settings.storeVersion
    val runtimeSwitch: StateFlow<RuntimeSwitchState> get() = engineRuntime.runtimeSwitch
}
